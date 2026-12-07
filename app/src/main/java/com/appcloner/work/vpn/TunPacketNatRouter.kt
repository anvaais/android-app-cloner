package com.appcloner.work.vpn

import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sits between the Android VpnService TUN fd and tun2socks over an AF_UNIX SOCK_DGRAM socketpair.
 * Uses ConnectivityManager.getConnectionOwnerUid() (API 29+) on outgoing packets to tag each flow
 * with its exact originating app UID and rewrites destination IP:port into a 198.18.0.0/16 NAT
 * address so LocalSocksMuxServer can route every app simultaneously through its own assigned proxy.
 */
class TunPacketNatRouter(
    private val tunPfd: ParcelFileDescriptor,
    private val connectivityManager: ConnectivityManager?,
    private val defaultUidProvider: () -> Int?,
) {
    data class NatEntry(
        val uid: Int,
        val protocol: Int,
        val realDstIp: ByteArray,
        val realDstPort: Int,
        val virtualIpInt: Int,
        val virtualPort: Int,
    )

    private val running = AtomicBoolean(false)
    private var routerPfd: ParcelFileDescriptor? = null
    private var enginePfd: ParcelFileDescriptor? = null

    private var outboundThread: Thread? = null
    private var inboundThread: Thread? = null

    // Virtual endpoint (virtualIpInt, virtualPort) -> NatEntry
    private val virtualToReal = ConcurrentHashMap<Long, NatEntry>()
    // Flow key (uid, proto, realDstIpInt, realDstPort) -> NatEntry
    private val flowToVirtual = ConcurrentHashMap<String, NatEntry>()
    // Cache UID lookups for active 5-tuples (proto, srcPort, dstIpInt, dstPort) -> uid
    private val fiveTupleUidCache = ConcurrentHashMap<String, Int>()

    private val nextVirtualCounter = AtomicInteger(1)

    val engineFd: Int
        get() = enginePfd?.fd ?: -1

    fun start(): Int {
        if (running.getAndSet(true)) return engineFd

        val pair = createDgramSocketPair()
        routerPfd = ParcelFileDescriptor.adoptFd(getFdInt(pair[0]))
        enginePfd = ParcelFileDescriptor.adoptFd(getFdInt(pair[1]))

        val routerFdObj = routerPfd!!.fileDescriptor
        val tunIn = FileInputStream(tunPfd.fileDescriptor)
        val tunOut = FileOutputStream(tunPfd.fileDescriptor)

        outboundThread = Thread({
            val buffer = ByteArray(32768)
            while (running.get()) {
                try {
                    val len = tunIn.read(buffer)
                    if (len <= 0) {
                        if (len < 0) break
                        continue
                    }
                    processOutboundPacket(buffer, len)
                    Os.write(routerFdObj, buffer, 0, len)
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Outbound TUN pump stopped: ${e.message}")
                    }
                    break
                }
            }
        }, "ClonerTunOutbound").apply {
            isDaemon = true
            start()
        }

        inboundThread = Thread({
            val buffer = ByteArray(32768)
            while (running.get()) {
                try {
                    val len = Os.read(routerFdObj, buffer, 0, buffer.size)
                    if (len <= 0) {
                        if (len < 0) break
                        continue
                    }
                    processInboundPacket(buffer, len)
                    tunOut.write(buffer, 0, len)
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Inbound TUN pump stopped: ${e.message}")
                    }
                    break
                }
            }
        }, "ClonerTunInbound").apply {
            isDaemon = true
            start()
        }

        return engineFd
    }

    fun resolveByVirtual(virtualHost: String, virtualPort: Int): NatEntry? {
        val ipBytes = runCatching { InetAddress.getByName(virtualHost).address }.getOrNull() ?: return null
        if (ipBytes.size != 4) return null
        val ipInt = bytesToInt(ipBytes, 0)
        return virtualToReal[packVirtualKey(ipInt, virtualPort)]
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { routerPfd?.close() }
        runCatching { enginePfd?.close() }
        outboundThread?.interrupt()
        inboundThread?.interrupt()
        routerPfd = null
        enginePfd = null
        virtualToReal.clear()
        flowToVirtual.clear()
        fiveTupleUidCache.clear()
    }

    private fun processOutboundPacket(pkt: ByteArray, len: Int) {
        if (len < 20) return
        val version = (pkt[0].toInt() ushr 4) and 0x0F
        if (version != 4) return

        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 8) return

        val protocol = pkt[9].toInt() and 0xFF
        if (protocol != OsConstants.IPPROTO_TCP && protocol != OsConstants.IPPROTO_UDP) return

        val srcPort = readUint16(pkt, ihl)
        val dstPort = readUint16(pkt, ihl + 2)
        val dstIpInt = bytesToInt(pkt, 16)

        val uid = resolveFlowUid(pkt, ihl, protocol, srcPort, dstIpInt, dstPort) ?: return
        val nat = getOrCreateNatEntry(uid, protocol, pkt, 16, dstIpInt, dstPort)

        // Rewrite destination IP and destination port to the unique virtual endpoint.
        intToBytes(nat.virtualIpInt, pkt, 16)
        writeUint16(pkt, ihl + 2, nat.virtualPort)

        recomputeIpv4AndTransportChecksums(pkt, len, ihl, protocol)
    }

    private fun processInboundPacket(pkt: ByteArray, len: Int) {
        if (len < 20) return
        val version = (pkt[0].toInt() ushr 4) and 0x0F
        if (version != 4) return

        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 8) return

        val protocol = pkt[9].toInt() and 0xFF
        if (protocol != OsConstants.IPPROTO_TCP && protocol != OsConstants.IPPROTO_UDP) return

        val srcIpInt = bytesToInt(pkt, 12)
        val srcPort = readUint16(pkt, ihl)

        val nat = virtualToReal[packVirtualKey(srcIpInt, srcPort)] ?: return

        // Restore original destination IP & port into the packet's source fields.
        System.arraycopy(nat.realDstIp, 0, pkt, 12, 4)
        writeUint16(pkt, ihl, nat.realDstPort)

        recomputeIpv4AndTransportChecksums(pkt, len, ihl, protocol)
    }

    private fun resolveFlowUid(
        pkt: ByteArray,
        ihl: Int,
        protocol: Int,
        srcPort: Int,
        dstIpInt: Int,
        dstPort: Int,
    ): Int? {
        val tupleKey = "$protocol:$srcPort:$dstIpInt:$dstPort"
        fiveTupleUidCache[tupleKey]?.let { return it }

        var resolvedUid: Int? = null
        val cm = connectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cm != null) {
            runCatching {
                val srcAddr = InetAddress.getByAddress(pkt.copyOfRange(12, 16))
                val dstAddr = InetAddress.getByAddress(pkt.copyOfRange(16, 20))
                val uid = cm.getConnectionOwnerUid(
                    protocol,
                    InetSocketAddress(srcAddr, srcPort),
                    InetSocketAddress(dstAddr, dstPort),
                )
                if (uid > 0) {
                    resolvedUid = uid
                }
            }
        }

        val finalUid = resolvedUid ?: defaultUidProvider()
        if (finalUid != null) {
            if (fiveTupleUidCache.size > 4096) {
                fiveTupleUidCache.clear()
            }
            fiveTupleUidCache[tupleKey] = finalUid
        }
        return finalUid
    }

    private fun getOrCreateNatEntry(
        uid: Int,
        protocol: Int,
        pkt: ByteArray,
        dstOffset: Int,
        dstIpInt: Int,
        dstPort: Int,
    ): NatEntry {
        val flowKey = "$uid:$protocol:$dstIpInt:$dstPort"
        flowToVirtual[flowKey]?.let { return it }

        val counter = nextVirtualCounter.getAndIncrement()
        // 198.18.0.0/15 (RFC 2544 benchmark range) ensures no collision with public IPs.
        val subnetOffset = (counter / 20000) % 250
        val hostByte = ((counter / 80) % 250) + 1
        val vPort = 40000 + (counter % 20000)
        val vIpInt = (198 shl 24) or (18 shl 16) or (subnetOffset shl 8) or hostByte

        val entry = NatEntry(
            uid = uid,
            protocol = protocol,
            realDstIp = pkt.copyOfRange(dstOffset, dstOffset + 4),
            realDstPort = dstPort,
            virtualIpInt = vIpInt,
            virtualPort = vPort,
        )
        if (flowToVirtual.size > 4096) {
            flowToVirtual.clear()
            virtualToReal.clear()
        }
        flowToVirtual[flowKey] = entry
        virtualToReal[packVirtualKey(vIpInt, vPort)] = entry
        return entry
    }

    private fun recomputeIpv4AndTransportChecksums(
        pkt: ByteArray,
        len: Int,
        ihl: Int,
        protocol: Int,
    ) {
        // 1. Recompute IPv4 header checksum (bytes 10..11)
        pkt[10] = 0
        pkt[11] = 0
        var ipSum = sumBytes16(pkt, 0, ihl)
        while ((ipSum ushr 16) != 0) {
            ipSum = (ipSum and 0xFFFF) + (ipSum ushr 16)
        }
        val ipChecksum = ipSum.inv() and 0xFFFF
        writeUint16(pkt, 10, ipChecksum)

        // 2. Recompute TCP (offset +16) or UDP (offset +6) checksum with IPv4 pseudo-header
        val transportLen = len - ihl
        val checksumOffset = if (protocol == OsConstants.IPPROTO_TCP) ihl + 16 else ihl + 6
        if (len < checksumOffset + 2) return

        // UDP checksum 0 means disabled; if originally 0 keep 0 for UDP, otherwise recompute.
        if (protocol == OsConstants.IPPROTO_UDP && pkt[checksumOffset] == 0.toByte() && pkt[checksumOffset + 1] == 0.toByte()) {
            return
        }

        pkt[checksumOffset] = 0
        pkt[checksumOffset + 1] = 0

        var sum = 0
        // Pseudo-header: srcIp (4) + dstIp (4) + proto (2) + transportLen (2)
        sum += sumBytes16(pkt, 12, 8)
        sum += protocol
        sum += transportLen
        sum += sumBytes16(pkt, ihl, transportLen)

        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        var finalChecksum = sum.inv() and 0xFFFF
        if (protocol == OsConstants.IPPROTO_UDP && finalChecksum == 0) {
            finalChecksum = 0xFFFF
        }
        writeUint16(pkt, checksumOffset, finalChecksum)
    }

    private fun sumBytes16(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        return sum
    }

    private fun packVirtualKey(ipInt: Int, port: Int): Long {
        return (ipInt.toLong() shl 16) or (port.toLong() and 0xFFFFL)
    }

    private fun bytesToInt(b: ByteArray, offset: Int): Int {
        return ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
    }

    private fun intToBytes(value: Int, b: ByteArray, offset: Int) {
        b[offset] = ((value ushr 24) and 0xFF).toByte()
        b[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        b[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        b[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readUint16(b: ByteArray, offset: Int): Int {
        return ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)
    }

    private fun writeUint16(b: ByteArray, offset: Int, value: Int) {
        b[offset] = ((value ushr 8) and 0xFF).toByte()
        b[offset + 1] = (value and 0xFF).toByte()
    }

    private fun createDgramSocketPair(): Array<FileDescriptor> {
        val fd0 = FileDescriptor()
        val fd1 = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, fd0, fd1)
        return arrayOf(fd0, fd1)
    }

    private fun getFdInt(fd: FileDescriptor): Int {
        val field = FileDescriptor::class.java.getDeclaredField("descriptor")
        field.isAccessible = true
        return field.getInt(fd)
    }

    companion object {
        private const val TAG = "TunPacketNatRouter"
    }
}
