// Host test for the HyperOS module selection and identity rules (pure Kotlin). Run via run.sh.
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
    runtime: Int = HyosSelection.RUNTIME_HYOS,
    app: String = "com.miui.weather2",
    user: Int = 0,
    apk: String? = "/data/app/$mod/base.apk",
) = HyosScopeRow(mod, apk, enabled, runtime, app, user)

fun main() {
  test("runtime constants") {
    check(HyosSelection.RUNTIME_XPOSED == 0 && HyosSelection.RUNTIME_HYOS == 1)
    check(HyosSelection.LIB_NAME == "libvxh_module.so")
  }

  test("select keeps only enabled, hyos, scoped rows") {
    val rows =
        listOf(
            row("hyos.ok"),
            row("hyos.disabled", enabled = false),
            row("xposed.mod", runtime = HyosSelection.RUNTIME_XPOSED),
            row("hyos.other.app", app = "com.miui.home"),
            row("hyos.other.user", user = 10),
            row("hyos.unknown.runtime", runtime = 2),
        )
    val got = HyosSelection.select(rows, "com.miui.weather2", 0).map { it.modulePkg }
    check(got == listOf("hyos.ok")) { "got $got" }
  }

  test("select with no scope rows is empty") {
    check(HyosSelection.select(emptyList(), "com.miui.weather2", 0).isEmpty())
    check(HyosSelection.select(listOf(row("hyos.ok")), "com.miui.gallery", 0).isEmpty())
  }

  test("select scopes by user") {
    val rows = listOf(row("a", user = 0), row("b", user = 10))
    check(HyosSelection.select(rows, "com.miui.weather2", 10).map { it.modulePkg } == listOf("b"))
  }

  test("select excludes lspd, dedups, sorted, capped") {
    val rows = listOf(row("lspd"), row("z.mod"), row("a.mod"), row("a.mod"))
    check(HyosSelection.select(rows, "com.miui.weather2", 0).map { it.modulePkg } == listOf("a.mod", "z.mod"))
    val many = (0 until 20).map { row("m%02d".format(it)) }
    val sel = HyosSelection.select(many, "com.miui.weather2", 0)
    check(sel.size == HyosProtocol.MAX_MODULES && sel.first().modulePkg == "m00")
  }

  test("select_includes_row_with_empty_apkPath") {
    // enableModule stores apk_path "" and ConfigCache never fills it for a HyperOS APK.
    val rows = listOf(row("blank", apk = ""), row("noapk", apk = null))
    check(HyosSelection.select(rows, "com.miui.weather2", 0).map { it.modulePkg } == listOf("blank", "noapk"))
  }

  test("apk candidates: pm paths win, stored is fallback, none -> skipped") {
    // no apk anywhere -> nothing to try, so resolve skips the row
    check(HyosSelection.apkCandidates(emptyList(), "").isEmpty())
    check(HyosSelection.apkCandidates(emptyList(), null).isEmpty())
    check(HyosSelection.apkCandidates(listOf("", ""), "").isEmpty())
    // pm path wins over stored path (tried first)
    check(HyosSelection.apkCandidates(listOf("/pm/base.apk", "/pm/split.apk"), "/old/base.apk") ==
        listOf("/pm/base.apk", "/pm/split.apk", "/old/base.apk"))
    // stored path used when pm gives none
    check(HyosSelection.apkCandidates(emptyList(), "/old/base.apk") == listOf("/old/base.apk"))
    // duplicates collapse
    check(HyosSelection.apkCandidates(listOf("/a.apk"), "/a.apk") == listOf("/a.apk"))
  }

  test("lib entry picks first abi present") {
    val present = setOf("lib/armeabi-v7a/libvxh_module.so", "lib/arm64-v8a/libvxh_module.so", "lib/x86/libother.so")
    check(HyosSelection.libEntryFor(listOf("arm64-v8a", "armeabi-v7a")) { it in present } ==
        "lib/arm64-v8a/libvxh_module.so")
    check(HyosSelection.libEntryFor(listOf("x86_64", "armeabi-v7a")) { it in present } ==
        "lib/armeabi-v7a/libvxh_module.so")
    check(HyosSelection.libEntryFor(listOf("x86")) { it in present } == null)
    check(HyosSelection.libEntryFor(emptyList()) { true } == null)
  }

  test("entries map module to reply entry") {
    val mods = listOf(HyosModule("com.mod", "/a.apk", "lib/arm64-v8a/libvxh_module.so", "cfg"))
    check(HyosSelection.toEntries(mods) == listOf(ModuleEntry("com.mod", "libvxh_module.so", "cfg")))
  }

  test("config over limit becomes empty") {
    check(HyosSelection.clampConfig("x".repeat(4096)).length == 4096)
    check(HyosSelection.clampConfig("x".repeat(4097)) == "")
    check(HyosSelection.clampConfig(null) == "")
    // limit is on UTF-8 bytes, not chars
    check(HyosSelection.clampConfig("é".repeat(2049)) == "")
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
