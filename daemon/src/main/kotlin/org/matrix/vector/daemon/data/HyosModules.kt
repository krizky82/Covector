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

/** Preferences group and key (in `configs`, per module and user) holding a module's config. */
private const val CONFIG_GROUP = "hyos"
private const val CONFIG_KEY = "config"

/** A module library larger than this is refused rather than copied into memory. */
private const val MAX_LIB_BYTES = 64L * 1024 * 1024

/**
 * The HyperOS module registry: which `runtime = 1` modules load into a given app, and their
 * libraries as file descriptors.
 *
 * Reads the configuration directly (like [ModuleDatabase]) rather than [ConfigCache]: the cache is
 * built for ART injection, keyed by uid and rebuilt asynchronously, and it does not load HyperOS
 * modules, which carry no dex. Every decision is made by [HyosSelection]; this only gathers rows,
 * paths and configs for it.
 */
object HyosModules {

  /**
   * The enabled HyperOS modules scoped to [pkg] in [userId], each with the library entry to load.
   * A module whose APK carries no library for this device's ABIs is left out.
   */
  fun scopedFor(pkg: String, userId: Int): List<HyosModule> =
      HyosSelection.select(scopeRows(pkg, userId), pkg, userId).mapNotNull { resolve(it, userId) }

  private fun scopeRows(pkg: String, userId: Int): List<HyosScopeRow> {
    val rows = mutableListOf<HyosScopeRow>()
    ModuleDatabase.dbHelper.readableDatabase
        .rawQuery(
            """
            SELECT m.module_pkg_name, m.apk_path, m.enabled, m.runtime, s.app_pkg_name, s.user_id
            FROM scope s JOIN modules m ON s.mid = m.mid
            WHERE s.app_pkg_name = ? AND s.user_id = ? AND m.enabled = 1 AND m.runtime = ?
            """
                .trimIndent(),
            arrayOf(pkg, userId.toString(), HyosSelection.RUNTIME_HYOS.toString()))
        .use { c ->
          while (c.moveToNext()) {
            rows +=
                HyosScopeRow(
                    modulePkg = c.getString(0),
                    apkPath = c.getString(1),
                    enabled = c.getInt(2) == 1,
                    runtime = c.getInt(3),
                    appPkg = c.getString(4),
                    userId = c.getInt(5))
          }
        }
    return rows
  }

  /** The libraries' ABIs, best first. hyos_spawner apps are 64-bit; 32-bit is a fallback only. */
  private val abis: List<String>
    get() = Build.SUPPORTED_64_BIT_ABIS.toList().ifEmpty { Build.SUPPORTED_32_BIT_ABIS.toList() }

  private fun resolve(row: HyosScopeRow, userId: Int): HyosModule? {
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
    if (candidates.isEmpty()) {
      Log.w(TAG, "No APK found for ${row.modulePkg}; skipping")
      return null
    }

    for (apk in candidates) {
      val entry =
          runCatching {
                ZipFile(File(apk)).use { zip ->
                  HyosSelection.libEntryFor(abis) { zip.getEntry(it)?.isDirectory == false }
                }
              }
              .onFailure { Log.w(TAG, "Cannot read $apk of ${row.modulePkg}", it) }
              .getOrNull() ?: continue
      return HyosModule(row.modulePkg, apk, entry, configFor(row.modulePkg, userId))
    }
    Log.w(TAG, "${row.modulePkg} has no ${HyosSelection.LIB_NAME} for $abis")
    return null
  }

  private fun configFor(modulePkg: String, userId: Int): String =
      runCatching {
            HyosSelection.clampConfig(
                PreferenceStore.getModulePrefs(modulePkg, userId, CONFIG_GROUP)[CONFIG_KEY]
                    as? String)
          }
          .onFailure { Log.w(TAG, "Cannot read the config of $modulePkg", it) }
          .getOrDefault("")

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
