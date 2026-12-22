package org.matrix.vector.daemon.data

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.matrix.vector.daemon.env.HyosProtocol
import org.matrix.vector.daemon.env.HyosSocketServer
import org.matrix.vector.daemon.system.MATCH_ALL_FLAGS
import org.matrix.vector.daemon.system.getPackageInfoCompat
import org.matrix.vector.daemon.system.packageManager

private const val TAG = "Modules"

/** A native_init list larger than this is ignored. */
private const val MAX_LIST_BYTES = 64 * 1024

/** Total size of the library memfds the daemon keeps for reuse. */
/** An open library descriptor and, for an APK-backed one, where the library sits in it (else 0/0). */
class HyosLibrary(val fd: FileDescriptor, val offset: Long, val size: Long)

private const val LIB_CACHE_BYTES = 32L * 1024 * 1024

/** A module library larger than this is refused rather than copied into memory. */
private const val MAX_LIB_BYTES = 64L * 1024 * 1024

/**
 * The HyperOS native_init registry: which enabled Xposed modules scoped to a given app declare
 * native libraries (`META-INF/xposed/native_init.list`, else `assets/native_init`), and those
 * libraries as file descriptors.
 *
 * Reads the configuration directly (like [ModuleDatabase]) rather than [ConfigCache]: the cache is
 * built for ART injection, keyed by uid and rebuilt asynchronously. Every decision is made by
 * [HyosSelection]; this only gathers rows, paths and APK contents for it.
 */
object HyosModules {

  /**
   * One [HyosModule] per native_init library of each enabled module scoped to [pkg] in [userId],
   * capped to what a reply carries. A library the APK lacks for this device's ABIs is left out.
   */
  fun scopedFor(pkg: String, userId: Int): List<HyosModule> {
    val all =
        HyosSelection.select(scopeRows(pkg, userId), pkg, userId).flatMap { resolve(it, userId) }
    val capped = HyosSelection.cap(all)
    if (capped.size < all.size) {
      Log.w(TAG, "Dropping ${all.size - capped.size} HyperOS libraries for $pkg (cap ${capped.size})")
    }
    return capped
  }

  // ---- scope snapshot (see HyosScopeSnapshot) ----

  private val snapLock = Any()
  private var snapT0 = 0L
  private var snapFiles: List<HyosScopeSnapshot.FileStamp> = emptyList()

  private fun currentStamp(path: String): HyosScopeSnapshot.Current? =
      runCatching {
            // Two stat calls instead of exists() + stat + lastModified(). The Rust companion uses
            // follow-based metadata for both fields, so match it here.
            val inode = Os.stat(path).st_ino
            val mtime = File(path).lastModified()
            HyosScopeSnapshot.Current(inode, mtime)
          }
          .getOrNull()

  /**
   * Keeps `<hyos dir>/scope` current: a list of the apps that have an enabled module scoped to
    * them, which the companion uses to answer unscoped apps without asking us. Rewritten when the
    * configuration files changed since it was read; a known-invalid snapshot is rewritten at once
    * instead of leaving later apps to pay a daemon round trip. Never throws.
   */
  fun ensureScopeSnapshot() {
    runCatching {
          synchronized(snapLock) {
            if (snapFiles.isNotEmpty() &&
                HyosScopeSnapshot.isValid(snapT0, snapFiles, ::currentStamp)) {
              HyosSocketServer.markSnapshot(true)
              return
            }
            // The snapshot is already known to be unusable: rewrite it now instead of leaving
            // every later app to pay a full daemon round trip for up to 2 s.
            val now = System.currentTimeMillis()
            // Order matters: stamp the files and the clock BEFORE reading the rows, so a write that
            // lands during or after the read always looks newer than the snapshot.
            val db = FileSystem.dbPath.path
            val files =
                listOf(db, "$db-wal", "$db-journal").map {
                  HyosScopeSnapshot.FileStamp(it, currentStamp(it)?.inode ?: 0L)
                }
            val apps = mutableListOf<Pair<String, Int>>()
            ModuleDatabase.dbHelper.readableDatabase
                .rawQuery(
                    "SELECT DISTINCT s.app_pkg_name, s.user_id FROM scope s JOIN modules m " +
                        "ON s.mid = m.mid WHERE m.enabled = 1 AND m.module_pkg_name != ?",
                    arrayOf(HyosSelection.SELF))
                .use { c -> while (c.moveToNext()) apps += c.getString(0) to c.getInt(1) }
            val text = HyosScopeSnapshot.format(now, files, apps)
            val target = FileSystem.hyosDirPath.resolve("scope")
            val tmp = FileSystem.hyosDirPath.resolve("scope.tmp")
            Files.write(tmp, text.toByteArray(Charsets.UTF_8))
            Os.chmod(tmp.toString(), "644".toInt(8))
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            snapT0 = now
            snapFiles = files
            HyosSocketServer.markSnapshot(true)
            appInfoCache.clear() // a config/package change may have moved a module APK
          }
        }
        .onFailure {
          HyosSocketServer.markSnapshot(false)
          Log.w(TAG, "Cannot update the scope snapshot", it)
        }
  }

  /** Apps in the snapshot that actually have an enabled native_init module scoped to them. */
  fun hookedPackages(): Set<String> {
    val scope = FileSystem.hyosDirPath.resolve("scope").toFile()
    if (!scope.isFile) return emptySet()
    val apps =
        runCatching {
              scope.useLines { lines ->
                lines.mapNotNull { line ->
                  val parts = line.split(' ')
                  if (parts.size == 3 && parts[0] == "app") {
                    parts[2] to (parts[1].toIntOrNull() ?: return@mapNotNull null)
                  } else null
                }.toList()
              }
            }
            .getOrDefault(emptyList())
    return apps
        .asSequence()
        .filter { (pkg, user) -> scopedFor(pkg, user).isNotEmpty() }
        .mapTo(linkedSetOf()) { (pkg, user) -> "$pkg:$user" }
  }

  /** Number of apps in a currently valid snapshot, or -1 when it is absent or stale. */
  fun scopedAppCount(): Int {
    // A config write after the last app launch makes the snapshot stale, which says nothing about
    // the runtime's health. Rebuild it here instead of demoting the status until the next launch.
    ensureScopeSnapshot()
    return scopedAppCountLocked()
  }

  private fun scopedAppCountLocked(): Int =
      synchronized(snapLock) {
        if (snapFiles.isEmpty() || !HyosScopeSnapshot.isValid(snapT0, snapFiles, ::currentStamp)) {
          HyosSocketServer.markSnapshot(false)
          return -1
        }
        FileSystem.hyosDirPath.resolve("scope").toFile().readLines().count { it.startsWith("app ") }
      }

  private fun scopeRows(pkg: String, userId: Int): List<HyosScopeRow> {
    val rows = mutableListOf<HyosScopeRow>()
    ModuleDatabase.dbHelper.readableDatabase
        .rawQuery(
            """
            SELECT m.module_pkg_name, m.apk_path, m.enabled, s.app_pkg_name, s.user_id
            FROM scope s JOIN modules m ON s.mid = m.mid
            WHERE s.app_pkg_name = ? AND s.user_id = ? AND m.enabled = 1
            """
                .trimIndent(),
            arrayOf(pkg, userId.toString()))
        .use { c ->
          while (c.moveToNext()) {
            rows +=
                HyosScopeRow(
                    modulePkg = c.getString(0),
                    apkPath = c.getString(1),
                    enabled = c.getInt(2) == 1,
                    appPkg = c.getString(3),
                    userId = c.getInt(4))
          }
        }
    return rows
  }

  /** The libraries' ABIs, best first. hyos_spawner apps are 64-bit; 32-bit is a fallback only. */
  private val abis: List<String> by lazy {
    Build.SUPPORTED_64_BIT_ABIS.toList().ifEmpty { Build.SUPPORTED_32_BIT_ABIS.toList() }
  }

  private val LIST_ENTRIES = listOf("META-INF/xposed/native_init.list", "assets/native_init")

  /** The text of [name] in [zip], or null when absent, a directory, or over [MAX_LIST_BYTES]. */
  private fun readList(zip: ZipFile, name: String): String? {
    val entry = zip.getEntry(name)?.takeIf { !it.isDirectory } ?: return null
    return zip.getInputStream(entry).use { input ->
      val out = java.io.ByteArrayOutputStream()
      val buf = ByteArray(4096)
      while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (out.size() + n > MAX_LIST_BYTES) return null
        out.write(buf, 0, n)
      }
      out.toString(Charsets.UTF_8.name())
    }
  }

  /** An APK's identity for caching: any update changes its size or modification time. */
  private data class ApkKey(val path: String, val size: Long, val mtime: Long)

  private data class LibKey(val apk: ApkKey, val entry: String)

  private fun apkKeyOf(path: String): ApkKey? {
    val f = File(path)
    return if (f.isFile) ApkKey(path, f.length(), f.lastModified()) else null
  }

  private val cacheLock = Any()

  // Include the recorded APK path so an in-place update to a different sourceDir cannot serve a
  // stale ApplicationInfo to every later app launch.
  private data class PkgKey(val pkg: String, val userId: Int, val apkPath: String?)
  private data class AppInfoCache(val info: ApplicationInfo?)
  private val appInfoCache = ConcurrentHashMap<PkgKey, AppInfoCache>()

  /** One declared library: its name, its zip entry, and where the entry can be mapped in place (or null). */
  private data class LibInfo(val name: String, val entry: String, val stored: HyosStoredEntry?)

  /** Parsed native_init lists per APK version, possibly empty. */
  private val listCache = HyosLru<ApkKey, List<LibInfo>>(maxEntries = 64, maxWeight = 64)

  /** Sealed read-only-after-fill memfds per library version; closed when evicted. */
  private val libCache =
      HyosLru<LibKey, ParcelFileDescriptor>(
          maxEntries = 16,
          maxWeight = LIB_CACHE_BYTES,
          onRemove = { _, pfd -> runCatching { pfd.close() } })

  private val pageSize: Long by lazy { Os.sysconf(OsConstants._SC_PAGESIZE) }

  /** The entry's place in [apk] if the linker could map it there, else null. */
  private fun storedLocation(apk: String, entry: String): HyosStoredEntry? =
      runCatching {
            java.io.RandomAccessFile(apk, "r").use { raf ->
              HyosZip.locateStored(
                  raf.length(),
                  { pos, buf ->
                    raf.seek(pos)
                    try {
                      raf.readFully(buf)
                      true
                    } catch (e: java.io.EOFException) {
                      false
                    }
                  },
                  entry,
                  pageSize)
            }
          }
          .getOrNull()

  /** Reads the lists of [apk] and caches the outcome; null on a read failure (not cached). */
  private fun parseLibs(modulePkg: String, apk: String, key: ApkKey): List<LibInfo>? {
    val libs =
        runCatching {
              ZipFile(File(apk)).use { zip ->
                val modern = readList(zip, LIST_ENTRIES[0])
                val legacy = readList(zip, LIST_ENTRIES[1])
                HyosSelection.nativeLibs(modern, legacy).mapNotNull { lib ->
                  val entry =
                      HyosSelection.libEntryFor(abis, lib) { zip.getEntry(it)?.isDirectory == false }
                  if (entry == null) {
                    Log.w(TAG, "$modulePkg lists $lib but has none for $abis")
                    null
                  } else {
                    LibInfo(lib, entry, storedLocation(apk, entry))
                  }
                }
              }
            }
            .onFailure { Log.w(TAG, "Cannot read $apk of $modulePkg", it) }
            .getOrNull() ?: return null
    synchronized(cacheLock) {
      listCache.removeWhere { it.path == apk } // an older version of the same file
      listCache.put(key, libs, 1)
    }
    return libs
  }

  private fun resolve(row: HyosScopeRow, userId: Int): List<HyosModule> {
    // The path in the row is what was last recorded and may be stale after an update, so the
    // package manager's current answer goes first and the row is the fallback.
    val key = PkgKey(row.modulePkg, userId, row.apkPath)
    val info =
        appInfoCache[key]?.info
            ?: runCatching {
                  packageManager
                      ?.getPackageInfoCompat(row.modulePkg, MATCH_ALL_FLAGS, userId)
                      ?.applicationInfo
                }
                .getOrNull()
                // A null answer (module mid-update, package manager busy) is not remembered.
                .also { if (it != null) appInfoCache[key] = AppInfoCache(it) }
    val candidates =
        HyosSelection.apkCandidates(
            listOf(info?.sourceDir) + info?.splitSourceDirs.orEmpty(), row.apkPath)

    for (apk in candidates) {
      val key = apkKeyOf(apk) ?: continue
      val libs = synchronized(cacheLock) { listCache.get(key) } ?: parseLibs(row.modulePkg, apk, key)
      if (!libs.isNullOrEmpty()) {
        return libs.map { l ->
          HyosModule(
              "${row.modulePkg}:${l.name}", row.modulePkg, apk, l.entry, l.name, "",
              l.stored?.offset ?: 0, l.stored?.size ?: 0)
        }
      }
    }
    return emptyList()
  }

  /**
   * A descriptor for [module]'s library (O_CLOEXEC; the loader maps it with
   * ANDROID_DLEXT_USE_LIBRARY_FD). The caller owns it and closes it once sent. Null on any failure,
   * or below Android 11 where memfd is not available to Java.
   *
   * A library stored uncompressed at a page boundary in its APK is not copied at all: the result is
   * the open APK plus the entry's offset and size (the same pages the page cache already holds).
   *
   * The library is extracted once per APK version into a sealed memfd (no further writes, resizes
   * or growth are possible) and every caller gets its own read-only open of it, so clients share
   * the pages but neither the file offset nor any way to modify them. If that path fails, the
   * library is extracted fresh for this one caller.
   */
  fun openLibrary(module: HyosModule): HyosLibrary? {
    if (module.libOffset > 0) {
      // Stored and aligned in the APK: hand over the APK itself, the loader maps the entry in place.
      // The offset/size were computed from an earlier open of this path; re-check them against the
      // fd we actually send, since the APK can be replaced between the two opens.
      runCatching {
            val fd = Os.open(module.apkPath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
            val st =
                runCatching { Os.fstat(fd) }
                    .onFailure { Os.close(fd) }
                    .getOrThrow()
            val valid =
                (st.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFREG &&
                    module.libSize > 0 &&
                    module.libOffset <= st.st_size &&
                    module.libSize <= st.st_size - module.libOffset
            if (!valid) {
              Os.close(fd)
              Log.w(TAG, "Stale APK range for ${module.id}: offset=${module.libOffset} size=${module.libSize}; re-extracting")
              null
            } else {
              HyosLibrary(fd, module.libOffset, module.libSize)
            }
          }
          .onFailure { Log.w(TAG, "Cannot open ${module.apkPath} for ${module.id}", it) }
          .getOrNull()
          ?.let { return it }
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    val key = apkKeyOf(module.apkPath)?.let { LibKey(it, module.libEntry) }
    if (key != null) {
      runCatching { openCached(module, key) }
          .onFailure { Log.w(TAG, "Library cache unavailable for ${module.id}", it) }
          .getOrNull()
          ?.let {
            return HyosLibrary(it, 0, 0)
          }
    }
    return runCatching { extract(module, sealable = false) }
        .onFailure { Log.w(TAG, "Cannot extract the library of ${module.id}", it) }
        .getOrNull()
        ?.let { HyosLibrary(it, 0, 0) }
  }

  private fun openCached(module: HyosModule, key: LibKey): FileDescriptor? =
      synchronized(cacheLock) {
        var pfd = libCache.get(key)
        if (pfd == null) {
          val fd = extract(module, sealable = true)
          val owned = ParcelFileDescriptor.dup(fd)
          runCatching { Os.close(fd) }
          val size = runCatching { Os.fstat(owned.fileDescriptor).st_size }.getOrDefault(Long.MAX_VALUE)
          libCache.removeWhere { it.apk.path == key.apk.path && it.apk != key.apk } // stale versions
          if (!libCache.put(key, owned, size)) {
            owned.close()
            return@synchronized null // larger than the cache budget
          }
          pfd = owned
        }
        // A new open file description of the same memfd: own offset, read-only.
        Os.open("/proc/self/fd/${pfd.fd}", OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
      }

  private const val MFD_ALLOW_SEALING = 2 // not in OsConstants
  private const val F_ADD_SEALS = 1033 // F_LINUX_SPECIFIC_BASE + 9
  private const val SEALS = 0x1 or 0x2 or 0x4 or 0x8 // SEAL | SHRINK | GROW | WRITE

  /** Copies [module]'s library out of its APK into a new memfd, sealed when [sealable]. */
  private fun extract(module: HyosModule, sealable: Boolean): FileDescriptor =
      ZipFile(File(module.apkPath)).use { zip ->
        val entry = zip.getEntry(module.libEntry) ?: throw IOException("${module.libEntry} gone")
        if (entry.size > MAX_LIB_BYTES) throw IOException("${module.libEntry} too large")
        val flags = OsConstants.MFD_CLOEXEC or (if (sealable) MFD_ALLOW_SEALING else 0)
        val fd = Os.memfd_create("${HyosProtocol.token}:${module.id}".take(200), flags)
        try {
          if (entry.size > 0) Os.ftruncate(fd, entry.size) // allocate once instead of regrowing
          var total = 0L
          val buf = ByteArray(256 * 1024)
          zip.getInputStream(entry).use { input ->
            while (true) {
              val n = input.read(buf)
              if (n < 0) break
              total += n
              if (total > MAX_LIB_BYTES) throw IOException("${module.libEntry} too large")
              var off = 0
              while (off < n) {
                // Positional so the preallocated size is kept and a retry cannot append.
                off += Os.pwrite(fd, buf, off, n - off, total - n + off)
              }
            }
          }
          if (total == 0L) throw IOException("${module.libEntry} is empty")
          if (entry.size >= 0 && total != entry.size) throw IOException("${module.libEntry} truncated")
          if (sealable) Os.fcntlInt(fd, F_ADD_SEALS, SEALS)
          fd
        } catch (t: Throwable) {
          runCatching { Os.close(fd) }
          throw t
        }
      }
}
