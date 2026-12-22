package org.matrix.vector.daemon.env

import java.io.File

/** Pure classifier for the HyperOS runtime status exposed to the manager. */
object HyosRuntimeStatus {
  const val UNAVAILABLE: Int = 0
  const val READY: Int = 1
  const val DEGRADED: Int = 2
  const val DISABLED: Int = 3

  @Volatile private var runtimePresentCache: Boolean? = null

  /**
   * HyperOS native module runtime is present when the system provides the hyos_spawner process
   * that Zygisk Next uses to host HYOS companion modules. Non-HyperOS ROMs lack it, so the Hyos
   * socket/service would be unused and should stay disabled while normal Xposed features continue.
   */
  fun isRuntimePresent(): Boolean =
      runtimePresentCache
          ?: (File("/system_ext/bin/hyos_spawner").exists() || File("/system/bin/hyos_spawner").exists())
              .also { runtimePresentCache = it }

  fun stateOf(
      attempted: Boolean,
      listening: Boolean,
      failed: Boolean,
      snapshotValid: Boolean,
      tokenReady: Boolean,
      runtimePresent: Boolean = true,
  ): Int =
      when {
        !runtimePresent -> DISABLED
        !tokenReady -> DISABLED
        !attempted -> UNAVAILABLE
        failed || !listening -> DEGRADED
        !snapshotValid -> DEGRADED
        else -> READY
      }
}
