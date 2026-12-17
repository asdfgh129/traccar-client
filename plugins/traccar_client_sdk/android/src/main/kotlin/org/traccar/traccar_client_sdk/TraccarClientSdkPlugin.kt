package org.traccar.traccar_client_sdk

import android.content.Context
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.traccar.client.Accuracy
import org.traccar.client.Config
import org.traccar.client.LocationConfig
import org.traccar.client.NotificationConfig
import org.traccar.client.requestPosition
import org.traccar.client.sharedTracker
import org.traccar.client.startTracking
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private class UdpBridge(
    private val host: String,
    private val port: Int,
    private val keyId: Int,
    private val key: ByteArray,
) {
    val localPort: Int
    private val serverSocket: ServerSocket
    private val udpSocket = DatagramSocket()
    private val secureRandom = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        localPort = serverSocket.localPort
        scope.launch { acceptLoop() }
    }

    private suspend fun acceptLoop() = withContext(Dispatchers.IO) {
        while (!serverSocket.isClosed) {
            try {
                val client = serverSocket.accept()
                scope.launch { handleClient(client) }
            } catch (e: Exception) {
                break
            }
        }
    }

    private fun seal(query: String): ByteArray {
        val timestamp = System.currentTimeMillis()
        val nonce = ByteArray(NONCE_LENGTH)
        secureRandom.nextBytes(nonce)
        val header = ByteBuffer.allocate(HEADER_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC)
            .put(VERSION)
            .put(keyId.toByte())
            .putLong(timestamp)
            .put(nonce)
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(header)
        val encrypted = cipher.doFinal(query.toByteArray(Charsets.UTF_8))
        return header + encrypted
    }

    private suspend fun sendCopies(packet: ByteArray) {
        for (delayMillis in COPY_DELAYS) {
            if (delayMillis > 0) delay(delayMillis)
            val datagram = DatagramPacket(packet, packet.size, InetAddress.getByName(host), port)
            udpSocket.send(datagram)
        }
    }

    private suspend fun handleClient(client: Socket) = withContext(Dispatchers.IO) {
        client.use { socket ->
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = PrintWriter(socket.getOutputStream(), true)
            while (true) {
                val requestLine = reader.readLine() ?: break
                if (requestLine.isBlank()) continue
                var contentLength = 0
                while (true) {
                    val headerLine = reader.readLine() ?: break
                    if (headerLine.isEmpty()) break
                    if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = headerLine.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                var body = ""
                if (contentLength > 0) {
                    val bodyChars = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val count = reader.read(bodyChars, read, contentLength - read)
                        if (count < 0) break
                        read += count
                    }
                    body = String(bodyChars, 0, read)
                }
                val queryFromUrl = requestLine.substringAfter('?', "").substringBefore(' ')
                val query = queryFromUrl.ifEmpty { body }
                try {
                    sendCopies(seal(query))
                    writer.print("HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")
                    writer.flush()
                } catch (e: Exception) {
                    writer.print("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n")
                    writer.flush()
                }
            }
        }
    }

    fun close() {
        serverSocket.close()
        udpSocket.close()
        scope.cancel()
    }

    companion object {
        private val MAGIC = byteArrayOf('U'.code.toByte(), 'I'.code.toByte())
        private const val VERSION: Byte = 1
        private const val NONCE_LENGTH = 12
        private const val TAG_BITS = 128
        private const val HEADER_LENGTH = 2 + 1 + 1 + 8 + NONCE_LENGTH
        private val COPY_DELAYS = listOf(0L, 1000L, 3000L)
    }
}

class TraccarClientSdkPlugin :
    FlutterPlugin,
    MethodCallHandler {

    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var udpBridge: UdpBridge? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "traccar_client_sdk")
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        when (call.method) {
            "init" -> scope.launchHandler(result) {
                sharedTracker(parseConfig(call.arguments as Map<*, *>))
                null
            }
            "setConfig" -> scope.launchHandler(result) {
                sharedTracker()!!.updateConfig(parseConfig(call.arguments as Map<*, *>))
                null
            }
            "start" -> scope.launchHandler(result) {
                sharedTracker()!!.startTracking(context)
                null
            }
            "stop" -> scope.launchHandler(result) {
                sharedTracker()?.stop()
                null
            }
            "requestPosition" -> scope.launchHandler(result) {
                val alarm = (call.arguments as? Map<*, *>)?.get("alarm") as? String
                sharedTracker()?.requestPosition(context, alarm) ?: false
            }
            "isTracking" -> scope.launchHandler(result) {
                sharedTracker()?.state?.value?.enabled ?: false
            }
            "getLogs" -> scope.launchHandler(result) {
                sharedTracker()?.getLogs()?.map {
                    mapOf("time" to it.time, "message" to it.message)
                } ?: emptyList<Map<String, Any>>()
            }
            "clearLogs" -> scope.launchHandler(result) {
                sharedTracker()?.clearLogs()
                null
            }
            else -> result.notImplemented()
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        udpBridge?.close()
        udpBridge = null
        scope.cancel()
    }

    private fun CoroutineScope.launchHandler(result: Result, block: suspend () -> Any?) {
        launch {
            try {
                result.success(block())
            } catch (e: Throwable) {
                result.error(e::class.simpleName ?: "error", e.message, null)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseConfig(args: Map<*, *>): Config {
        val location = args["location"] as Map<*, *>
        val notification = args["notification"] as Map<*, *>
        val config = Config(
            serverUrl = args["serverUrl"] as String,
            headers = args["headers"] as? Map<String, String> ?: emptyMap(),
            deviceId = args["deviceId"] as String,
            location = LocationConfig(
                accuracy = Accuracy.valueOf(location["accuracy"] as String),
                distanceMeters = (location["distanceMeters"] as Number).toInt(),
                intervalSeconds = (location["intervalSeconds"] as Number).toInt(),
                angleDegrees = (location["angleDegrees"] as Number).toInt(),
                stopDetection = location["stopDetection"] as Boolean,
                stopTimeoutSeconds = (location["stopTimeoutSeconds"] as Number).toInt(),
                stationaryRadiusMeters = (location["stationaryRadiusMeters"] as Number).toInt(),
                heartbeatIntervalSeconds = (location["heartbeatIntervalSeconds"] as Number).toInt(),
            ),
            wakeLock = args["wakeLock"] as Boolean,
            buffer = args["buffer"] as Boolean,
            preferPlatformProviders = args["preferPlatformProviders"] as Boolean,
            notification = NotificationConfig(text = notification["text"] as String),
        )
        val udpHost = args["udpHost"] as? String
        val udpPort = (args["udpPort"] as? Number)?.toInt() ?: 0
        val udpKeyId = (args["udpKeyId"] as? Number)?.toInt() ?: 0
        val udpKeyEncoded = args["udpKey"] as? String
        if (!udpHost.isNullOrBlank() && udpPort in 1..65535) {
            if (udpKeyId !in 1..255) throw IllegalArgumentException("UDP key id must be 1..255")
            val key = try {
                Base64.getDecoder().decode(udpKeyEncoded)
            } catch (e: Exception) {
                throw IllegalArgumentException("UDP key must be base64", e)
            }
            if (key.size != 32) throw IllegalArgumentException("UDP key must be 32 bytes")
            udpBridge?.close()
            val bridge = UdpBridge(udpHost, udpPort, udpKeyId, key)
            udpBridge = bridge
            return config.copy(serverUrl = "http://127.0.0.1:${bridge.localPort}/")
        }
        udpBridge?.close()
        udpBridge = null
        return config
    }
}
