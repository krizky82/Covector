import org.matrix.vector.daemon.data.HyosLru

private var failures = 0

private fun check(name: String, ok: Boolean) {
  if (!ok) {
    println("FAIL: $name")
    failures++
  }
}

fun main() {
  val removed = mutableListOf<String>()
  val c = HyosLru<String, String>(3, 100) { k, _ -> removed += k }
  check("put ok", c.put("a", "A", 40))
  check("put ok 2", c.put("b", "B", 40))
  check("get", c.get("a") == "A")
  // a is now most recent; adding c (40) exceeds 100 -> evict eldest = b
  c.put("c", "C", 40)
  check("evicted lru by weight", c.get("b") == null && c.get("a") == "A" && c.get("c") == "C")
  check("onRemove b", removed == listOf("b"))
  check("weight tracked", c.weight == 80L)
  check("too heavy refused", !c.put("big", "X", 101) && c.get("big") == null && c.size == 2)
  // replace releases the old value
  removed.clear()
  c.put("a", "A2", 10)
  check("replace removes old", removed == listOf("a") && c.get("a") == "A2" && c.weight == 50L)
  // entry-count bound
  c.put("d", "D", 1)
  c.put("e", "E", 1)
  check("count bound", c.size == 3)
  removed.clear()
  c.removeWhere { it == "d" || it == "e" }
  check("removeWhere", removed.sorted() == listOf("d", "e") && c.size == 1)
  c.clear()
  check("clear", c.size == 0 && c.weight == 0L)
  // single entry exactly at budget is kept
  val d = HyosLru<String, String>(2, 10)
  check("exact budget", d.put("x", "X", 10) && d.get("x") == "X")
  if (failures > 0) {
    println("$failures failure(s)")
    kotlin.system.exitProcess(1)
  }
}
