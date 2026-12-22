// Host test for the HyperOS runtime state classifier (pure Kotlin).
import org.matrix.vector.daemon.env.HyosRuntimeStatus

private val tests = linkedMapOf<String, () -> Unit>()

private fun test(name: String, body: () -> Unit) {
  tests[name] = body
}

fun main() {
  test("runtime is unavailable until a start is attempted") {
    check(HyosRuntimeStatus.stateOf(false, false, false, false, true) == HyosRuntimeStatus.UNAVAILABLE)
  }

  test("runtime is ready only when listening and the snapshot is valid") {
    check(HyosRuntimeStatus.stateOf(true, true, false, true, true) == HyosRuntimeStatus.READY)
  }

  test("an invalid scope snapshot degrades a listening runtime") {
    check(HyosRuntimeStatus.stateOf(true, true, false, false, true) == HyosRuntimeStatus.DEGRADED)
  }

  test("a failed runtime is degraded") {
    check(HyosRuntimeStatus.stateOf(true, false, true, true, true) == HyosRuntimeStatus.DEGRADED)
  }

  test("a missing install token disables the runtime") {
    check(HyosRuntimeStatus.stateOf(true, true, false, true, false) == HyosRuntimeStatus.DISABLED)
  }

  test("a missing HyperOS runtime disables the feature even when token is ready") {
    check(HyosRuntimeStatus.stateOf(true, true, false, true, true, false) == HyosRuntimeStatus.DISABLED)
    check(HyosRuntimeStatus.stateOf(false, false, false, false, true, false) == HyosRuntimeStatus.DISABLED)
  }

  var failed = 0
  for ((name, body) in tests) {
    try {
      body()
      println("PASS: $name")
    } catch (e: Throwable) {
      failed++
      println("FAIL: $name — ${e.message}")
    }
  }
  if (failed > 0) throw AssertionError("$failed test(s) failed")
}
