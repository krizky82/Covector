package org.matrix.vector.daemon.data

import android.content.res.AssetManager
import android.content.res.Resources
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SELinux
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import hidden.HiddenApiBridge
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import org.matrix.vector.ipc.ModuleCode
import org.matrix.vector.daemon.env.HyosProtocol

private const val TAG = "CovectorFileSystem"

/**
 * What the module installer labels the module tree, and what [FileSystem] holds it to.
 *
 * Chosen over `xposed_file` because the manager APK is read by whoever receives it: the shipped
 * `sepolicy.rule` grants `xposed_file` to `shell` but not to `untrusted_app`, so an installed
 * manager could no longer update itself. The platform allows every `appdomain` and `coredomain`
 * to read a `system_file`, which covers both.
 */
private const val SYSTEM_FILE_CONTEXT = "u:object_r:system_file:s0"

/**
 * What came of trying to load a module APK.
 *
 * The loader used to answer every refusal with the same null, so a module built against libxposed
 * API 100 — which this framework drops outright — reached the user as the same "the framework could
 * not load it" as a zip that will not parse. That refusal is the one with somewhere to go: the
 * module is not broken, it is old, and only a rebuild by its author moves it. The rest really are
 * indistinguishable from here.
 */
sealed interface ModuleLoad {
  /** Parsed, and ready to hand to a forking process. */
  data class Loaded(val apk: ModuleCode) : ModuleLoad

  /** Declares libxposed API 100, and carries nothing else this framework can load. */
  data object UnsupportedApi : ModuleLoad

  /** Will not parse, has no init files, or names no module classes. */
  data object Unusable : ModuleLoad
}

/** The APK when it loaded and null when it did not, for callers with nothing to say about why. */
val ModuleLoad.apkOrNull: ModuleCode?
  get() = (this as? ModuleLoad.Loaded)?.apk

object FileSystem {
  val basePath: Path = Paths.get("/data/adb/lspd")
  val logDirPath: Path = basePath.resolve("log")
  val oldLogDirPath: Path = basePath.resolve("log.old")
  val modulePath: Path = basePath.resolve("modules")
  val socketPath: Path = basePath.resolve(".cli_sock")
  val daemonApkPath: Path = Paths.get(System.getProperty("java.class.path", ""))
  val managerApkPath: Path = daemonApkPath.parent.resolve("manager.apk")
  val configDirPath: Path = basePath.resolve("config")
  val dbPath: File = configDirPath.resolve("modules_config.db").toFile()
  /** Where the HyperOS module service listens; the companion in libzygisk.so connects here. */
  // Read at use time: the install token is configured early in CovectorDaemon, after this object may
  // already have been initialized.
  val hyosSocketPath: Path get() = Paths.get(HyosProtocol.DAEMON_SOCKET_PATH)
  val hyosDirPath: Path get() = hyosSocketPath.parent

  @Volatile private var preloadDex: SharedMemory? = null

  private val lockPath: Path = basePath.resolve("lock")

  init {
    runCatching {
          Files.createDirectories(basePath)
          Os.chmod(basePath.toString(), "700".toInt(8))
          SELinux.setFileContext(basePath.toString(), SYSTEM_FILE_CONTEXT)
          Files.createDirectories(configDirPath)
        }
        .onFailure { Log.e(TAG, "Failed to initialize directories", it) }
    ensureManagerApkLabel()
  }

  /**
   * Reasserts the label the flash gave [managerApkPath].
   *
   * The manager APK is the one file in the module directory that leaves it as a descriptor rather
   * than as bytes: `FrameworkService.openManagerApk` hands it to the host process to inject, and
   * `ManagerService.getManagerApk` hands it to an installed manager to update itself. The kernel
   * judges that hand-off by the *receiver* — `selinux_binder_transfer_file` checks the file against
   * `cred_sid(to)` — so the read is asked of `u:r:shell:s0` for the parasitic host, and of the
   * app's own domain for an installed one, never of the daemon's root context. Opening the file
   * here therefore proves nothing about whether it can be passed on.
   *
   * The installer leaves the module tree `system_file`, which every `appdomain` and `coredomain`
   * may read, and that is what makes the hand-off work. Nothing keeps it that way: `/data/adb` is
   * `adb_data_file` in the platform's `file_contexts`, and init's `restorecon --recursive
   * --skip-ce /data` walks the tree again whenever the `file_contexts` digest changes — a system
   * image flashed over a kept /data — which puts the default back. `adb_data_file` is readable by
   * `adbd` alone, so from then on every launch fails the transfer, the host is handed nothing, and
   * the manager dies in the host's own activity with a null intent to show for it. Magisk does not
   * repair this at boot either: its own restorecon only relabels files that are `unlabeled`.
   */
  private fun ensureManagerApkLabel() {
    if (!managerApkPath.exists()) return
    val path = managerApkPath.toString()
    runCatching {
          if (SELinux.getFileContext(path) == SYSTEM_FILE_CONTEXT) return@runCatching
          if (!SELinux.setFileContext(path, SYSTEM_FILE_CONTEXT)) {
            Log.w(TAG, "Failed to relabel $path as $SYSTEM_FILE_CONTEXT")
          }
        }
        .onFailure { Log.e(TAG, "Failed to relabel $path", it) }
  }

  fun setupCli(): String {
    val cliSource = daemonApkPath.parent.resolve("cli").toFile()
    val cliDest = basePath.resolve("cli").toFile()
    if (cliSource.exists()) {
      runCatching {
            cliSource.copyTo(cliDest, overwrite = true)
            Os.chmod(cliDest.absolutePath, "700".toInt(8))
          }
          .onFailure { Log.e(TAG, "Failed to deploy CLI script", it) }
    }

    val cliSocket: String = socketPath.toString()
    val socketFile = File(cliSocket)
    if (socketFile.exists()) {
      Log.d(TAG, "Existing $cliSocket deleted")
      socketFile.delete()
    }

    return cliSocket
  }

  /**
   * Prepares the HyperOS socket directory and returns the socket path to bind.
   *
   * The directory is root-only (0700) and the socket inside it is narrowed to 0600 after binding
   * (see `HyosSocketServer`); the directory mode is what closes the window between bind and chmod,
   * since this daemon runs with a zero umask. A socket left by a previous daemon is removed, as
   * bind fails on an existing path. Throws when the directory cannot be made root-only, so the
   * server never listens somewhere others could reach.
   */
  fun setupHyos(): String {
    val privateAttrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    // Create with 0700 in one step: the daemon has a zero umask, so a plain createDirectories here
    // would briefly expose a world-accessible directory before the chmod below.
    hyosDirPath.parent?.let { parent ->
      check(!Files.isSymbolicLink(parent)) { "Refusing a symlinked $parent" }
      Files.createDirectories(parent, privateAttrs)
      // /data/adb is shared with other root modules: never change its permissions.
      if (parent != Paths.get("/data/adb")) {
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
      }
    }
    check(!Files.isSymbolicLink(hyosDirPath)) { "Refusing a symlinked $hyosDirPath" }
    Files.createDirectories(hyosDirPath, privateAttrs)
    Files.setPosixFilePermissions(hyosDirPath, PosixFilePermissions.fromString("rwx------"))
    Os.chown(hyosDirPath.toString(), 0, 0)

    val socket = hyosSocketPath.toFile()
    if (socket.exists() || Files.isSymbolicLink(hyosSocketPath)) {
      Log.d(TAG, "Existing ${socket.absolutePath} deleted")
      Files.deleteIfExists(hyosSocketPath)
    }
    return socket.absolutePath
  }

  /**
   * Tries to lock the daemon lockfile. Returns false if another daemon is running.
   *
   * The lock lives in the open descriptor, so the descriptor has to outlive this method, and that
   * is harder than storing it: a `FileChannel` nothing refers to is closed by its own finalizer,
   * and closing *any* descriptor for a file drops every POSIX lock the process holds on that file,
   * including one taken through a descriptor that is still open. Two fields of our own used to
   * hold the pair, which worked in a debug build and in no release build: nothing read them, the
   * shrinker deletes a private field nothing reads, and the channel was then collected a fraction
   * of a second into every boot. From there any later `service.sh` — every KernelSU soft reboot
   * replays one — started a second daemon past this check, both claimed the same rendezvous name,
   * each latched the other as `SystemServerService.originService`, and the pair forwarded one
   * transaction back and forth until a binder thread's stack gave out (issue #878).
   *
   * A shutdown hook is where the reference goes instead. The platform holds the hook and the hook
   * reads both halves, so no shrinking can reach them and no keep rule has to be remembered, and
   * an orderly exit hands the lock back rather than leaving it to the kernel.
   */
  fun tryLock(): Boolean {
    return runCatching {
          val permissions =
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
          val channel =
              FileChannel.open(
                  lockPath, setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE), permissions)
          val lock = runCatching { channel.tryLock() }.getOrNull()
          if (lock?.isValid != true) {
            // A daemon that loses the race exits in a moment anyway, but it closes its own
            // descriptor on the way rather than leave that to the finalizer this method exists
            // not to depend on.
            channel.close()
            return@runCatching false
          }
          Runtime.getRuntime()
              .addShutdownHook(
                  Thread {
                    try {
                      lock.release()
                    } catch (_: Throwable) {}
                    try {
                      channel.close()
                    } catch (_: Throwable) {}
                  })
          true
        }
        .getOrDefault(false)
  }

  /** Clears all special file attributes (like immutable) on a directory. */
  fun chattr0(path: Path): Boolean {
    return runCatching {
          val fd = Os.open(path.toString(), OsConstants.O_RDONLY, 0)
          // 0x40086602 for 64-bit, 0x40046602 for 32-bit (FS_IOC_SETFLAGS)
          val req = if (Process.is64Bit()) 0x40086602 else 0x40046602
          HiddenApiBridge.Os_ioctlInt(fd, req, 0)
          Os.close(fd)
          true
        }
        .recover { e -> if (e is ErrnoException && e.errno == OsConstants.ENOTSUP) true else false }
        .getOrDefault(false)
  }

  /** Recursively sets SELinux context. Crucial for modules to read their data. */
  fun setSelinuxContextRecursive(path: Path, context: String) {
    runCatching {
          SELinux.setFileContext(path.toString(), context)
          if (path.isDirectory()) {
            Files.list(path).use { stream ->
              stream.forEach { setSelinuxContextRecursive(it, context) }
            }
          }
        }
        .onFailure { Log.e(TAG, "Failed to set SELinux context for $path", it) }
  }

  /**
   * Lazily loads resources from the daemon's APK path via reflection. This allows FakeContext to
   * access strings/drawables without a real application context.
   */
  val resources: Resources by lazy {
    val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
    val addAssetPath =
        AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java).apply {
          isAccessible = true
        }
    addAssetPath.invoke(am, daemonApkPath.toString())
    @Suppress("DEPRECATION") Resources(am, null, null)
  }

  /**
   * The packages a module claims, when its module.prop fixes the scope. Null when it does not, so
   * a caller can tell "claims nothing" from "claims no restriction".
   */
  fun readStaticScope(apkPath: String): Set<String>? = ModuleLoader.readStaticScope(apkPath)

  /** Same rule as above, for a caller that already has the APK open. The caller closes it. */
  fun readStaticScope(zip: ZipFile): Set<String>? = ModuleLoader.readStaticScope(zip)

  /** Parses the module APK, extracts init lists, and loads DEXes into SharedMemory. */
  fun loadModule(apkPath: String, obfuscate: Boolean): ModuleLoad =
      ModuleLoader.loadModule(apkPath, obfuscate)

  fun moveLogDir() = LogExporter.moveLogDir()

  fun getPropsPath(): File = LogExporter.getPropsPath()

  fun getKmsgPath(): File = LogExporter.getKmsgPath()

  @Synchronized
  fun getPreloadDex(obfuscate: Boolean): SharedMemory? {
    if (preloadDex == null) {
      runCatching {
            FileInputStream("framework/covector.dex").use {
              preloadDex = ModuleLoader.readDex(it, obfuscate)
            }
          }
          .onFailure { Log.e(TAG, "Failed to load framework dex", it) }
    }
    return preloadDex
  }

  fun ensureModuleFilePath(path: String?) {
    if (path == null || path.contains(File.separatorChar) || path == "." || path == "..") {
      throw RemoteException("Invalid path: $path")
    }
  }

  fun resolveModuleDir(packageName: String, dir: String, userId: Int, uid: Int): Path {
    val path = modulePath.resolve(userId.toString()).resolve(packageName).resolve(dir).normalize()
    path.toFile().mkdirs()

    if (SELinux.getFileContext(path.toString()) != "u:object_r:xposed_data:s0") {
      runCatching {
            setSelinuxContextRecursive(path, "u:object_r:xposed_data:s0")
            if (uid != -1) Os.chown(path.toString(), uid, uid)
            Os.chmod(path.toString(), "755".toInt(8))
          }
          .onFailure { throw RemoteException("Failed to set SELinux context: ${it.message}") }
    }
    return path
  }

  /**
   * Copies a module's native libraries out of its APK into a directory this framework owns, and
   * answers with that directory.
   *
   * A module loaded into system_server cannot dlopen a library straight out of its own APK.
   * Everything under /data/app is apk_data_file, and while system_server may read and map such a
   * file it may not execute it; AOSP says why in so many words - "Executable files in /data are a
   * persistence vector" - and forbids granting it. Every app domain does hold that permission,
   * which is the whole reason the same module loads the same library without trouble in an ordinary
   * process and fails only in system_server.
   *
   * The way past it is not a new rule but the one this module already ships. xposed_data is a type
   * we declare ourselves, outside the data_file_type attribute that neverallow is written against,
   * and `allow * xposed_data {file dir} *` already reaches every domain - system_server included.
   * A copy placed under it is one system_server may map executable. Extraction has a second
   * benefit: the library ends up at offset zero of an ordinary file, so it no longer has to be
   * stored uncompressed and page-aligned inside the APK to be mappable at all.
   *
   * Note that this deliberately does not consult moduleLibraryNames. That list only names the
   * libraries whose native_init we are asked to call, and a module is free to load its own
   * libraries without declaring any - the module that prompted all this does exactly that.
   *
   * Returns null when the module ships nothing for this ABI or the copy failed, in which case the
   * module still loads and only its native part fails, exactly as it does today.
   */
  fun stageNativeLibraries(root: Path, packageName: String, apkPath: String): String? =
      ModuleLoader.stageNativeLibraries(root, packageName, apkPath)

  fun pruneStagedNativeLibraries(root: Path?, keep: Set<String>) =
      ModuleLoader.pruneStagedNativeLibraries(root, keep)

  fun toGlobalNamespace(path: String): File {
    return if (path.startsWith("/")) File("/proc/1/root", path) else File("/proc/1/root/$path")
  }

  fun getLogs(zipFd: ParcelFileDescriptor) = LogExporter.getLogs(zipFd)

  fun listLogParts(verbose: Boolean): List<String> = LogExporter.listLogParts(verbose)

  fun openLogPart(verbose: Boolean, name: String): File? = LogExporter.openLogPart(verbose, name)

  fun getNewVerboseLogPath(): File = LogExporter.getNewVerboseLogPath()

  fun getNewModulesLogPath(): File = LogExporter.getNewModulesLogPath()
}
