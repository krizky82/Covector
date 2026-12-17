// Host test for the module runtime rule (pure Kotlin). Run via run.sh.
// Kept identical, bar the imports, to manager-ui/src/test-host/ModuleRuntimeTest.kt: the daemon and
// the manager each carry a copy of the rule and must agree on it.
import org.matrix.vector.daemon.data.HYOS_LIB_ENTRY
import org.matrix.vector.daemon.data.ModuleRuntime
import org.matrix.vector.daemon.data.classifyRuntime
import org.matrix.vector.daemon.data.isHyosFlag

private val tests = linkedMapOf<String, () -> Unit>()

private fun test(name: String, body: () -> Unit) {
  tests[name] = body
}

private val withLib = listOf("AndroidManifest.xml", "classes.dex", "lib/arm64-v8a/libvxh_module.so")
private val noLib = listOf("AndroidManifest.xml", "classes.dex")

fun main() {
  test("lib entry constant") { check(HYOS_LIB_ENTRY == "lib/arm64-v8a/libvxh_module.so") }

  test("flag + arm64 lib -> HYOS") {
    check(classifyRuntime(xposedMarkers = false, hyosFlag = true, apkEntries = withLib) == ModuleRuntime.HYOS)
  }

  test("flag without lib -> not a module") {
    check(classifyRuntime(false, true, noLib) == null)
    check(classifyRuntime(false, true, emptyList()) == null)
  }

  test("xposed markers only -> XPOSED") {
    check(classifyRuntime(true, false, noLib) == ModuleRuntime.XPOSED)
    check(classifyRuntime(true, false, withLib) == ModuleRuntime.XPOSED)
  }

  test("both -> XPOSED (Xposed wins ties)") {
    check(classifyRuntime(true, true, withLib) == ModuleRuntime.XPOSED)
    check(classifyRuntime(true, true, noLib) == ModuleRuntime.XPOSED)
  }

  test("neither -> null") {
    check(classifyRuntime(false, false, noLib) == null)
    check(classifyRuntime(false, false, withLib) == null)
  }

  test("lib only for armeabi-v7a -> not HYOS") {
    val v7 = listOf("AndroidManifest.xml", "lib/armeabi-v7a/libvxh_module.so")
    check(classifyRuntime(false, true, v7) == null)
    check(classifyRuntime(false, true, listOf("lib/x86_64/libvxh_module.so")) == null)
  }

  test("lookalike entries are not the lib") {
    val near =
        listOf(
            "lib/arm64-v8a/libvxh_module.so.bak",
            "assets/lib/arm64-v8a/libvxh_module.so",
            "lib/arm64-v8a/libother.so",
        )
    check(classifyRuntime(false, true, near) == null)
  }

  test("flag value: Boolean true or string \"true\" only (caller-side parse)") {
    check(isHyosFlag(true))
    check(isHyosFlag("true"))
    check(isHyosFlag(" TRUE "))
    check(!isHyosFlag(false))
    check(!isHyosFlag("false"))
    check(!isHyosFlag("1"))
    check(!isHyosFlag(1))
    check(!isHyosFlag(""))
    check(!isHyosFlag(null))
    // A manifest saying "false" never makes a module HyperOS, lib or not.
    check(classifyRuntime(false, isHyosFlag("false"), withLib) == null)
  }

  var failed = 0
  for ((name, body) in tests) {
    try {
      body()
      println("  ok   $name")
    } catch (t: Throwable) {
      failed++
      println("  FAIL $name: $t")
    }
  }
  println("ModuleRuntimeTest: ${tests.size - failed}/${tests.size} passed")
  if (failed != 0) kotlin.system.exitProcess(1)
}
