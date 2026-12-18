import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import org.matrix.vector.daemon.data.HyosStoredEntry
import org.matrix.vector.daemon.data.HyosZip

private var failures = 0

private fun check(name: String, ok: Boolean) {
  if (!ok) {
    println("FAIL: $name")
    failures++
  }
}

private fun le(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * it)).toByte() }

private class Ent(val name: String, val data: ByteArray, val stored: Boolean, val pad: Int)

/** Builds a zip by hand: [pad] bytes of extra field before each entry's data (to control alignment). */
private fun buildZip(entries: List<Ent>, comment: String = ""): Pair<ByteArray, Map<String, Long>> {
  val out = ByteArrayOutputStream()
  val dataOffsets = HashMap<String, Long>()
  val central = ByteArrayOutputStream()
  for (e in entries) {
    val localOffset = out.size().toLong()
    val nm = e.name.toByteArray()
    val extra = ByteArray(e.pad)
    val crc = CRC32().also { it.update(e.data) }.value
    val method = if (e.stored) 0 else 8
    out.write(le(0x04034b50, 4)); out.write(le(20, 2)); out.write(le(0, 2)); out.write(le(method.toLong(), 2))
    out.write(le(0, 4)); out.write(le(crc, 4)); out.write(le(e.data.size.toLong(), 4)); out.write(le(e.data.size.toLong(), 4))
    out.write(le(nm.size.toLong(), 2)); out.write(le(extra.size.toLong(), 2)); out.write(nm); out.write(extra)
    dataOffsets[e.name] = out.size().toLong()
    out.write(e.data)
    central.write(le(0x02014b50, 4)); central.write(le(20, 2)); central.write(le(20, 2)); central.write(le(0, 2))
    central.write(le(method.toLong(), 2)); central.write(le(0, 4)); central.write(le(crc, 4))
    central.write(le(e.data.size.toLong(), 4)); central.write(le(e.data.size.toLong(), 4))
    central.write(le(nm.size.toLong(), 2)); central.write(le(0, 2)); central.write(le(0, 2))
    central.write(le(0, 2)); central.write(le(0, 2)); central.write(le(0, 4)); central.write(le(localOffset, 4)); central.write(nm)
  }
  val cdOffset = out.size().toLong()
  out.write(central.toByteArray())
  val cm = comment.toByteArray()
  out.write(le(0x06054b50, 4)); out.write(le(0, 2)); out.write(le(0, 2))
  out.write(le(entries.size.toLong(), 2)); out.write(le(entries.size.toLong(), 2))
  out.write(le(central.size().toLong(), 4)); out.write(le(cdOffset, 4)); out.write(le(cm.size.toLong(), 2)); out.write(cm)
  return out.toByteArray() to dataOffsets
}

private fun locate(zip: ByteArray, name: String, align: Long): HyosStoredEntry? =
    HyosZip.locateStored(zip.size.toLong(), { pos, buf ->
      if (pos < 0 || pos + buf.size > zip.size) false else { System.arraycopy(zip, pos.toInt(), buf, 0, buf.size); true }
    }, name, align)

fun main() {
  val lib = ByteArray(5000) { (it % 251).toByte() }
  // header = 30 + name(len) + pad; choose pad so data lands on 4096.
  val name = "lib/arm64-v8a/libx.so"
  val pad = 4096 - 30 - name.length
  val (z, offs) = buildZip(listOf(Ent("a.txt", "hello".toByteArray(), true, 0), Ent(name, lib, true, 0)))
  // First entry sits at 0 so the second's data is unaligned without padding.
  check("unaligned stored entry refused", locate(z, name, 4096) == null)
  check("unaligned accepted at align 1", locate(z, name, 1) == HyosStoredEntry(offs[name]!!, 5000))

  // Align by padding the first entry's extra field instead.
  val firstDataEnd = 30 + "a.txt".length + 5
  val localHdr2 = 30 + name.length
  val pad1 = (4096 - ((firstDataEnd + localHdr2) % 4096)) % 4096
  val (z2, offs2) = buildZip(listOf(Ent("a.txt", "hello".toByteArray(), true, pad1), Ent(name, lib, true, 0)))
  val hit = locate(z2, name, 4096)
  check("aligned stored entry found", hit != null && hit.offset == offs2[name] && hit.offset % 4096 == 0L && hit.size == 5000L)
  check("bytes at offset are the library", hit != null && z2.copyOfRange(hit.offset.toInt(), hit.offset.toInt() + 5000).contentEquals(lib))

  val (z3, _) = buildZip(listOf(Ent(name, lib, false, pad)))
  check("deflated entry refused", locate(z3, name, 4096) == null)
  check("missing entry", locate(z2, "lib/arm64-v8a/other.so", 4096) == null)
  check("prefix name is not a match", locate(z2, "lib/arm64-v8a/libx.s", 1) == null)

  val (z4, o4) = buildZip(listOf(Ent(name, lib, true, pad)), comment = "a comment after the directory")
  check("with trailing comment", locate(z4, name, 4096) == HyosStoredEntry(o4[name]!!, 5000))

  check("empty / truncated input", locate(ByteArray(0), name, 4096) == null && locate(z2.copyOf(40), name, 4096) == null)
  check("garbage", locate(ByteArray(200) { 7 }, name, 4096) == null)
  // Corrupt the local header signature.
  val bad = z4.copyOf().also { it[0] = 0 }
  check("bad local signature", locate(bad, name, 4096) == null)
  check("zero align refused", locate(z4, name, 0) == null)

  if (failures > 0) {
    println("$failures failure(s)")
    kotlin.system.exitProcess(1)
  }
  println("HyosZipTest: all passed")
}
