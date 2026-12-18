package com.example.network

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class LocalProxyServer(
    private val getHostIp: (String) -> String?,
    private val onLog: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    var port: Int = 0
        private set
    @Volatile
    private var isRunning = false

    fun start() {
        if (isRunning) return
        isRunning = true
        executor = Executors.newCachedThreadPool()
        thread(name = "ProxyServer-Listen") {
            try {
                // Bind to localhost securely
                val s = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
                serverSocket = s
                port = s.localPort
                Log.d("LocalProxyServer", "Started on 127.0.0.1:$port")
                onLog("Proxy server started on port $port")

                while (isRunning) {
                    val clientSocket = s.accept()
                    val pool = executor
                    if (pool != null && !pool.isShutdown) {
                        pool.execute { handleClient(clientSocket) }
                    } else {
                        try { clientSocket.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Log.e("LocalProxyServer", "Server exception", e)
                    onLog("Proxy server error: ${e.localizedMessage}")
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        try {
            executor?.shutdownNow()
        } catch (_: Exception) {}
        executor = null
        onLog("Proxy server stopped")
    }

    private fun parseHostAndPort(authority: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = authority.trim()
        if (trimmed.startsWith("[")) {
            val closeBracket = trimmed.indexOf(']')
            if (closeBracket != -1) {
                val host = trimmed.substring(1, closeBracket)
                val portPart = if (closeBracket + 1 < trimmed.length && trimmed[closeBracket + 1] == ':') {
                    trimmed.substring(closeBracket + 2).toIntOrNull() ?: defaultPort
                } else {
                    defaultPort
                }
                return host to portPart
            }
        }
        val colonIdx = trimmed.lastIndexOf(':')
        return if (colonIdx > 0) {
            val host = trimmed.substring(0, colonIdx)
            val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
            host to port
        } else {
            trimmed to defaultPort
        }
    }

    private fun handleClient(clientSocket: Socket) {
        var targetSocket: Socket? = null
        try {
            clientSocket.soTimeout = 30000
            clientSocket.tcpNoDelay = true
            val input = clientSocket.getInputStream()
            val output = clientSocket.getOutputStream()

            // Read the HTTP request line
            val firstLine = readLine(input) ?: return
            if (firstLine.isEmpty()) return

            val parts = firstLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val requestUrl = parts[1]

            if (method.equals("CONNECT", ignoreCase = true)) {
                // HTTPS CONNECT Tunneling
                val (host, targetPort) = parseHostAndPort(requestUrl, 443)

                // Consume remaining headers of CONNECT request from client first
                while (true) {
                    val line = readLine(input)
                    if (line.isNullOrEmpty()) break
                }

                // Resolve hostname with our custom DNS map
                val mappedIp = getHostIp(host)
                val targetAddress = if (!mappedIp.isNullOrEmpty()) {
                    onLog("⚡ [Proxy CONNECT] $host:$targetPort ➔ Mapped to $mappedIp")
                    InetAddress.getByName(mappedIp)
                } else {
                    onLog("🌐 [Proxy CONNECT] $host:$targetPort ➔ System Default DNS")
                    InetAddress.getByName(host)
                }

                // Connect to target server with bounded connect timeout
                val target = Socket()
                target.connect(InetSocketAddress(targetAddress, targetPort), 15000)
                target.tcpNoDelay = true
                // Allow long-lived HTTP/2, SSE, and WebSocket streams over CONNECT without premature 30s drops
                target.soTimeout = 0
                clientSocket.soTimeout = 0
                targetSocket = target

                // Send success response to client (WebView)
                val response = "HTTP/1.1 200 Connection Established\r\n\r\n"
                output.write(response.toByteArray(Charsets.UTF_8))
                output.flush()

                // Tunnel bytes asynchronously in both directions with proper half-close
                val pool = executor
                val t1 = pool?.submit {
                    bridgeStream(input, target.getOutputStream()) {
                        try { target.shutdownOutput() } catch (_: Exception) {}
                    }
                }
                val t2 = pool?.submit {
                    bridgeStream(target.getInputStream(), output) {
                        try { clientSocket.shutdownOutput() } catch (_: Exception) {}
                    }
                }
                t1?.get()
                t2?.get()
            } else {
                // Plaintext HTTP Proxying
                var host = ""
                var targetPort = 80
                var pathAndQuery = requestUrl

                if (requestUrl.startsWith("http://", ignoreCase = true)) {
                    val uriStr = requestUrl.substring(7)
                    val slashIdx = uriStr.indexOf('/')
                    val hostPortStr = if (slashIdx != -1) uriStr.substring(0, slashIdx) else uriStr
                    pathAndQuery = if (slashIdx != -1) uriStr.substring(slashIdx) else "/"

                    val parsed = parseHostAndPort(hostPortStr, 80)
                    host = parsed.first
                    targetPort = parsed.second
                }

                // Read remaining headers, extracting Host and Content-Length
                val headers = mutableListOf<String>()
                var contentLength = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    headers.add(line)
                    if (line.startsWith("Host:", ignoreCase = true)) {
                        val hostVal = line.substring(5).trim()
                        if (host.isEmpty()) {
                            val parsed = parseHostAndPort(hostVal, 80)
                            host = parsed.first
                            targetPort = parsed.second
                        }
                    }
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substring(15).trim().toIntOrNull() ?: 0
                    }
                }

                if (host.isEmpty()) return

                // Resolve hostname with our custom DNS map
                val mappedIp = getHostIp(host)
                val targetAddress = if (!mappedIp.isNullOrEmpty()) {
                    onLog("⚡ [Proxy HTTP] $method $host:$targetPort$pathAndQuery ➔ Mapped to $mappedIp")
                    InetAddress.getByName(mappedIp)
                } else {
                    onLog("🌐 [Proxy HTTP] $method $host:$targetPort$pathAndQuery ➔ System Default DNS")
                    InetAddress.getByName(host)
                }

                val target = Socket()
                target.connect(InetSocketAddress(targetAddress, targetPort), 15000)
                target.tcpNoDelay = true
                target.soTimeout = 60000
                clientSocket.soTimeout = 60000
                targetSocket = target

                val targetOutput = target.getOutputStream()
                val targetInput = target.getInputStream()

                // Forward request headers & any body
                val newFirstLine = "$method $pathAndQuery HTTP/1.1\r\n"
                targetOutput.write(newFirstLine.toByteArray(Charsets.UTF_8))
                for (header in headers) {
                    if (!header.startsWith("Proxy-Connection:", ignoreCase = true)) {
                        targetOutput.write("$header\r\n".toByteArray(Charsets.UTF_8))
                    }
                }
                targetOutput.write("\r\n".toByteArray(Charsets.UTF_8))
                targetOutput.flush()

                if (contentLength > 0) {
                    val postBuffer = ByteArray(8192)
                    var remaining = contentLength
                    while (remaining > 0) {
                        val toRead = minOf(postBuffer.size, remaining)
                        val r = input.read(postBuffer, 0, toRead)
                        if (r == -1) break
                        targetOutput.write(postBuffer, 0, r)
                        remaining -= r
                    }
                    targetOutput.flush()
                }

                // Tunnel downstream
                val pool = executor
                val t1 = pool?.submit {
                    bridgeStream(input, targetOutput) {
                        try { target.shutdownOutput() } catch (_: Exception) {}
                    }
                }
                val t2 = pool?.submit {
                    bridgeStream(targetInput, output) {
                        try { clientSocket.shutdownOutput() } catch (_: Exception) {}
                    }
                }
                t1?.get()
                t2?.get()
            }
        } catch (_: Exception) {
            // handle error gracefully
        } finally {
            try { targetSocket?.close() } catch (_: Exception) {}
            try { clientSocket.close() } catch (_: Exception) {}
        }
    }

    private fun readLine(input: InputStream): String? {
        val bos = java.io.ByteArrayOutputStream()
        var lastByte = -1
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) {
                if (lastByte == '\r'.code) {
                    val bytes = bos.toByteArray()
                    return String(bytes, 0, bytes.size - 1, Charsets.UTF_8)
                }
                return String(bos.toByteArray(), Charsets.UTF_8)
            }
            bos.write(b)
            lastByte = b
        }
        return if (bos.size() > 0) String(bos.toByteArray(), Charsets.UTF_8) else null
    }

    private fun bridgeStream(input: InputStream, output: OutputStream, onEof: () -> Unit) {
        val buffer = ByteArray(16384)
        try {
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                output.write(buffer, 0, bytesRead)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            onEof()
        }
    }
}
