package org.matrix.vector.daemon.data

/** Pure helper: which scoped packages actually have an enabled native_init module. */
object HyosHookPackages {
  fun onlyNative(rows: List<Pair<String, Boolean>>): Set<String> =
      rows.filter { it.second }.map { it.first }.toSet()
}
