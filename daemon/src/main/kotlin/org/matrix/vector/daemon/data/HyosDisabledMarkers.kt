package org.matrix.vector.daemon.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.matrix.vector.daemon.env.HyosProtocol

// Pure Kotlin (no `android.*`), host-tested by `daemon/src/test-host/run.sh`.

/**
 * The companion in libzygisk.so disables a HyperOS module for one app by writing
 * `<stateDir>/disabled/<package>/<moduleId>` where moduleId is `<modulePackage>:<libName>` (after a crash or a hung init; see companion.cpp).
 * Re-enabling the module in the manager (toggle off, then on) goes through
 * `ModuleDatabase.enableModule`, which calls [clear] with the module PACKAGE so the module loads into every app again.
 */
object HyosDisabledMarkers {
  /** The companion's state directory (sentinel/, disabled/, strikes/); see companion.h. */
  val STATE_DIR: String get() = HyosProtocol.STATE_ROOT

  /** Same rule as the companion's SafeComponent: one plain path component. */
  fun isSafeId(id: String): Boolean =
      id.isNotEmpty() && id != "." && !id.contains('/') && !id.contains("..") && !id.contains('\u0000')

  /**
   * Deletes, for every app package under `disabled/`, the markers of module package [moduleId]:
   * the exact name `<moduleId>` and any `<moduleId>:<lib>` (no other prefix, so `com.a` never
   * clears `com.ab:lib.so`). Returns how many markers were removed. A missing directory is not an error; an unsafe [moduleId] removes nothing. Package
   * directories that are symlinks are skipped, and only the marker itself is deleted (never what a
   * symlinked marker points to).
   */
  fun clear(stateDir: File, moduleId: String): Int {
    if (!isSafeId(moduleId)) return 0
    val disabled = File(stateDir, "disabled").toPath()
    if (!Files.isDirectory(disabled, LinkOption.NOFOLLOW_LINKS)) return 0
    var removed = 0
    val pkgs = disabled.toFile().listFiles() ?: return 0
    for (pkg in pkgs) {
      val pkgPath = pkg.toPath()
      if (!Files.isDirectory(pkgPath, LinkOption.NOFOLLOW_LINKS)) continue
      val markers = pkg.listFiles() ?: continue
      for (m in markers) {
        if (m.name != moduleId && !m.name.startsWith("$moduleId:")) continue
        if (runCatching { Files.deleteIfExists(m.toPath()) }.getOrDefault(false)) removed++
      }
    }
    return removed
  }
}
