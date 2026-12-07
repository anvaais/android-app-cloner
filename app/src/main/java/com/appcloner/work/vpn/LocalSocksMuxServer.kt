package com.appcloner.work.vpn

import android.net.VpnService
import android.util.Log
import com.appcloner.work.data.model.AppIpAssignment
import com.appcloner.work.data.model.ProxyProtocol
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local SOCKS5 multiplexer listening on 127.0.0.1 inside ClonerVpnService.
 * Accepts tunneled TCP CONNECT and UDP ASSOCIATE requests from tun2socks, looks up the
 * originating app UID via [natRouter], and dials out via [VpnService.protect] through
 * that specific cloned app's assigned SOCKS5, HTTP, or Tor Orbot proxy.
 */
class LocalSocksMuxServer(
    private val vpnService: VpnService,
    private val natRouter: TunPacketNatRouter,
    private val assignmentForUid: (Int) -> AppIpAssignment?,
    private val onUpstreamFailure: (packageName: String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers: ExecutorService = Executors.newCachedThreadPool()
    private val consecutiveFailures = ConcurrentHashMap<String, AtomicInteger>()

    val listenPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.getAndSet(true)) return listenPort

        val server = ServerSocket(0, 128, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        serverSocket = server

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = server.accept()
                    workers.execute { handleSocksClient(client) }
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Mux accept loop ended: ${e.message}")
                    }
                    break
                }
            }
        }, "ClonerSocksMuxAccept").apply {
            isDaemon = true
            start()
        }

        return server.localPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        acceptThread?.interrupt()
        workers.shutdownNow()
        serverSocket = null
        consecutiveFailures.clear()
    }

    private fun handleSocksClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 15_000
            val input = DataInputStream(BufferedInputStream(client.getInputStream()))
            val out = client.getOutputStream()

            // 1. SOCKS5 client greeting
            val ver = input.readUnsignedByte()
            if (ver != 0x05) {
                client.close()
                return
            }
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)
            // Reply NO AUTH (0x00) locally
            out.write(byteArrayOf(0x05, 0x00))
            out.flush()

            // 2. SOCKS5 request
            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()

            val targetHost = readSocksAddress(input, atyp)
            val targetPort = input.readUnsignedShort()
            if (reqVer != 0x05) {
                sendSocksReply(out, 0x01, 0)
                client.close()
                return
            }

            when (cmd) {
                0x01 -> {
                    // TCP CONNECT
                    val nat = natRouter.resolveByVirtual(targetHost, targetPort)
                    val realHost = nat?.let { InetAddress.getByAddress(it.realDstIp).hostAddress }
                        ?: targetHost
                    val realPort = nat?.realDstPort ?: targetPort
                    val uid = nat?.uid ?: -1

                    val assignment = assignmentForUid(uid)
                    if (assignment == null || !assignment.enabled) {
                        upstream = Socket()
                        vpnService.protect(upstream)
                        upstream.connect(InetSocketAddress(realHost, realPort), 8000)
                    } else {
                        upstream = dialThroughAssignedProxy(assignment, realHost, realPort)
                    }

                    sendSocksReply(out, 0x00, 0)
                    client.soTimeout = 0
                    upstream.soTimeout = 0

                    val t1 = workers.submit { relayStream(input, upstream.getOutputStream()) }
                    relayStream(upstream.getInputStream(), out)
                    t1.get()
                }

                0x03 -> {
                    // UDP ASSOCIATE (used by tun2socks for DNS port 53 and UDP packets)
                    handleUdpAssociate(client, input, out)
                }

                else -> {
                    sendSocksReply(out, 0x07, 0)
                }
            }
        } catch (_: Exception) {
            runCatching { client.close() }
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun handleUdpAssociate(
        controlSocket: Socket,
        controlIn: InputStream,
        controlOut: OutputStream,
    ) {
        val udpRelay = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        try {
            sendSocksReply(controlOut, 0x00, udpRelay.localPort)
            controlSocket.soTimeout = 0

            val relayRunning = AtomicBoolean(true)
            val udpWorker = workers.submit {
                val buf = ByteArray(16384)
                val packet = DatagramPacket(buf, buf.size)
                while (relayRunning.get() && !controlSocket.isClosed) {
                    try {
                        udpRelay.receive(packet)
                        val clientAddr = packet.socketAddress
                        val data = packet.data.copyOfRange(0, packet.length)
                        workers.execute {
                            processSocksUdpDatagram(udpRelay, clientAddr, data)
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }

            // Keep UDP association alive until tun2socks closes the TCP control socket.
            val scratch = ByteArray(64)
            while (controlIn.read(scratch) != -1) {
                // Ignore any keepalive bytes
            }
            relayRunning.set(false)
            udpRelay.close()
            udpWorker.cancel(true)
        } finally {
            runCatching { udpRelay.close() }
        }
    }

    private fun processSocksUdpDatagram(
        udpRelay: DatagramSocket,
        clientAddr: java.net.SocketAddress,
        data: ByteArray,
    ) {
        if (data.size < 10) return
        // SOCKS5 UDP header: RSV(2), FRAG(1), ATYP(1)
        val frag = data[2].toInt() and 0xFF
        if (frag != 0) return

        val atyp = data[3].toInt() and 0xFF
        var offset = 4
        val dstHost: String = when (atyp) {
            0x01 -> {
                if (data.size < offset + 4 + 2) return
                val addr = InetAddress.getByAddress(data.copyOfRange(offset, offset + 4)).hostAddress ?: return
                offset += 4
                addr
            }
            0x03 -> {
                val len = data[offset].toInt() and 0xFF
                offset += 1
                if (data.size < offset + len + 2) return
                val host = String(data, offset, len, Charsets.UTF_8)
                offset += len
                host
            }
            0x04 -> {
                if (data.size < offset + 16 + 2) return
                val addr = InetAddress.getByAddress(data.copyOfRange(offset, offset + 16)).hostAddress ?: return
                offset += 16
                addr
            }
            else -> return
        }

        val dstPort = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        offset += 2
        val payload = data.copyOfRange(offset, data.size)

        val nat = natRouter.resolveByVirtual(dstHost, dstPort)
        val realHost = nat?.let { InetAddress.getByAddress(it.realDstIp).hostAddress } ?: dstHost
        val realPort = nat?.realDstPort ?: dstPort
        val uid = nat?.uid ?: -1
        val assignment = assignmentForUid(uid)

        // Route DNS (port 53) over TCP through the assigned proxy so DNS never leaks and
        // works reliably even on HTTP CONNECT and TCP-only free SOCKS5 proxies.
        val responsePayload: ByteArray? = if (realPort == 53) {
            forwardDnsOverTcp(assignment, realHost, realPort, payload)
        } else {
            forwardDirectProtectedUdp(realHost, realPort, payload)
        }

        if (responsePayload != null) {
            val wrapped = wrapSocksUdpResponse(dstHost, dstPort, responsePayload)
            runCatching {
                udpRelay.send(DatagramPacket(wrapped, wrapped.size, clientAddr))
            }
        }
    }

    private fun forwardDnsOverTcp(
        assignment: AppIpAssignment?,
        dnsHost: String,
        dnsPort: Int,
        queryPayload: ByteArray,
    ): ByteArray? {
        val targetDns = if (dnsHost.startsWith("10.")) "1.1.1.1" else dnsHost
        var socket: Socket? = null
        return try {
            socket = if (assignment != null && assignment.enabled) {
                dialThroughAssignedProxy(assignment, targetDns, dnsPort)
            } else {
                Socket().also {
                    vpnService.protect(it)
                    it.connect(InetSocketAddress(targetDns, dnsPort), 5000)
                }
            }
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val tcpMsg = ByteArray(2 + queryPayload.size)
            tcpMsg[0] = ((queryPayload.size ushr 8) and 0xFF).toByte()
            tcpMsg[1] = (queryPayload.size and 0xFF).toByte()
            System.arraycopy(queryPayload, 0, tcpMsg, 2, queryPayload.size)
            out.write(tcpMsg)
            out.flush()

            val inp = DataInputStream(socket.getInputStream())
            val respLen = inp.readUnsignedShort()
            if (respLen <= 0 || respLen > 8192) return null
            val resp = ByteArray(respLen)
            inp.readFully(resp)
            resp
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun forwardDirectProtectedUdp(
        host: String,
        port: Int,
        payload: ByteArray,
    ): ByteArray? {
        var sock: DatagramSocket? = null
        return try {
            sock = DatagramSocket()
            vpnService.protect(sock)
            sock.soTimeout = 3000
            sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), port))
            val rx = ByteArray(4096)
            val pkt = DatagramPacket(rx, rx.size)
            sock.receive(pkt)
            pkt.data.copyOfRange(0, pkt.length)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun wrapSocksUdpResponse(
        sourceHost: String,
        sourcePort: Int,
        payload: ByteArray,
    ): ByteArray {
        val addrBytes = runCatching { InetAddress.getByName(sourceHost).address }.getOrNull()
        val baos = ByteArrayOutputStream(16 + payload.size)
        baos.write(0x00) // RSV
        baos.write(0x00) // RSV
        baos.write(0x00) // FRAG
        if (addrBytes != null && addrBytes.size == 4) {
            baos.write(0x01)
            baos.write(addrBytes)
        } else {
            val hostBytes = sourceHost.toByteArray(Charsets.UTF_8)
            baos.write(0x03)
            baos.write(hostBytes.size)
            baos.write(hostBytes)
        }
        baos.write((sourcePort ushr 8) and 0xFF)
        baos.write(sourcePort and 0xFF)
        baos.write(payload)
        return baos.toByteArray()
    }

    private fun dialThroughAssignedProxy(
        assignment: AppIpAssignment,
        targetHost: String,
        targetPort: Int,
    ): Socket {
        val socket = Socket()
        vpnService.protect(socket)
        try {
            val timeoutMs = if (assignment.protocol == ProxyProtocol.SOCKS5 && assignment.proxyHost == "127.0.0.1") {
                8000
            } else {
                5500
            }
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(assignment.proxyHost, assignment.proxyPort), timeoutMs)

            when (assignment.protocol) {
                ProxyProtocol.SOCKS5 -> performSocks5Connect(
                    socket = socket,
                    targetHost = targetHost,
                    targetPort = targetPort,
                    username = assignment.socksUsername,
                    password = assignment.socksPassword,
                )

                ProxyProtocol.HTTP -> performHttpConnect(
                    socket = socket,
                    targetHost = targetHost,
                    targetPort = targetPort,
                )
            }

            consecutiveFailures.remove(assignment.packageName)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            val count = consecutiveFailures
                .computeIfAbsent(assignment.packageName) { AtomicInteger(0) }
                .incrementAndGet()
            if (count >= 2) {
                consecutiveFailures.remove(assignment.packageName)
                onUpstreamFailure(assignment.packageName)
            }
            throw e
        }
    }

    private fun performSocks5Connect(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
        username: String?,
        password: String?,
    ) {
        val out = socket.getOutputStream()
        val inp = DataInputStream(socket.getInputStream())

        val useAuth = !username.isNullOrEmpty() && password != null
        if (useAuth) {
            out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()

        val ver = inp.readUnsignedByte()
        val method = inp.readUnsignedByte()
        if (ver != 0x05 || method == 0xFF) {
            throw IOException("Upstream SOCKS5 rejected greeting")
        }

        if (method == 0x02) {
            val u = (username ?: "").toByteArray(Charsets.UTF_8)
            val p = (password ?: "").toByteArray(Charsets.UTF_8)
            val auth = ByteArray(3 + u.size + p.size)
            auth[0] = 0x01
            auth[1] = u.size.toByte()
            System.arraycopy(u, 0, auth, 2, u.size)
            auth[2 + u.size] = p.size.toByte()
            System.arraycopy(p, 0, auth, 3 + u.size, p.size)
            out.write(auth)
            out.flush()

            val authVer = inp.readUnsignedByte()
            val authStatus = inp.readUnsignedByte()
            if (authVer != 0x01 || authStatus != 0x00) {
                throw IOException("Upstream SOCKS5 auth failed")
            }
        }

        val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
        val req = ByteArray(7 + hostBytes.size)
        req[0] = 0x05
        req[1] = 0x01
        req[2] = 0x00
        req[3] = 0x03
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        req[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
        req[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
        out.write(req)
        out.flush()

        val repVer = inp.readUnsignedByte()
        val repCode = inp.readUnsignedByte()
        inp.readUnsignedByte()
        val atyp = inp.readUnsignedByte()
        when (atyp) {
            0x01 -> inp.readFully(ByteArray(4))
            0x03 -> inp.readFully(ByteArray(inp.readUnsignedByte()))
            0x04 -> inp.readFully(ByteArray(16))
            else -> throw IOException("Unsupported upstream SOCKS5 ATYP: $atyp")
        }
        inp.readFully(ByteArray(2))
        if (repVer != 0x05 || repCode != 0x00) {
            throw IOException("Upstream SOCKS5 CONNECT failed: $repCode")
        }
    }

    private fun performHttpConnect(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
    ) {
        val out = socket.getOutputStream()
        val req = "CONNECT $targetHost:$targetPort HTTP/1.1\r\nHost: $targetHost:$targetPort\r\nProxy-Connection: Keep-Alive\r\n\r\n"
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val inp = socket.getInputStream()
        val headerBuf = ByteArrayOutputStream()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val b = inp.read()
            if (b == -1) throw IOException("EOF during HTTP CONNECT")
            headerBuf.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                break
            }
            if (headerBuf.size() > 8192) throw IOException("HTTP CONNECT header too large")
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }

        val statusLine = headerBuf.toString("US-ASCII").lineSequence().firstOrNull().orEmpty()
        if (!statusLine.contains(" 200")) {
            throw IOException("HTTP CONNECT rejected: $statusLine")
        }
    }

    private fun readSocksAddress(input: DataInputStream, atyp: Int): String {
        return when (atyp) {
            0x01 -> {
                val addr = ByteArray(4)
                input.readFully(addr)
                InetAddress.getByAddress(addr).hostAddress ?: "0.0.0.0"
            }
            0x03 -> {
                val len = input.readUnsignedByte()
                val domain = ByteArray(len)
                input.readFully(domain)
                String(domain, Charsets.UTF_8)
            }
            0x04 -> {
                val addr = ByteArray(16)
                input.readFully(addr)
                InetAddress.getByAddress(addr).hostAddress ?: "::"
            }
            else -> throw IOException("Unsupported SOCKS5 ATYP: $atyp")
        }
    }

    private fun sendSocksReply(out: OutputStream, rep: Int, bindPort: Int) {
        val reply = byteArrayOf(
            0x05,
            rep.toByte(),
            0x00,
            0x01,
            127,
            0,
            0,
            1,
            ((bindPort ushr 8) and 0xFF).toByte(),
            (bindPort and 0xFF).toByte(),
        )
        out.write(reply)
        out.flush()
    }

    private fun relayStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16384)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: Exception) {
            // Stream closed
        }
    }

    companion object {
        private const val TAG = "LocalSocksMuxServer"
    }
}
