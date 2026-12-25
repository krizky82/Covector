package org.matrix.vector.daemon.env

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.launch
import org.matrix.vector.daemon.*
import org.matrix.vector.daemon.data.FileSystem
import org.matrix.vector.daemon.ipc.CliHandler

private const val TAG = "CovectorCliSever"

object CliSocketServer {

  @Volatile private var isRunning = false

  fun start() {
    if (isRunning) return
    isRunning = true

    val serverThread = Thread {
      // Keep these references outside the loop to prevent GC from closing them
      var rootSocket: LocalSocket? = null
      var server: LocalServerSocket? = null
      var socketFile: File? = null

      try {
        val cliSocketPath: String = FileSystem.setupCli()
        socketFile = File(cliSocketPath)

        // Create a standard LocalSocket
        rootSocket = LocalSocket()
        // Bind it to the filesystem path
        val address = LocalSocketAddress(cliSocketPath, LocalSocketAddress.Namespace.FILESYSTEM)
        rootSocket.bind(address)

        // LocalServerSocket(FileDescriptor) requires the FD to already be listening.
        Os.listen(rootSocket.fileDescriptor, 50)
        // Wrap the underlying FileDescriptor into a ServerSocket
        server = LocalServerSocket(rootSocket.fileDescriptor)

        Log.d(TAG, "CLI server started at $cliSocketPath")

        while (!Thread.currentThread().isInterrupted) {
          try {
            val clientSocket = server.accept()
            CovectorDaemon.scope.launch { handleClient(clientSocket) }
          } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted) break
            Log.w(TAG, "Error accepting client", e)
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "Fatal CLI Server error", e)
      } finally {
        try {
          server?.close()
          rootSocket?.close()
        } catch (ignored: Exception) {}

        if (socketFile?.exists() == true) {
          socketFile.delete()
        }
        isRunning = false
        Log.d(TAG, "CLI server stopped")
      }
    }

    serverThread.name = "CovectorCliListener"
    serverThread.priority = Thread.MIN_PRIORITY
    serverThread.start()
  }

  private fun tokenEquals(msb: Long, lsb: Long): Boolean {
    val provided = ByteBuffer.allocate(16).putLong(msb).putLong(lsb).array()
    val expected =
        ByteBuffer.allocate(16)
            .putLong(BuildConfig.CLI_TOKEN_MSB)
            .putLong(BuildConfig.CLI_TOKEN_LSB)
            .array()
    return MessageDigest.isEqual(provided, expected)
  }

  private fun handleClient(socket: LocalSocket) {
    try {
      val peerUid = runCatching { socket.peerCredentials.uid }.getOrDefault(-1)
      if (peerUid != 0) {
        Log.w(TAG, "Refusing CLI client with uid $peerUid")
        return
      }

      val input = DataInputStream(socket.inputStream)
      val output = DataOutputStream(socket.outputStream)

      // Read & Verify Security Token (UUID MSB/LSB) in constant time
      val msb = input.readLong()
      val lsb = input.readLong()
      if (!tokenEquals(msb, lsb)) {
        return
      }

      val requestJson = input.readUTF()
      val request = CovectorIPC.gson.fromJson(requestJson, CliRequest::class.java)

      // Intercept Log Streaming specifically before CliHandler
      if (request.command == "log" && request.action == "stream") {
        val verbose = request.options["verbose"] as? Boolean ?: false
        val logFile = if (verbose) LogcatMonitor.getVerboseLog() else LogcatMonitor.getModulesLog()

        if (logFile != null && logFile.exists()) {
          val response = CliResponse(success = true, isFdAttached = true)
          output.writeUTF(CovectorIPC.gson.toJson(response))

          // Open file and get raw FileDescriptor; close our copy once the trigger byte is sent.
          FileInputStream(logFile).use { fis ->
            socket.setFileDescriptorsForSend(arrayOf(fis.fd))
            output.write(1) // Trigger byte to "carry" the ancillary FD data
            output.flush()
          }
          socket.setFileDescriptorsForSend(null)
          return
        } else {
          output.writeUTF(
              CovectorIPC.gson.toJson(CliResponse(success = false, error = "Log file not found.")))
          return
        }
      }

      // Standard commands go to CliHandler as usual
      val response = CliHandler.execute(request)
      output.writeUTF(CovectorIPC.gson.toJson(response))
    } finally {
      socket.close()
    }
  }
}
