// Host test for HyosDisabledMarkers (pure Kotlin): re-enabling a HyperOS module clears the
// companion's disabled/<package>/<moduleId> markers. Run via run.sh.
import java.io.File
import java.nio.file.Files
import org.matrix.vector.daemon.data.HyosDisabledMarkers

private val tests = linkedMapOf<String, () -> Unit>()

private fun test(name: String, body: () -> Unit) {
  tests[name] = body
}

private fun tempStateDir(): File = Files.createTempDirectory("vxh-markers").toFile()

private fun marker(state: File, pkg: String, id: String): File =
    File(state, "disabled/$pkg/$id").also {
      it.parentFile.mkdirs()
      it.writeText("")
    }

fun main() {
  test("ClearDisabledMarkers_RemovesModuleAcrossPackages") {
    val state = tempStateDir()
    try {
      val a = marker(state, "com.miui.weather2", "com.example.mod")
      val b = marker(state, "com.miui.home", "com.example.mod")
      val removed = HyosDisabledMarkers.clear(state, "com.example.mod")
      check(removed == 2) { "removed $removed" }
      check(!a.exists() && !b.exists())
      check(File(state, "disabled/com.miui.weather2").isDirectory) // package dirs stay
    } finally {
      state.deleteRecursively()
    }
  }

  test("ClearDisabledMarkers_LeavesOtherModules") {
    val state = tempStateDir()
    try {
      marker(state, "com.miui.weather2", "com.example.mod")
      val other = marker(state, "com.miui.weather2", "com.example.other")
      val prefix = marker(state, "com.miui.home", "com.example.mod2")
      val sentinel = File(state, "sentinel/com.miui.weather2/com.example.mod")
      sentinel.parentFile.mkdirs()
      sentinel.writeText("1 2\n")
      check(HyosDisabledMarkers.clear(state, "com.example.mod") == 1)
      check(other.exists() && prefix.exists())
      check(sentinel.exists()) // only disabled markers are touched
    } finally {
      state.deleteRecursively()
    }
  }

  test("ClearDisabledMarkers_ClearsColonSuffixedIds_NotOtherPrefixes") {
    val state = tempStateDir()
    try {
      val a = marker(state, "com.miui.home", "com.a:libx.so")
      val b = marker(state, "com.miui.home", "com.a:liby.so")
      val c = marker(state, "com.miui.weather2", "com.a")
      val neighbour = marker(state, "com.miui.home", "com.ab:lib.so")
      val dotted = marker(state, "com.miui.home", "com.a.b:lib.so")
      check(HyosDisabledMarkers.clear(state, "com.a") == 3)
      check(!a.exists() && !b.exists() && !c.exists())
      check(neighbour.exists() && dotted.exists())
    } finally {
      state.deleteRecursively()
    }
  }

  test("ClearDisabledMarkers_MissingDir_NoError") {
    val state = tempStateDir()
    try {
      check(HyosDisabledMarkers.clear(state, "com.example.mod") == 0)
      check(HyosDisabledMarkers.clear(File(state, "does-not-exist"), "com.example.mod") == 0)
      File(state, "disabled").writeText("not a dir")
      check(HyosDisabledMarkers.clear(state, "com.example.mod") == 0)
    } finally {
      state.deleteRecursively()
    }
  }

  test("ClearDisabledMarkers_RejectsTraversalId") {
    val state = tempStateDir()
    try {
      val victim = File(state, "victim")
      victim.writeText("keep")
      val pkgVictim = marker(state, "com.miui.weather2", "keep")
      for (id in listOf("", ".", "..", "../victim", "../../victim", "a/b", "x\u0000y", "..x")) {
        check(HyosDisabledMarkers.clear(state, id) == 0) { "id '$id'" }
      }
      check(victim.exists() && pkgVictim.exists())
      check(File(state, "disabled/com.miui.weather2").isDirectory)
      check(!HyosDisabledMarkers.isSafeId("../victim") && HyosDisabledMarkers.isSafeId("com.example.mod"))
    } finally {
      state.deleteRecursively()
    }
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
  println("HyosDisabledMarkersTest: ${tests.size - failed}/${tests.size} passed")
  if (failed != 0) kotlin.system.exitProcess(1)
}
