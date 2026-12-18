// Host test for the HyperOS native_init module selection and identity rules (pure Kotlin).
import org.matrix.vector.daemon.data.HyosIdentity
import org.matrix.vector.daemon.data.HyosIdentity.Verdict
import org.matrix.vector.daemon.data.HyosModule
import org.matrix.vector.daemon.data.HyosScopeRow
import org.matrix.vector.daemon.data.HyosSelection
import org.matrix.vector.daemon.env.HyosProtocol
import org.matrix.vector.daemon.env.HyosProtocol.ModuleEntry
import org.matrix.vector.daemon.env.HyosProtocol.Request

private val tests = linkedMapOf<String, () -> Unit>()

private fun test(name: String, body: () -> Unit) {
  tests[name] = body
}

private fun row(
    mod: String,
    enabled: Boolean = true,
    app: String = "com.miui.weather2",
    user: Int = 0,
    apk: String? = "/data/app/$mod/base.apk",
) = HyosScopeRow(mod, apk, enabled, app, user)

private fun mod(pkg: String, lib: String) =
    HyosModule("$pkg:$lib", pkg, "/data/app/$pkg/base.apk", "lib/arm64-v8a/$lib", lib, "")

fun main() {
  test("parseNativeList drops comments, blanks, traversal, non-so, dups") {
    val text = "# c\nlibA.so\n\n../evil.so\n/abs.so\nlibA.so\nnote.txt\n"
    check(HyosSelection.parseNativeList(text) == listOf("libA.so")) {
      "${HyosSelection.parseNativeList(text)}"
    }
    check(HyosSelection.parseNativeList("  libB.so \r\na\\b.so\nx..y.so\n") == listOf("libB.so"))
  }

  test("nativeLibs prefers modern, falls back to legacy when absent or empty") {
    check(HyosSelection.nativeLibs("a.so\n", "b.so\n") == listOf("a.so"))
    check(HyosSelection.nativeLibs("# nothing\n", "b.so\n") == listOf("b.so"))
    check(HyosSelection.nativeLibs("../x.so\n", "b.so\n") == listOf("b.so"))
    check(HyosSelection.nativeLibs(null, "b.so\n") == listOf("b.so"))
    check(HyosSelection.nativeLibs(null, null).isEmpty())
    check(HyosSelection.nativeLibs("", "").isEmpty())
  }

  test("select keeps only enabled rows for exact pkg/user, excludes lspd, sorted") {
    val rows =
        listOf(
            row("b.mod"),
            row("a.mod"),
            row("a.mod"),
            row("off.mod", enabled = false),
            row("other.app", app = "com.miui.home"),
            row("other.user", user = 10),
            row("lspd"))
    val picked = HyosSelection.select(rows, "com.miui.weather2", 0).map { it.modulePkg }
    check(picked == listOf("a.mod", "b.mod"))
  }

  test("select is not truncated and tolerates empty apk path") {
    val rows = (1..20).map { row("m%02d".format(it), apk = "") }
    check(HyosSelection.select(rows, "com.miui.weather2", 0).size == 20)
    check(HyosSelection.select(emptyList(), "p", 0).isEmpty())
  }

  test("apk candidates: pm paths win, stored is fallback") {
    check(HyosSelection.apkCandidates(listOf("/a", null, "/b"), "/c") == listOf("/a", "/b", "/c"))
    check(HyosSelection.apkCandidates(listOf(null), "") .isEmpty())
    check(HyosSelection.apkCandidates(listOf("/a"), "/a") == listOf("/a"))
  }

  test("libEntryFor picks first abi present, null when absent") {
    val lib = "libX.so"
    val arm64 = "lib/arm64-v8a/libX.so"
    val arm32 = "lib/armeabi-v7a/libX.so"
    check(HyosSelection.libEntryFor(listOf("arm64-v8a"), lib) { it == arm64 } == arm64)
    val both = listOf("arm64-v8a", "armeabi-v7a")
    check(HyosSelection.libEntryFor(both, lib) { it == arm32 } == arm32)
    check(HyosSelection.libEntryFor(listOf("arm64-v8a"), lib) { false } == null)
  }

  test("same lib basename in two modules gives distinct ids without slash") {
    val lib = "libandroidx.graphics.path.so"
    val mods = listOf(mod("a", lib), mod("b", lib))
    val entries = HyosSelection.toEntries(mods)
    check(entries.map { it.id } == listOf("a:$lib", "b:$lib"))
    check(entries.all { '/' !in it.id && it.libName == lib && it.config == "" })
    check(mods.map { it.id } == entries.map { it.id })
  }

  test("cap of 20 returns 16 in order") {
    val mods = (1..20).map { mod("m%02d".format(it), "libx.so") }
    val capped = HyosSelection.cap(mods)
    check(capped.size == HyosProtocol.MAX_MODULES && capped == mods.take(16))
    check(HyosSelection.cap(mods.take(3)) == mods.take(3))
  }

  test("entries map module to reply entry") {
    check(HyosSelection.toEntries(listOf(mod("a", "l.so"))) == listOf(ModuleEntry("a:l.so", "l.so", "")))
  }

  // Owner lookup stub: weather2 is uid 10143 in user 0 and 1010143 in user 10.
  val owners =
      mapOf(("com.miui.weather2" to 0) to 10143, ("com.miui.weather2" to 10) to 1010143, ("com.miui.home" to 0) to 10050)
  val ownerOf: (String, Int) -> Int? = { p, u -> owners[p to u] }

  test("identity: matching package served for derived user") {
    check(HyosIdentity.verdict(0, Request(10143, "com.miui.weather2", "com.miui.weather2"), ownerOf) ==
        Verdict.Serve("com.miui.weather2", 0))
    check(HyosIdentity.verdict(0, Request(1010143, "com.miui.weather2", "x"), ownerOf) ==
        Verdict.Serve("com.miui.weather2", 10))
  }

  test("identity: non-root peer rejected") {
    check(HyosIdentity.verdict(10143, Request(10143, "com.miui.weather2", "p"), ownerOf) == Verdict.RejectPeer)
    check(HyosIdentity.verdict(1000, Request(10143, "com.miui.weather2", "p"), ownerOf) == Verdict.RejectPeer)
    check(HyosIdentity.verdict(-1, Request(10143, "com.miui.weather2", "p"), ownerOf) == Verdict.RejectPeer)
  }

  test("identity: package mismatch gives empty reply") {
    // uid 10143 claims com.miui.home, which belongs to 10050
    check(HyosIdentity.verdict(0, Request(10143, "com.miui.home", "com.miui.home"), ownerOf) == Verdict.Empty)
    // right package, wrong user (same appId in user 10 claims user 0's package is impossible;
    // uid of user 10 for a package only in user 0 has no owner)
    check(HyosIdentity.verdict(0, Request(1010050, "com.miui.home", "p"), ownerOf) == Verdict.Empty)
    // unknown package
    check(HyosIdentity.verdict(0, Request(10143, "com.nope", "p"), ownerOf) == Verdict.Empty)
    check(HyosIdentity.verdict(0, Request(10143, "", "p"), ownerOf) == Verdict.Empty)
  }

  test("identity: non-target uids give empty reply without lookup") {
    var looked = false
    val spy: (String, Int) -> Int? = { _, _ -> looked = true; 0 }
    for (uid in listOf(0, 1000, 1037, 9999, 90000, 99999, 1090000, -5)) {
      check(HyosIdentity.verdict(0, Request(uid, "android", "p"), spy) == Verdict.Empty) { "uid $uid" }
    }
    check(!looked)
    check(HyosIdentity.isTargetUid(10000) && HyosIdentity.isTargetUid(89999) && HyosIdentity.isTargetUid(1010000))
  }

  test("identity: lookup failure gives empty reply") {
    val boom: (String, Int) -> Int? = { _, _ -> throw IllegalStateException("pm down") }
    check(HyosIdentity.verdict(0, Request(10143, "com.miui.weather2", "p"), boom) == Verdict.Empty)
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
  println("HyosSelectionTest: ${tests.size - failed}/${tests.size} passed")
  if (failed != 0) kotlin.system.exitProcess(1)
}
