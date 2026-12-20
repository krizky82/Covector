package org.matrix.vector.daemon.env

import android.content.pm.PackageManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.util.Log
import java.io.DataInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.matrix.vector.daemon.data.FileSystem
import org.matrix.vector.daemon.data.HyosIdentity
import org.matrix.vector.daemon.data.HyosModule
import org.matrix.vector.daemon.data.HyosModules
import org.matrix.vector.daemon.data.HyosSelection
import org.matrix.vector.daemon.system.getPackageInfoCompat
import org.matrix.vector.daemon.system.packageManager

private const val TAG = "Server"

/**
 * The whole exchange (read request, look up, extract, reply) finishes or is cut off in this.
 *
 * Timeout budget (see zygisk/src/main/cpp/hyos/companion.h): daemon 1000 ms < companion 1200 ms
 * (one shared deadline for connect + exchange) < app loader 2000 ms. Giving up here first is not
 * required for correctness (whichever side gives up closes, and the app starts without modules),
 * but it means the companion sees an EOF and answers the app promptly.
 */
private const val EXCHANGE_TIMEOUT_MS = 1000

/** More concurrent clients than this are turned away; each is a short exchange. */
private const val MAX_CLIENTS = 8

/**
 * The HyperOS module service: answers one Request (see [HyosProtocol]) per connection with a Reply
 * plus one library fd per entry (SCM_RIGHTS), then closes.
 *
 * The only client is the root companion in libzygisk.so, which forwards an app's identity. The
 * socket sits in a root-only directory with mode 0600, and the peer's own uid is checked to be 0
 * before Request.uid is believed at all; Request.package must then belong to that uid
 * ([HyosIdentity.verdict]). Every failure answers an empty reply if nothing was sent yet, and every
 * connection is closed within [EXCHANGE_TIMEOUT_MS], so an app start is never held up by us.
 *
 * Clients are handled on threads spawned by the listener thread rather than on the coroutine pool:
 * those inherit the listener's credentials, which were taken while the daemon was still root.
 */
object HyosSocketServer {

  @Volatile private var isRunning = false

  // Exposed to CovectorService for the HyperOS status API. Written from the listener thread or the
  // config writer, read from a binder thread.
  @Volatile var startAttempted: Boolean = false
    private set
  @Volatile var listening: Boolean = false
    private set
  @Volatile var failed: Boolean = false
    private set
  @Volatile var snapshotValid: Boolean = false
    private set

  fun markSnapshot(valid: Boolean) {
    snapshotValid = valid
  }

  private val activeClients = AtomicInteger(0)

  private val watchdog: ScheduledExecutorService by lazy {
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "watchdog").apply { isDaemon = true }
    }
  }

  fun start() {
    if (isRunning) return
    isRunning = true
    startAttempted = true
    failed = false

    val serverThread = Thread {
      // Held outside the loop so GC cannot close them under us.
      var rootSocket: LocalSocket? = null
      var server: LocalServerSocket? = null
      var socketFile: File? = null

      try {
        val path = FileSystem.setupHyos()
        socketFile = File(path)

        // Publish a first scope snapshot before any app connects, so the manager does not report
        // DEGRADED merely because no HyperOS app has been launched yet this boot.
        runCatching { HyosModules.ensureScopeSnapshot() }
            .onFailure { Log.w(TAG, "Initial HyperOS scope snapshot failed", it) }

        rootSocket = LocalSocket()
        rootSocket.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
        // Root only. The directory is 0700 already, which covers the moment before this chmod.
        Os.chmod(path, "600".toInt(8))
        Os.listen(rootSocket.fileDescriptor, 16)
        server = LocalServerSocket(rootSocket.fileDescriptor)
        watchdog // created here, from a thread holding the daemon's startup credentials

        Log.i(TAG, "HyperOS module server started at $path")
        listening = true

        while (!Thread.currentThread().isInterrupted) {
          val client =
              try {
                server.accept()
              } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted) break
                Log.w(TAG, "Error accepting client", e)
                continue
              }
          dispatch(client)
        }
      } catch (e: Throwable) {
        failed = true
        Log.e(TAG, "HyperOS module server failed; HyperOS modules will not load", e)
      } finally {
        listening = false
        runCatching { server?.close() }
        runCatching { rootSocket?.close() }
        if (socketFile?.exists() == true) socketFile.delete()
        isRunning = false
        Log.i(TAG, "HyperOS module server stopped")
      }
    }

    serverThread.name = "listener"
    serverThread.priority = Thread.NORM_PRIORITY
    serverThread.start()
  }

  private fun dispatch(client: LocalSocket) {
    if (activeClients.incrementAndGet() > MAX_CLIENTS) {
      activeClients.decrementAndGet()
      Log.w(TAG, "Too many HyperOS clients; refusing one")
      runCatching { client.close() }
      return
    }
    try {
      Thread(
              {
                // The daemon's default uncaught handler exits the process; nothing may escape.
                try {
                  handleClient(client)
                } catch (t: Throwable) {
                  Log.e(TAG, "HyperOS client thread failed", t)
                  runCatching { client.close() }
                } finally {
                  activeClients.decrementAndGet()
                }
              },
              "client")
          .start()
    } catch (t: Throwable) {
      activeClients.decrementAndGet()
      Log.e(TAG, "Cannot start a HyperOS client thread", t)
      runCatching { client.close() }
    }
  }

  private fun handleClient(socket: LocalSocket) {
    // Hard deadline: closing the socket unblocks any read or write still in progress.
    val deadline =
        watchdog.schedule(
            {
              Log.w(TAG, "HyperOS exchange exceeded ${EXCHANGE_TIMEOUT_MS}ms; closing")
              runCatching { socket.shutdownInput() }
              runCatching { socket.shutdownOutput() }
              runCatching { socket.close() }
            },
            EXCHANGE_TIMEOUT_MS.toLong(),
            TimeUnit.MILLISECONDS)
    val fds = mutableListOf<FileDescriptor>()
    var replied = false
    try {
      socket.soTimeout = EXCHANGE_TIMEOUT_MS
      val out = socket.outputStream

      val peerUid = runCatching { socket.peerCredentials.uid }.getOrDefault(-1)
      if (peerUid != 0) {
        Log.w(TAG, "Refusing HyperOS client with uid $peerUid")
        replied = true
        sendEmpty(out)
        return
      }

      val request = readRequest(DataInputStream(socket.inputStream))
      if (request == null) {
        Log.w(TAG, "Malformed HyperOS request")
        replied = true
        sendEmpty(out)
        return
      }

      when (val verdict = HyosIdentity.verdict(peerUid, request, ::ownerUidOf)) {
        HyosIdentity.Verdict.RejectPeer,
        HyosIdentity.Verdict.Empty -> {
          replied = true
          sendEmpty(out)
        }
        is HyosIdentity.Verdict.Serve -> {
          HyosModules.ensureScopeSnapshot()
          val served = mutableListOf<HyosModule>()
          val modules =
              runCatching { HyosModules.scopedFor(verdict.packageName, verdict.userId) }
                  .onFailure { Log.e(TAG, "Module lookup for ${verdict.packageName} failed", it) }
                  .getOrDefault(emptyList())
          for (module in modules) {
            val lib = HyosModules.openLibrary(module) ?: continue
            fds += lib.fd
            // Report what was actually sent: the memfd fallback has no offset.
            served += module.copy(libOffset = lib.offset, libSize = lib.size)
          }
          val reply = HyosProtocol.encodeReply(HyosSelection.toEntries(served))
          replied = true
          if (reply.isEmpty()) {
            sendEmpty(out)
          } else {
            // Ancillary fds ride on the first write, in entry order.
            if (fds.isNotEmpty()) socket.setFileDescriptorsForSend(fds.toTypedArray())
            out.write(reply)
            out.flush()
            if (served.isNotEmpty()) {
              Log.i(
                  TAG,
                  "Served ${served.map { it.id }} to ${verdict.packageName} (user ${verdict.userId})")
            }
          }
        }
      }
    } catch (e: Throwable) {
      Log.w(TAG, "HyperOS exchange failed", e)
      // Only if the stream is still clean: a partial reply followed by another frame is garbage.
      if (!replied) runCatching { sendEmpty(socket.outputStream) }
    } finally {
      deadline.cancel(false)
      runCatching { socket.setFileDescriptorsForSend(null) }
      // The message in flight holds its own references; ours can go now.
      fds.forEach { runCatching { Os.close(it) } }
      runCatching { socket.close() }
    }
  }

  private fun readRequest(input: DataInputStream): HyosProtocol.Request? {
    val header = ByteArray(HyosProtocol.HEADER_SIZE)
    input.readFully(header)
    val payloadLength =
        HyosProtocol.payloadLength(header, HyosProtocol.TYPE_REQUEST) ?: return null
    val frame = header.copyOf(HyosProtocol.HEADER_SIZE + payloadLength)
    input.readFully(frame, HyosProtocol.HEADER_SIZE, payloadLength)
    return HyosProtocol.decodeRequest(frame)
  }

  private fun sendEmpty(out: OutputStream) {
    out.write(HyosProtocol.encodeReply(emptyList()))
    out.flush()
  }

  /**
   * The uid owning [pkg] in [userId], or null when that user does not have it installed. No
   * MATCH_ANY_USER / MATCH_UNINSTALLED_PACKAGES: with those the package manager answers for users
   * that do not hold the package, with a uid synthesized for the user asked about.
   */
  private fun ownerUidOf(pkg: String, userId: Int): Int? {
    val flags = PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
    return packageManager?.getPackageInfoCompat(pkg, flags, userId)?.applicationInfo?.uid
  }
}
