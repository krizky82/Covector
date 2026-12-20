package org.matrix.vector.daemon.env

/** Pure classifier for the HyperOS runtime status exposed to the manager. */
object HyosRuntimeStatus {
  const val UNAVAILABLE: Int = 0
  const val READY: Int = 1
  const val DEGRADED: Int = 2
  const val DISABLED: Int = 3

  fun stateOf(
      attempted: Boolean,
      listening: Boolean,
      failed: Boolean,
      snapshotValid: Boolean,
      tokenReady: Boolean,
  ): Int =
      when {
        !tokenReady -> DISABLED
        !attempted -> UNAVAILABLE
        failed || !listening -> DEGRADED
        !snapshotValid -> DEGRADED
        else -> READY
      }
}
