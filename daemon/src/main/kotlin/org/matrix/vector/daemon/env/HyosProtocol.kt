package org.matrix.vector.daemon.env

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * The HyperOS runtime wire protocol, byte-for-byte the one in `zygisk/src/main/cpp/hyos/protocol.h`.
 *
 * Pure Kotlin on purpose (no `android.*`): it is compiled and tested on the host by
 * `daemon/src/test-host/run.sh`.
 *
 * Little-endian frame: u32 magic 'VXH2', u32 msg_type, u32 payload_len, payload. Strings are u32
 * byte length + UTF-8 bytes. Request = u32 uid + package + process. Reply = u32 count + per module
 * (id, lib_name, config, u64 lib_offset, u64 lib_size). Done = module id. Library fds travel out-of-band (SCM_RIGHTS), one per
 * Reply entry, in entry order.
 *
 * Decoders return null on anything malformed: bad magic or type, payload_len not equal to the bytes
 * that follow, trailing bytes, a string over [MAX_STR] or past the end, more than [MAX_MODULES],
 * a frame over [MAX_MSG], or a string that is not valid UTF-8. Encoders return an EMPTY array
 * whenever a limit would be violated; callers must treat that as failure.
 */
object HyosProtocol {
  /**
   * Per-install secret. The installer patches the placeholder in the native library and the
   * Zygisk .so with one fresh value; the daemon reads it back through Dex2OatServer at startup,
   * because DEX entries in the APK are compressed and cannot be patched in place.
   */
  const val DEFAULT_TOKEN = "5291374ceda0aef7c5d86cd2a4f6a3ac"
  @Volatile var token: String = DEFAULT_TOKEN
    private set

  fun configure(value: String) {
    if (value.length == DEFAULT_TOKEN.length && value.all { it.isLetterOrDigit() }) token = value
  }

  // A bare per-install token carries no framework name; the parent is KernelSU's module root.
  val STATE_ROOT: String get() = "/data/adb/" + token
  val DAEMON_SOCKET_PATH: String get() = STATE_ROOT + "/s"

  const val MAGIC = 0x32485856 // "VXH2" little-endian
  const val TYPE_REQUEST = 1
  const val TYPE_REPLY = 2
  const val TYPE_DONE = 3

  const val MAX_MODULES = 16
  const val MAX_STR = 4096
  const val MAX_MSG = 262144
  const val HEADER_SIZE = 12

  data class Request(val uid: Int, val packageName: String, val process: String)

  /**
   * [libOffset] == 0: the entry's fd is the library itself. Otherwise the fd is the module's APK and
   * the library is the stored zip entry at `[libOffset, libOffset + libSize)`; both are 0 or both
   * are positive.
   */
  data class ModuleEntry(
      val id: String,
      val libName: String,
      val config: String,
      val libOffset: Long = 0,
      val libSize: Long = 0,
  )

  private val EMPTY = ByteArray(0)

  // ---- encoding ----

  private class Writer {
    val out = ByteArrayOutputStream()
    var ok = true

    fun u32(x: Int) {
      out.write(x and 0xff)
      out.write((x ushr 8) and 0xff)
      out.write((x ushr 16) and 0xff)
      out.write((x ushr 24) and 0xff)
    }

    fun u64(x: Long) {
      for (i in 0 until 8) out.write(((x ushr (8 * i)) and 0xff).toInt())
    }

    fun str(s: String) {
      val b = s.toByteArray(StandardCharsets.UTF_8)
      if (b.size > MAX_STR) {
        ok = false
        return
      }
      u32(b.size)
      out.write(b, 0, b.size)
    }
  }

  private fun frame(type: Int, payload: Writer): ByteArray {
    if (!payload.ok) return EMPTY
    val p = payload.out.toByteArray()
    if (p.size > MAX_MSG - HEADER_SIZE) return EMPTY
    val w = Writer()
    w.u32(MAGIC)
    w.u32(type)
    w.u32(p.size)
    w.out.write(p, 0, p.size)
    return w.out.toByteArray()
  }

  fun encodeRequest(r: Request): ByteArray {
    val w = Writer()
    w.u32(r.uid)
    w.str(r.packageName)
    w.str(r.process)
    return frame(TYPE_REQUEST, w)
  }

  fun encodeReply(mods: List<ModuleEntry>): ByteArray {
    if (mods.size > MAX_MODULES) return EMPTY
    val w = Writer()
    w.u32(mods.size)
    for (m in mods) {
      w.str(m.id)
      w.str(m.libName)
      w.str(m.config)
      if (m.libOffset < 0 || m.libSize < 0 || (m.libOffset == 0L) != (m.libSize == 0L)) return EMPTY
      w.u64(m.libOffset)
      w.u64(m.libSize)
    }
    return frame(TYPE_REPLY, w)
  }

  fun encodeDone(moduleId: String): ByteArray {
    if (moduleId.isEmpty()) return EMPTY
    val w = Writer()
    w.str(moduleId)
    return frame(TYPE_DONE, w)
  }

  // ---- decoding ----

  /** Bounds-checked little-endian reader over `data[pos, end)`. */
  private class Cursor(val data: ByteArray, var pos: Int, val end: Int) {
    val remaining: Int
      get() = end - pos

    /** Raw u32 as a Long in 0..0xffffffff, or null when fewer than 4 bytes remain. */
    fun u32(): Long? {
      if (remaining < 4) return null
      var x = 0L
      for (i in 0 until 4) x = x or ((data[pos + i].toLong() and 0xff) shl (8 * i))
      pos += 4
      return x
    }

    /** A u64 that must fit a non-negative Long, or null. */
    fun u64(): Long? {
      if (remaining < 8) return null
      var x = 0L
      for (i in 0 until 8) x = x or ((data[pos + i].toLong() and 0xff) shl (8 * i))
      pos += 8
      return if (x < 0) null else x
    }

    fun str(): String? {
      val len = u32() ?: return null
      if (len > MAX_STR || len > remaining) return null
      val n = len.toInt()
      val s = strictUtf8(data, pos, n) ?: return null
      pos += n
      return s
    }
  }

  private fun strictUtf8(b: ByteArray, off: Int, len: Int): String? =
      try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b, off, len))
            .toString()
      } catch (e: CharacterCodingException) {
        null
      }

  /**
   * Validates a 12-byte header of type [expectedType] and returns its payload length, or null. Used
   * by a stream reader to know how many payload bytes to read before calling a decoder.
   */
  fun payloadLength(header: ByteArray, expectedType: Int): Int? {
    if (header.size < HEADER_SIZE) return null
    val c = Cursor(header, 0, HEADER_SIZE)
    val magic = c.u32() ?: return null
    val type = c.u32() ?: return null
    val plen = c.u32() ?: return null
    if (magic != (MAGIC.toLong() and 0xffffffffL) || type != expectedType.toLong()) return null
    if (plen > (MAX_MSG - HEADER_SIZE).toLong()) return null
    return plen.toInt()
  }

  /** On success the cursor spans exactly the payload. */
  private fun open(data: ByteArray, type: Int): Cursor? {
    if (data.size > MAX_MSG || data.size < HEADER_SIZE) return null
    val plen = payloadLength(data, type) ?: return null
    if (plen != data.size - HEADER_SIZE) return null
    return Cursor(data, HEADER_SIZE, data.size)
  }

  fun decodeRequest(data: ByteArray): Request? {
    val c = open(data, TYPE_REQUEST) ?: return null
    val uid = c.u32() ?: return null
    val pkg = c.str() ?: return null
    val proc = c.str() ?: return null
    if (c.remaining != 0) return null
    return Request(uid.toInt(), pkg, proc)
  }

  fun decodeReply(data: ByteArray): List<ModuleEntry>? {
    val c = open(data, TYPE_REPLY) ?: return null
    val count = c.u32() ?: return null
    if (count > MAX_MODULES) return null
    val out = ArrayList<ModuleEntry>(count.toInt())
    repeat(count.toInt()) {
      val id = c.str() ?: return null
      val lib = c.str() ?: return null
      val cfg = c.str() ?: return null
      val off = c.u64() ?: return null
      val size = c.u64() ?: return null
      if ((off == 0L) != (size == 0L)) return null
      out += ModuleEntry(id, lib, cfg, off, size)
    }
    if (c.remaining != 0) return null
    return out
  }

  fun decodeDone(data: ByteArray): String? {
    val c = open(data, TYPE_DONE) ?: return null
    val id = c.str() ?: return null
    if (id.isEmpty() || c.remaining != 0) return null
    return id
  }
}
