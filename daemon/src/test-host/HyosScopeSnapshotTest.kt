import org.matrix.vector.daemon.data.HyosScopeSnapshot
import org.matrix.vector.daemon.data.HyosScopeSnapshot.Current
import org.matrix.vector.daemon.data.HyosScopeSnapshot.FileStamp

private var failures = 0

private fun check(name: String, ok: Boolean) {
  if (!ok) {
    println("FAIL: $name")
    failures++
  }
}

fun main() {
  val files = listOf(FileStamp("/db", 77), FileStamp("/db-wal", 0))
  val text =
      HyosScopeSnapshot.format(
          1000, files, listOf("b.app" to 0, "a.app" to 10, "a.app" to 0, "a.app" to 0))
  check(
      "format",
      text == "VXS1\nt0 1000\nfile 77 /db\nfile 0 /db-wal\napp 0 a.app\napp 0 b.app\napp 10 a.app\n")

  fun valid(t0: Long, cur: Map<String, Current>) = HyosScopeSnapshot.isValid(t0, files) { cur[it] }

  check("unchanged db, wal absent", valid(1000, mapOf("/db" to Current(77, 500))))
  check("db modified long before t0", valid(1000, mapOf("/db" to Current(77, 974))))
  check("db modified just inside the margin before t0", !valid(1000, mapOf("/db" to Current(77, 976))))
  check("margin boundary is valid", valid(1000, mapOf("/db" to Current(77, 975))))
  check("db modified at t0", !valid(1000, mapOf("/db" to Current(77, 1000))))
  check("db modified after t0", !valid(1000, mapOf("/db" to Current(77, 1500))))
  check("db replaced (inode)", !valid(1000, mapOf("/db" to Current(78, 10))))
  check("db gone", !valid(1000, emptyMap()))
  check(
      "wal appeared",
      !valid(1000, mapOf("/db" to Current(77, 10), "/db-wal" to Current(5, 10))))
  check("no files recorded is trivially valid", HyosScopeSnapshot.isValid(1, emptyList()) { null })

  if (failures > 0) {
    println("$failures failure(s)")
    kotlin.system.exitProcess(1)
  }
  println("HyosScopeSnapshotTest: all passed")
}
