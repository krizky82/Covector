// Host test for the HyperOS hook package filter (pure Kotlin).
import org.matrix.vector.daemon.data.HyosHookPackages

private val tests = linkedMapOf<String, () -> Unit>()
private fun test(name: String, body: () -> Unit) { tests[name] = body }

fun main() {
  test("only native-declaring packages are returned") {
    val got = HyosHookPackages.onlyNative(listOf("com.a" to true, "com.b" to false))
    check(got == setOf("com.a")) { "got $got" }
  }

  test("duplicate packages are collapsed") {
    val got =
        HyosHookPackages.onlyNative(
            listOf("com.a" to true, "com.a" to true, "com.b" to false))
    check(got == setOf("com.a")) { "got $got" }
  }

  test("no enabled scoped modules means no pills") {
    check(HyosHookPackages.onlyNative(emptyList()).isEmpty())
  }

  var failed = 0
  for ((name, body) in tests) {
    try { body(); println("PASS: $name") }
    catch (e: Throwable) { failed++; println("FAIL: $name — ${e.message}") }
  }
  if (failed > 0) throw AssertionError("$failed test(s) failed")
}
