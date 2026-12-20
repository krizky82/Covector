// Host test for the HyperOS wire codec (pure Kotlin, no Android). Run via run.sh.
import org.matrix.vector.daemon.env.HyosProtocol
import org.matrix.vector.daemon.env.HyosProtocol.ModuleEntry
import org.matrix.vector.daemon.env.HyosProtocol.Request

private fun hex(s: String): ByteArray {
  val c = s.filter { !it.isWhitespace() }
  return ByteArray(c.length / 2) { c.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

private fun le(x: Int) = byteArrayOf(x.toByte(), (x shr 8).toByte(), (x shr 16).toByte(), (x shr 24).toByte())

private fun frame(type: Int, payload: ByteArray, magic: Int = HyosProtocol.MAGIC, plen: Int = payload.size) =
    le(magic) + le(type) + le(plen) + payload

private fun le64(x: Long) = ByteArray(8) { (x ushr (8 * it)).toByte() }

private fun str(s: String): ByteArray = s.toByteArray().let { le(it.size) + it }

// Example from the Task 3 report: Request{uid=10143, package="com.a", process="com.a:r"}.
private val EXAMPLE_REQUEST =
    hex("565848320100000018000000 9f270000 05000000 636f6d2e61 07000000 636f6d2e613a72")

private val tests = linkedMapOf<String, () -> Unit>()

private fun test(name: String, body: () -> Unit) {
  tests[name] = body
}

fun main() {
  test("constants") {
    check(HyosProtocol.MAGIC == 0x32485856)
    check(HyosProtocol.TYPE_REQUEST == 1 && HyosProtocol.TYPE_REPLY == 2 && HyosProtocol.TYPE_DONE == 3)
    check(HyosProtocol.MAX_MODULES == 16 && HyosProtocol.MAX_STR == 4096 && HyosProtocol.MAX_MSG == 262144)
    check(HyosProtocol.HEADER_SIZE == 12)
    check(HyosProtocol.DAEMON_SOCKET_PATH == HyosProtocol.STATE_ROOT + "/s")
    check(HyosProtocol.STATE_ROOT == "/data/adb/" + HyosProtocol.token)
    val original = HyosProtocol.token
    HyosProtocol.configure("short")
    check(HyosProtocol.token == original) { "invalid token must be ignored" }
    HyosProtocol.configure("abc123DEF4567890abc123DEF4567890")
    check(HyosProtocol.token == "abc123DEF4567890abc123DEF4567890")
    check(HyosProtocol.DAEMON_SOCKET_PATH == "/data/adb/abc123DEF4567890abc123DEF4567890/s")
    HyosProtocol.configure(original)
  }

  test("example request decodes") {
    check(EXAMPLE_REQUEST.size == 36)
    val r = HyosProtocol.decodeRequest(EXAMPLE_REQUEST)
    check(r == Request(10143, "com.a", "com.a:r")) { "got $r" }
  }

  test("example request re-encodes to same bytes") {
    val r = HyosProtocol.decodeRequest(EXAMPLE_REQUEST)!!
    check(HyosProtocol.encodeRequest(r).contentEquals(EXAMPLE_REQUEST))
    check(HyosProtocol.encodeRequest(Request(10143, "com.a", "com.a:r")).contentEquals(EXAMPLE_REQUEST))
  }

  test("header parse gives payload length") {
    check(HyosProtocol.payloadLength(EXAMPLE_REQUEST.copyOf(12), HyosProtocol.TYPE_REQUEST) == 24)
    check(HyosProtocol.payloadLength(EXAMPLE_REQUEST.copyOf(12), HyosProtocol.TYPE_REPLY) == null)
    check(HyosProtocol.payloadLength(EXAMPLE_REQUEST.copyOf(11), HyosProtocol.TYPE_REQUEST) == null)
    val bad = EXAMPLE_REQUEST.copyOf(12).also { it[0] = 0 }
    check(HyosProtocol.payloadLength(bad, HyosProtocol.TYPE_REQUEST) == null)
    check(HyosProtocol.payloadLength(frame(1, ByteArray(0), plen = HyosProtocol.MAX_MSG - 11), 1) == null)
    check(HyosProtocol.payloadLength(frame(1, ByteArray(0), plen = HyosProtocol.MAX_MSG - 12), 1) ==
        HyosProtocol.MAX_MSG - 12)
    check(HyosProtocol.payloadLength(frame(1, ByteArray(0), plen = -1), 1) == null)
  }

  test("decode rejects bad magic") {
    val b = EXAMPLE_REQUEST.copyOf().also { it[3] = 0x31 }
    check(HyosProtocol.decodeRequest(b) == null)
  }

  test("decode rejects wrong type") {
    val b = EXAMPLE_REQUEST.copyOf().also { it[4] = 2 }
    check(HyosProtocol.decodeRequest(b) == null)
  }

  test("decode rejects payload_len mismatch") {
    val shorter = EXAMPLE_REQUEST.copyOf().also { it[8] = 23 }
    val longer = EXAMPLE_REQUEST.copyOf().also { it[8] = 25 }
    check(HyosProtocol.decodeRequest(shorter) == null)
    check(HyosProtocol.decodeRequest(longer) == null)
  }

  test("decode rejects truncated and trailing bytes") {
    check(HyosProtocol.decodeRequest(EXAMPLE_REQUEST.copyOf(35)) == null)
    check(HyosProtocol.decodeRequest(ByteArray(0)) == null)
    check(HyosProtocol.decodeRequest(ByteArray(11)) == null)
    // trailing garbage inside the payload (payload_len accounts for it)
    val p = le(10143) + str("com.a") + str("com.a:r") + byteArrayOf(0)
    check(HyosProtocol.decodeRequest(frame(1, p)) == null)
    // trailing garbage after the frame
    check(HyosProtocol.decodeRequest(EXAMPLE_REQUEST + byteArrayOf(0)) == null)
  }

  test("decode rejects over-limit string") {
    val big = "a".repeat(HyosProtocol.MAX_STR + 1)
    val p = le(1) + str(big) + str("x")
    check(HyosProtocol.decodeRequest(frame(1, p)) == null)
    val ok = le(1) + str("a".repeat(HyosProtocol.MAX_STR)) + str("x")
    check(HyosProtocol.decodeRequest(frame(1, ok)) != null)
  }

  test("decode rejects string length past end") {
    val p = le(1) + le(100) + "abc".toByteArray()
    check(HyosProtocol.decodeRequest(frame(1, p)) == null)
    val neg = le(1) + le(-1) + "abc".toByteArray()
    check(HyosProtocol.decodeRequest(frame(1, neg)) == null)
  }

  test("decode rejects over kMaxMsg") {
    check(HyosProtocol.decodeRequest(ByteArray(HyosProtocol.MAX_MSG + 1)) == null)
  }

  test("decode rejects invalid utf-8") {
    val p = le(1) + le(2) + byteArrayOf(0xC3.toByte(), 0x28) + str("x")
    check(HyosProtocol.decodeRequest(frame(1, p)) == null)
  }

  test("encode request over limit is empty") {
    check(HyosProtocol.encodeRequest(Request(1, "a".repeat(4097), "p")).isEmpty())
    check(HyosProtocol.encodeRequest(Request(1, "p", "a".repeat(4097))).isEmpty())
  }

  test("reply round trip") {
    val mods = listOf(ModuleEntry("com.mod.a", "libmodule.so", "cfg"), ModuleEntry("m2", "libmodule.so", ""))
    val enc = HyosProtocol.encodeReply(mods)
    check(enc.isNotEmpty())
    check(HyosProtocol.decodeReply(enc) == mods)
    val empty = HyosProtocol.encodeReply(emptyList())
    check(empty.contentEquals(frame(2, le(0)))) { "empty reply bytes" }
    check(HyosProtocol.decodeReply(empty) == emptyList<ModuleEntry>())
  }

  test("reply exact bytes") {
    val enc = HyosProtocol.encodeReply(listOf(ModuleEntry("i", "l", "c")))
    check(enc.contentEquals(frame(2, le(1) + str("i") + str("l") + str("c") + le64(0) + le64(0))))
  }

  test("reply limits") {
    val m = ModuleEntry("a", "b", "c")
    check(HyosProtocol.encodeReply(List(17) { m }).isEmpty())
    check(HyosProtocol.encodeReply(List(16) { m }).isNotEmpty())
    check(HyosProtocol.encodeReply(listOf(ModuleEntry("a", "b", "c".repeat(4097)))).isEmpty())
    val s = "x".repeat(4096)
    val max = HyosProtocol.encodeReply(List(16) { ModuleEntry(s, s, s) })
    check(max.isNotEmpty() && max.size <= HyosProtocol.MAX_MSG)
    check(HyosProtocol.decodeReply(max)!!.size == 16)
    // count > 16 on decode
    check(HyosProtocol.decodeReply(frame(2, le(17))) == null)
    // count larger than entries present
    check(HyosProtocol.decodeReply(frame(2, le(2) + str("i") + str("l") + str("c") + le64(0) + le64(0))) == null)
    check(HyosProtocol.decodeReply(EXAMPLE_REQUEST) == null)
  }

  test("reply carries the APK offset and size") {
    val e = ModuleEntry("m", "l.so", "", 0x1122334455L, 0x0A0B0C0DL)
    val enc = HyosProtocol.encodeReply(listOf(e))
    check(enc.contentEquals(frame(2, le(1) + str("m") + str("l.so") + str("") + le64(0x1122334455L) + le64(0x0A0B0C0DL))))
    check(HyosProtocol.decodeReply(enc) == listOf(e))
    // one without the other, negatives, and the pre-offset format are all refused
    check(HyosProtocol.encodeReply(listOf(ModuleEntry("m", "l", "", 5, 0))).isEmpty())
    check(HyosProtocol.encodeReply(listOf(ModuleEntry("m", "l", "", 0, 5))).isEmpty())
    check(HyosProtocol.encodeReply(listOf(ModuleEntry("m", "l", "", -1, -1))).isEmpty())
    check(HyosProtocol.decodeReply(frame(2, le(1) + str("m") + str("l") + str("") + le64(5) + le64(0))) == null)
    check(HyosProtocol.decodeReply(frame(2, le(1) + str("m") + str("l") + str("") + le64(0) + le64(5))) == null)
    check(HyosProtocol.decodeReply(frame(2, le(1) + str("m") + str("l") + str(""))) == null)
    check(HyosProtocol.decodeReply(frame(2, le(1) + str("m") + str("l") + str("") + le64(Long.MIN_VALUE) + le64(1))) == null)
  }

  test("done round trip and limits") {
    val d = HyosProtocol.encodeDone("com.mod.a")
    check(d.contentEquals(frame(3, str("com.mod.a"))))
    check(HyosProtocol.decodeDone(d) == "com.mod.a")
    check(HyosProtocol.encodeDone("").isEmpty())
    check(HyosProtocol.encodeDone("a".repeat(4097)).isEmpty())
    check(HyosProtocol.decodeDone(frame(3, str(""))) == null)
    check(HyosProtocol.decodeDone(frame(3, str("a") + byteArrayOf(1))) == null)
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
  println("HyosProtocolTest: ${tests.size - failed}/${tests.size} passed")
  if (failed != 0) kotlin.system.exitProcess(1)
}
