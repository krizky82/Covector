package org.matrix.vector.daemon.data

import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.zip.ZipFile
import org.matrix.vector.daemon.system.MATCH_ALL_FLAGS
import org.matrix.vector.daemon.system.getPackageInfoCompat
import org.matrix.vector.daemon.system.packageManager

private const val TAG = "VectorHyosModules"

/** A native_init list larger than this is ignored. */
private const val MAX_LIST_BYTES = 64 * 1024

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
  private val abis: List<String>
    get() = Build.SUPPORTED_64_BIT_ABIS.toList().ifEmpty { Build.SUPPORTED_32_BIT_ABIS.toList() }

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

  private fun resolve(row: HyosScopeRow, userId: Int): List<HyosModule> {
    // The path in the row is what was last recorded and may be stale after an update, so the
    // package manager's current answer goes first and the row is the fallback.
    val info =
        runCatching {
              packageManager
                  ?.getPackageInfoCompat(row.modulePkg, MATCH_ALL_FLAGS, userId)
                  ?.applicationInfo
            }
            .getOrNull()
    val candidates =
        HyosSelection.apkCandidates(
            listOf(info?.sourceDir) + info?.splitSourceDirs.orEmpty(), row.apkPath)

    for (apk in candidates) {
      val mods =
          runCatching {
                ZipFile(File(apk)).use { zip ->
                  val modern = readList(zip, LIST_ENTRIES[0])
                  val legacy = readList(zip, LIST_ENTRIES[1])
                  val libs = HyosSelection.nativeLibs(modern, legacy)
                  libs.mapNotNull { lib ->
                    val entry =
                        HyosSelection.libEntryFor(abis, lib) { zip.getEntry(it)?.isDirectory == false }
                    if (entry == null) {
                      Log.w(TAG, "${row.modulePkg} lists $lib but has none for $abis")
                      null
                    } else {
                      HyosModule("${row.modulePkg}:$lib", row.modulePkg, apk, entry, lib, "")
                    }
                  }
                }
              }
              .onFailure { Log.w(TAG, "Cannot read $apk of ${row.modulePkg}", it) }
              .getOrNull()
      if (!mods.isNullOrEmpty()) return mods
    }
    return emptyList()
  }

  /**
   * Copies [module]'s library out of its APK into an anonymous memfd and returns it (O_CLOEXEC,
   * offset irrelevant: the loader maps it with ANDROID_DLEXT_USE_LIBRARY_FD). The caller owns the
   * descriptor and closes it once sent. Null on any failure, or below Android 11 where memfd is not
   * available to Java (HyperOS needs a far newer release anyway).
   */
  fun openLibrary(module: HyosModule): FileDescriptor? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    return runCatching {
          ZipFile(File(module.apkPath)).use { zip ->
            val entry = zip.getEntry(module.libEntry) ?: throw IOException("${module.libEntry} gone")
            if (entry.size > MAX_LIB_BYTES) throw IOException("${module.libEntry} too large")
            val fd = Os.memfd_create("vxh:${module.id}".take(200), OsConstants.MFD_CLOEXEC)
            try {
              var total = 0L
              val buf = ByteArray(64 * 1024)
              zip.getInputStream(entry).use { input ->
                while (true) {
                  val n = input.read(buf)
                  if (n < 0) break
                  total += n
                  if (total > MAX_LIB_BYTES) throw IOException("${module.libEntry} too large")
                  var off = 0
                  while (off < n) off += Os.write(fd, buf, off, n - off)
                }
              }
              if (total == 0L) throw IOException("${module.libEntry} is empty")
              fd
            } catch (t: Throwable) {
              runCatching { Os.close(fd) }
              throw t
            }
          }
        }
        .onFailure { Log.w(TAG, "Cannot extract the library of ${module.id}", it) }
        .getOrNull()
  }
}
