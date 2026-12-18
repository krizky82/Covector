package org.matrix.vector.daemon.data

// Pure Kotlin (no `android.*`): host-tested by `daemon/src/test-host/run.sh`.

/** Where a stored (uncompressed) zip entry's bytes sit inside the archive file. */
data class HyosStoredEntry(val offset: Long, val size: Long)

/**
 * Finds an entry the dynamic linker can map straight out of an APK: stored (method 0, sizes equal,
 * not encrypted) with its data starting on a [align] boundary. Anything else, including zip64
 * archives and any malformed structure, gives null, and the caller falls back to extracting a copy.
 */
object HyosZip {
  private const val EOCD_SIG = 0x06054b50L
  private const val CEN_SIG = 0x02014b50L
  private const val LOC_SIG = 0x04034b50L
  private const val MAX_COMMENT = 65535
  private const val EOCD_SIZE = 22
  private const val MAX_CENTRAL_DIR = 8L * 1024 * 1024

  /** Reads exactly `buf.size` bytes at `pos` into `buf`; false on a short read. */
  fun interface ReadAt {
    fun read(pos: Long, buf: ByteArray): Boolean
  }

  private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

  private fun u32(b: ByteArray, o: Int): Long =
      (u16(b, o).toLong()) or (u16(b, o + 2).toLong() shl 16)

  fun locateStored(length: Long, reader: ReadAt, name: String, align: Long): HyosStoredEntry? {
    if (align <= 0 || length < EOCD_SIZE) return null
    // 1. End of central directory record.
    val tailLen = minOf(length, (EOCD_SIZE + MAX_COMMENT).toLong()).toInt()
    val tail = ByteArray(tailLen)
    if (!reader.read(length - tailLen, tail)) return null
    var e = tailLen - EOCD_SIZE
    while (e >= 0 && u32(tail, e) != EOCD_SIG) e--
    if (e < 0) return null
    val total = u16(tail, e + 10)
    val cdSize = u32(tail, e + 12)
    val cdOffset = u32(tail, e + 16)
    if (total == 0xffff || cdSize == 0xffffffffL || cdOffset == 0xffffffffL) return null // zip64
    if (cdSize <= 0 || cdSize > MAX_CENTRAL_DIR || cdOffset + cdSize > length) return null
    // 2. Central directory: find the entry.
    val cd = ByteArray(cdSize.toInt())
    if (!reader.read(cdOffset, cd)) return null
    val want = name.toByteArray(Charsets.UTF_8)
    var p = 0
    for (i in 0 until total) {
      if (p + 46 > cd.size || u32(cd, p) != CEN_SIG) return null
      val flags = u16(cd, p + 8)
      val method = u16(cd, p + 10)
      val comp = u32(cd, p + 20)
      val uncomp = u32(cd, p + 24)
      val nameLen = u16(cd, p + 28)
      val extraLen = u16(cd, p + 30)
      val commentLen = u16(cd, p + 32)
      val localOffset = u32(cd, p + 42)
      val next = p + 46 + nameLen + extraLen + commentLen
      if (next > cd.size) return null
      if (nameLen == want.size && matches(cd, p + 46, want)) {
        if (method != 0 || comp != uncomp || (flags and 1) != 0 || comp == 0L) return null
        if (comp == 0xffffffffL || localOffset == 0xffffffffL) return null
        // 3. Local header: the data starts after its own name and extra field.
        val loc = ByteArray(30)
        if (localOffset + 30 > length || !reader.read(localOffset, loc)) return null
        if (u32(loc, 0) != LOC_SIG) return null
        val data = localOffset + 30 + u16(loc, 26) + u16(loc, 28)
        if (data % align != 0L || data + comp > length) return null
        return HyosStoredEntry(data, comp)
      }
      p = next
    }
    return null
  }

  private fun matches(b: ByteArray, off: Int, want: ByteArray): Boolean {
    for (i in want.indices) if (b[off + i] != want[i]) return false
    return true
  }
}
