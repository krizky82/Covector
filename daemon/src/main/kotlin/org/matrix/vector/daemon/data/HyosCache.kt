package org.matrix.vector.daemon.data

// Pure Kotlin (no `android.*`): host-tested by `daemon/src/test-host/run.sh`.

/**
 * A least-recently-used cache bounded by entry count and total weight (bytes). Not thread-safe:
 * callers synchronize. [onRemove] runs for every entry that leaves the cache (evicted, replaced or
 * removed), so owners of resources can release them.
 */
class HyosLru<K : Any, V : Any>(
    private val maxEntries: Int,
    private val maxWeight: Long,
    private val onRemove: (K, V) -> Unit = { _, _ -> },
) {
  private class Slot<V>(val value: V, val weight: Long)

  private val map = LinkedHashMap<K, Slot<V>>(16, 0.75f, true)
  var weight: Long = 0
    private set

  val size: Int
    get() = map.size

  fun get(key: K): V? = map[key]?.value

  /** Stores [value]; false (nothing stored, nothing removed) if [weight] alone exceeds the budget. */
  fun put(key: K, value: V, weight: Long): Boolean {
    if (weight < 0 || weight > maxWeight) return false
    remove(key)
    map[key] = Slot(value, weight)
    this.weight += weight
    while (map.size > maxEntries || this.weight > maxWeight) {
      val eldest = map.entries.first()
      if (eldest.key == key) break // never evict what was just stored
      remove(eldest.key)
    }
    return true
  }

  fun remove(key: K) {
    val s = map.remove(key) ?: return
    weight -= s.weight
    onRemove(key, s.value)
  }

  /** Removes every entry whose key matches [pred]. */
  fun removeWhere(pred: (K) -> Boolean) {
    for (k in map.keys.filter(pred)) remove(k)
  }

  fun clear() {
    for (k in map.keys.toList()) remove(k)
  }
}
