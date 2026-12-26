package org.matrix.vector.daemon.data

import android.os.Build
import android.os.Process
import android.os.SELinux
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.zip.ZipFile
import kotlin.io.path.isDirectory
import org.matrix.vector.daemon.BuildConfig
import org.matrix.vector.daemon.utils.ObfuscationManager
import org.matrix.vector.ipc.ModuleCode

private const val TAG = "CovectorFileSystem"

/**
 * Module APK parsing, DEX SharedMemory loading, static scope reading, and native library staging.
 * Kept separate from [FileSystem] so storage/SELinux/lock concerns stay focused.
 */
internal object ModuleLoader {
  /** Loads a single DEX file into SharedMemory, optionally applying obfuscation. */
  fun readDex(inputStream: InputStream, obfuscate: Boolean): SharedMemory {
    val bytes = inputStream.readBytes()
    var memory = SharedMemory.create(null, bytes.size)
    val byteBuffer = memory.mapReadWrite()
    byteBuffer.put(bytes)
    SharedMemory.unmap(byteBuffer)

    if (obfuscate) {
      val newMemory = ObfuscationManager.obfuscateDex(memory)
      if (memory !== newMemory) {
        memory.close()
        memory = newMemory
      }
    }
    memory.setProtect(OsConstants.PROT_READ)
    return memory
  }

  /**
   * The packages a module claims, when its module.prop fixes the scope. Null when it does not, so
   * a caller can tell "claims nothing" from "claims no restriction".
   *
   * staticScope is documented as "the module scope is fixed and users should not apply the module
   * on apps outside the scope list". Enforcing that in the manager alone leaves the socket CLI, a
   * backup restore and the module's own requestScope walking straight past it, so the daemon has
   * to know about it too.
   */
  fun readStaticScope(apkPath: String): Set<String>? =
      runCatching { ZipFile(File(apkPath)).use { zip -> readStaticScope(zip) } }
          .onFailure { Log.w(TAG, "Cannot read the scope list of $apkPath", it) }
          .getOrNull()

  /** Same rule as above, for a caller that already has the APK open. The caller closes it. */
  fun readStaticScope(zip: ZipFile): Set<String>? =
      runCatching {
            val props =
                Properties().apply {
                  zip.getEntry("META-INF/xposed/module.prop")?.let { entry ->
                    try {
                      zip.getInputStream(entry).use { load(it) }
                    } catch (_: Throwable) {}
                  }
                }
            if (!props.getProperty("staticScope").toBoolean()) return@runCatching null
            val claimed =
                zip.getEntry("META-INF/xposed/scope.list")?.let { entry ->
                  zip.getInputStream(entry).bufferedReader().useLines { lines ->
                    lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                  }
                } ?: emptySet()
            // staticScope=true with no scope.list is a packaging mistake: enforcing it would make
            // the module hook nothing and prune the user's rows. Ignore it, as the manager does.
            if (claimed.isEmpty()) {
              Log.w(TAG, "$zip fixes its scope but names nothing; ignoring staticScope")
              return@runCatching null
            }
            claimed
          }
          .onFailure { Log.w(TAG, "Cannot read the scope list of $zip", it) }
          .getOrNull()

  /** Parses the module APK, extracts init lists, and loads DEXes into SharedMemory. */
  fun loadModule(apkPath: String, obfuscate: Boolean): ModuleLoad {
    val file = File(apkPath)
    if (!file.exists()) return ModuleLoad.Unusable

    val preLoadedApk = ModuleCode()
    val preLoadedDexes = mutableListOf<SharedMemory>()
    val moduleClassNames = mutableListOf<String>()
    val moduleLibraryNames = mutableListOf<String>()
    var isLegacy = false
    var exceptionPassthrough = false
    var targetApiVersion = 0
    var autoHotReload = false

    runCatching {
          ZipFile(file).use { zip ->
            val props =
                Properties().apply {
                  zip.getEntry("META-INF/xposed/module.prop")?.let { entry ->
                    // Properties.load rejects a malformed \uXXXX escape, which the old hand-rolled
                    // parser tolerated. Keep that tolerance: a bad module.prop must not make the
                    // APK unloadable, not least because a legacy module is selected by
                    // assets/xposed_init and needs no module.prop at all.
                    runCatching { zip.getInputStream(entry).use { load(it) } }
                        .onFailure { Log.w(TAG, "Malformed module.prop in $apkPath", it) }
                  }
                }

            val hasModernNative = zip.getEntry("META-INF/xposed/native_init.list") != null
            val hasLegacyNative = zip.getEntry("assets/native_init") != null
            val targetApi = leadingInt(props.getProperty("targetApiVersion"))
            targetApiVersion = targetApi
            autoHotReload = props.getProperty("autoHotReload")?.trim().toBoolean()
            exceptionPassthrough =
                props.getProperty("exceptionMode")?.trim().equals("passthrough", true)

            val hasLegacyFile = zip.getEntry("assets/xposed_init") != null

            // Determine Loading Strategy based on Priority: API 101+ > Legacy > API 100
            val strategy =
                when {
                  targetApi >= 101 -> "MODERN"
                  hasLegacyFile || hasLegacyNative -> "LEGACY"
                  targetApi == 100 -> "UNSUPPORTED" // API 100 is dropped
                  hasModernNative -> "MODERN_NATIVE" // native-only module, no DEX or Java entry
                  else -> "NONE"
                }

            fun readList(name: String, dest: MutableList<String>) {
              zip.getEntry(name)?.let { entry ->
                zip.getInputStream(entry).bufferedReader().useLines { lines ->
                  lines
                      .map { it.trim() }
                      .filter { it.isNotEmpty() && !it.startsWith("#") }
                      .forEach { dest.add(it) }
                }
              }
            }

            when (strategy) {
              "MODERN" -> {
                isLegacy = false
                readList("META-INF/xposed/java_init.list", moduleClassNames)
                readList("META-INF/xposed/native_init.list", moduleLibraryNames)
              }
              "LEGACY" -> {
                isLegacy = true
                readList("assets/xposed_init", moduleClassNames)
                readList("assets/native_init", moduleLibraryNames)
              }
              "MODERN_NATIVE" -> {
                isLegacy = false
                readList("META-INF/xposed/native_init.list", moduleLibraryNames)
              }
              "UNSUPPORTED" -> {
                Log.w(TAG, "Module $apkPath uses API 100 which is no longer supported.")
                return ModuleLoad.UnsupportedApi
              }
              else -> return ModuleLoad.Unusable
            }

            if (moduleClassNames.isEmpty() && moduleLibraryNames.isEmpty()) return ModuleLoad.Unusable

            var secondary = 1
            while (true) {
              val entryName = if (secondary == 1) "classes.dex" else "classes$secondary.dex"
              val dexEntry = zip.getEntry(entryName) ?: break
              zip.getInputStream(dexEntry).use { preLoadedDexes.add(readDex(it, obfuscate)) }
              secondary++
            }
          }
        }
        .onFailure {
          Log.e(TAG, "Failed to load module $apkPath", it)
          return ModuleLoad.Unusable
        }

    if (preLoadedDexes.isEmpty() && moduleLibraryNames.isEmpty()) return ModuleLoad.Unusable

    if (obfuscate) {
      val signatures = ObfuscationManager.getSignatures()
      for (i in moduleClassNames.indices) {
        val s = moduleClassNames[i]
        signatures.entries
            .firstOrNull { s.startsWith(it.key) }
            ?.let { moduleClassNames[i] = s.replace(it.key, it.value) }
      }
    }

    preLoadedApk.apply {
      this.preLoadedDexes = preLoadedDexes
      this.moduleClassNames = moduleClassNames
      this.moduleLibraryNames = moduleLibraryNames
      this.legacy = isLegacy
      this.exceptionPassthrough = exceptionPassthrough
      this.targetApiVersion = targetApiVersion
      this.autoHotReload = autoHotReload
    }

    return ModuleLoad.Loaded(preLoadedApk)
  }

  /**
   * Stages a module's ABI-matched native libraries under [root]/lib/[packageName].
   * Returns null when the module ships nothing for this ABI or the copy failed.
   */
  fun stageNativeLibraries(root: Path, packageName: String, apkPath: String): String? =
      runCatching {
            check(
                packageName.isNotBlank() &&
                    packageName != "." &&
                    ".." !in packageName &&
                    '/' !in packageName &&
                    '\\' !in packageName)
            val apk = File(apkPath)
            val dir = root.resolve("lib").resolve(packageName)

            // Re-extract only when the APK behind the copy changed. Getting this wrong in the
            // lenient direction would leave system_server running a module's superseded native
            // code, so the framework's own version is part of the stamp as well.
            val stamp = "${apk.length()}:${apk.lastModified()}:${BuildConfig.VERSION_CODE}"
            val stampFile = dir.resolve(".stamp").toFile()
            if (stampFile.isFile && stampFile.readText() == stamp) return@runCatching dir.toString()

            val abis =
                if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS

            ZipFile(apk).use { zip ->
              val libraries =
                  zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".so") }
                      .toList()
              val abi =
                  abis.firstOrNull { abi -> libraries.any { it.name.startsWith("lib/$abi/") } }
                      ?: return@runCatching null

              dir.toFile().deleteRecursively()
              Files.createDirectories(dir)

              libraries
                  .filter { it.name.startsWith("lib/$abi/") }
                  .forEach { entry ->
                    val target = dir.resolve(entry.name.substringAfterLast('/'))
                    zip.getInputStream(entry).use { input ->
                      Files.newOutputStream(target).use { input.copyTo(it) }
                    }
                    Os.chmod(target.toString(), "644".toInt(8))
                  }

              stampFile.writeText(stamp)
              // The daemon runs with a zero umask, so every mode here is set rather than inherited.
              Os.chmod(stampFile.absolutePath, "644".toInt(8))
              // The misc root is searchable but not listable; the staged tree keeps that shape, and
              // the label is what actually decides whether system_server may map these files.
              Os.chmod(dir.parent.toString(), "711".toInt(8))
              Os.chmod(dir.toString(), "711".toInt(8))
              FileSystem.setSelinuxContextRecursive(dir, "u:object_r:xposed_data:s0")
              SELinux.setFileContext(dir.parent.toString(), "u:object_r:xposed_data:s0")
              dir.toString()
            }
          }
          .onFailure { Log.e(TAG, "Failed to stage the native libraries of $packageName", it) }
          .getOrNull()

  /** Drops staged libraries belonging to modules that are no longer bound for system_server. */
  fun pruneStagedNativeLibraries(root: Path?, keep: Set<String>) {
    if (root == null) return
    runCatching {
          val libRoot = root.resolve("lib")
          if (!libRoot.isDirectory()) return
          Files.list(libRoot).use { stream ->
            stream
                .filter { it.fileName.toString() !in keep }
                .forEach { path ->
                  // Remove the link itself, never its target, if a staged entry was replaced.
                  if (Files.isSymbolicLink(path)) Files.deleteIfExists(path)
                  else path.toFile().deleteRecursively()
                }
          }
        }
        .onFailure { Log.e(TAG, "Failed to prune staged native libraries", it) }
  }

  // Matches the manager's leading-integer parsing, including values such as "101.0".
  private fun leadingInt(value: String?): Int =
      value?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
}
