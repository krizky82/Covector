package org.matrix.vector.daemon.data

import android.os.Binder
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.matrix.vector.daemon.BuildConfig

private const val TAG = "CovectorFileSystem"

/**
 * Log directory rotation, part listing/opening, and diagnostic zip export.
 * Kept separate from [FileSystem] so storage/SELinux/lock concerns stay focused.
 */
internal object LogExporter {
  private val formatter = DateTimeFormatter.ISO_LOCAL_DATE_TIME.withZone(ZoneId.systemDefault())

  /** Safely creates the log directory. If a file exists with the same name, it deletes it first. */
  private fun createLogDirPath() {
    val logDirPath = FileSystem.logDirPath
    if (!Files.isDirectory(logDirPath, LinkOption.NOFOLLOW_LINKS)) {
      logDirPath.toFile().deleteRecursively()
    }
    Files.createDirectories(logDirPath)
  }

  /**
   * Rotates the log directory by clearing file attributes (chattr 0), deleting the old backup, and
   * renaming the current log directory to the backup.
   */
  fun moveLogDir() {
    val logDirPath = FileSystem.logDirPath
    val oldLogDirPath = FileSystem.oldLogDirPath
    runCatching {
          if (Files.exists(logDirPath)) {
            if (FileSystem.chattr0(logDirPath)) {
              // Kotlin's deleteRecursively replaces the verbose Java SimpleFileVisitor
              oldLogDirPath.toFile().deleteRecursively()
              Files.move(logDirPath, oldLogDirPath)
            }
          }
          Files.createDirectories(logDirPath)
        }
        .onFailure { Log.e(TAG, "Failed to move log directory", it) }
  }

  fun getPropsPath(): File {
    createLogDirPath()
    return FileSystem.logDirPath.resolve("props.txt").toFile()
  }

  fun getKmsgPath(): File {
    createLogDirPath()
    return FileSystem.logDirPath.resolve("kmsg.log").toFile()
  }

  fun getLogs(zipFd: ParcelFileDescriptor) {
    runCatching {
          ZipOutputStream(java.io.FileOutputStream(zipFd.fileDescriptor)).use { os ->
            // The commit, not just the version code: the code is the commit count on master, so
            // every branch build at the same depth wears the number of an official build it was
            // never made from. Without it an attached archive cannot be tied to a binary.
            val comment =
                "Covector ${BuildConfig.BUILD_TYPE} ${BuildConfig.VERSION_NAME} " +
                    "(${BuildConfig.VERSION_CODE}) ${BuildConfig.VERSION_HASH}"
            os.setComment(comment)
            os.setLevel(Deflater.BEST_COMPRESSION)

            fun addFile(name: String, file: File) {
              if (!file.exists() || !file.isFile || Files.isSymbolicLink(file.toPath())) return
              runCatching {
                    os.putNextEntry(ZipEntry(name))
                    file.inputStream().use { it.copyTo(os) }
                    os.closeEntry()
                  }
                  .onFailure { Log.e(TAG, "Failed to export $file as $name", it) }
            }

            fun addDir(basePath: String, dir: File) {
              if (!dir.exists() || !dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return
              dir.walkTopDown()
                  .onEnter { !Files.isSymbolicLink(it.toPath()) }
                  .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                  .forEach { file ->
                    val relativePath = dir.toPath().relativize(file.toPath()).toString()
                    val entryName =
                        if (basePath.isEmpty()) relativePath else "$basePath/$relativePath"
                    addFile(entryName, file)
                  }
            }

            fun addProcOutput(name: String, vararg cmd: String) {
              try {
                val proc = ProcessBuilder(*cmd).start()
                os.putNextEntry(ZipEntry(name))
                proc.inputStream.use { it.copyTo(os) }
                os.closeEntry()
              } catch (_: Throwable) {}
            }

            // Gather system crash traces
            addDir("tombstones", File("/data/tombstones"))
            addDir("anr", File("/data/anr"))
            addDir(
                "crash_shell",
                File("/data/data/${BuildConfig.MANAGER_INJECTED_PKG_NAME}/cache/crash"))
            addDir(
                "crash_manager",
                File("/data/data/${BuildConfig.DEFAULT_MANAGER_PACKAGE_NAME}/cache/crash"))

            // Gather system logs directly via shell
            addProcOutput("full.log", "logcat", "-b", "all", "-d")
            addProcOutput("dmesg.log", "dmesg")

            // Gather system module states safely
            val magiskDataDir = File("/data/adb/modules")
            if (magiskDataDir.exists() && magiskDataDir.isDirectory) {
              magiskDataDir.listFiles()?.forEach { moduleDir ->
                val modName = moduleDir.name
                listOf("module.prop", "remove", "disable", "update", "sepolicy.rule").forEach {
                  addFile("modules/$modName/$it", File(moduleDir, it))
                }
              }
            }

            // Gather memory/mount info for daemon and caller
            val proc = File("/proc")
            arrayOf("self", Binder.getCallingPid().toString()).forEach { pid ->
              val pidPath = File(proc, pid)
              listOf("maps", "mountinfo", "status").forEach {
                addFile("proc/$pid/$it", File(pidPath, it))
              }
            }

            // Gather Database and Scopes
            addFile("modules_config.db", FileSystem.dbPath)
            runCatching {
                  val scopes = ConfigCache.state.scopes
                  Log.d(TAG, "Exporting scopes for ${scopes.size} targets")
                  os.putNextEntry(ZipEntry("scopes.txt"))
                  scopes.forEach { (scope, modules) ->
                    os.write("${scope.processName}/${scope.uid}\n".toByteArray())
                    modules.forEach { mod ->
                      os.write("\t${mod.packageName}\n".toByteArray())
                      mod.code?.moduleClassNames?.forEach { cn ->
                        os.write("\t\t$cn\n".toByteArray())
                      }
                      mod.code?.moduleLibraryNames?.forEach { ln ->
                        os.write("\t\t$ln\n".toByteArray())
                      }
                    }
                  }
                  os.closeEntry()
                }
                .onFailure { Log.e(TAG, "Failed to export module scopes", it) }

            // Gather daemon logs
            addDir("log", FileSystem.logDirPath.toFile())
            addDir("log.old", FileSystem.oldLogDirPath.toFile())
          }
        }
        .onFailure { Log.e(TAG, "Failed to export logs", it) }
        .also {
          try {
            zipFd.close()
          } catch (_: Throwable) {}
        }
  }

  private fun getNewLogFileName(prefix: String): String =
      "${prefix}_${formatter.format(Instant.now())}.log"

  /**
   * The parts still on disk for one of the two logs, oldest first.
   *
   * Read from the directory rather than from LogcatMonitor's LRU so that a manager opened after a
   * daemon restart still sees the history: the LRU is rebuilt empty, the files are not.
   */
  fun listLogParts(verbose: Boolean): List<String> {
    val prefix = if (verbose) "verbose_" else "modules_"
    return runCatching {
          FileSystem.logDirPath
              .toFile()
              .listFiles { file ->
                file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".log")
              }
              ?.map { it.name }
              // The names carry an ISO-8601 timestamp, so lexicographic order is chronological.
              ?.sorted()
              .orEmpty()
        }
        .getOrDefault(emptyList())
  }

  /**
   * Opens one part by name.
   *
   * The name arrives from an unprivileged process and is used to build a path inside a directory
   * only root can read, so it is never trusted: it has to be one of the names [listLogParts] just
   * returned, which rules out traversal and anything outside the log directory by construction
   * rather than by pattern-matching for "..".
   */
  fun openLogPart(verbose: Boolean, name: String): File? {
    if (name !in listLogParts(verbose)) return null
    return FileSystem.logDirPath.resolve(name).toFile().takeIf { it.isFile }
  }

  fun getNewVerboseLogPath(): File {
    createLogDirPath()
    return FileSystem.logDirPath.resolve(getNewLogFileName("verbose")).toFile()
  }

  fun getNewModulesLogPath(): File {
    createLogDirPath()
    return FileSystem.logDirPath.resolve(getNewLogFileName("modules")).toFile()
  }
}
