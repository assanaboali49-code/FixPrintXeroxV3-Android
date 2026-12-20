package com.fixprint.plugin.network

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets

data class PrinterStatusReport(
    val description: String,
    val totalPages: Int?,
    val supplies: List<Pair<String, String>>
)

object SnmpClient {

    fun queryStatus(ip: String, community: String = "public", timeoutMs: Int = 2500): Result<PrinterStatusReport> = runCatching {
        val desc = snmpGetString(ip, community, intArrayOf(1, 3, 6, 1, 2, 1, 1, 1, 0), timeoutMs) ?: "غير متاح"
        val pages = snmpGetInt(ip, community, intArrayOf(1, 3, 6, 1, 2, 1, 43, 10, 2, 1, 4, 1, 1), timeoutMs)

        val supplies = mutableListOf<Pair<String, String>>()
        for (idx in 1..4) {
            val name = snmpGetString(ip, community, intArrayOf(1, 3, 6, 1, 2, 1, 43, 11, 1, 1, 6, 1, idx), timeoutMs) ?: break
            val max = snmpGetInt(ip, community, intArrayOf(1, 3, 6, 1, 2, 1, 43, 11, 1, 1, 8, 1, idx), timeoutMs) ?: -1
            val lvl = snmpGetInt(ip, community, intArrayOf(1, 3, 6, 1, 2, 1, 43, 11, 1, 1, 9, 1, idx), timeoutMs) ?: -1
            val pctText = when {
                max > 0 && lvl >= 0 -> "${((lvl * 100) / max).coerceIn(0, 100)}%"
                lvl == -3 -> "متاح (OK)"
                lvl == -2 -> "غير معروف"
                else -> "مستوى: $lvl"
            }
            supplies.add(name to pctText)
        }
        PrinterStatusReport(desc, pages, supplies)
    }

    private fun snmpGetString(ip: String, community: String, oid: IntArray, timeoutMs: Int): String? {
        val resp = snmpGetRaw(ip, community, oid, timeoutMs) ?: return null
        val (_, value) = parseFirstVarBind(resp) ?: return null
        return value.toString(StandardCharsets.UTF_8).trim().ifEmpty { null }
    }

    private fun snmpGetInt(ip: String, community: String, oid: IntArray, timeoutMs: Int): Int? {
        val resp = snmpGetRaw(ip, community, oid, timeoutMs) ?: return null
        val (tag, value) = parseFirstVarBind(resp) ?: return null
        if (tag != 0x02 && tag != 0x41 && tag != 0x42) return null
        var acc = 0
        for (b in value) acc = (acc shl 8) or (b.toInt() and 0xFF)
        if (tag == 0x02 && value.isNotEmpty() && (value[0].toInt() and 0x80) != 0) {
            val shift = (4 - value.size) * 8
            if (shift > 0) acc = (acc shl shift) shr shift
        }
        return acc
    }

    private fun snmpGetRaw(ip: String, community: String, oid: IntArray, timeoutMs: Int): ByteArray? = runCatching {
        val pkt = buildGetRequest(community, oid)
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            val addr = InetAddress.getByName(ip.trim())
            sock.send(DatagramPacket(pkt, pkt.size, addr, 161))
            val buf = ByteArray(1500)
            val reply = DatagramPacket(buf, buf.size)
            sock.receive(reply)
            reply.data.copyOf(reply.length)
        }
    }.getOrNull()

    private fun buildGetRequest(community: String, oid: IntArray): ByteArray {
        val oidBytes = encodeOid(oid)
        val varBind = tlv(0x30, tlv(0x06, oidBytes) + byteArrayOf(0x05, 0x00))
        val varBindList = tlv(0x30, varBind)
        val pduBody = tlv(0x02, byteArrayOf(1)) + tlv(0x02, byteArrayOf(0)) + tlv(0x02, byteArrayOf(0)) + varBindList
        val pdu = tlv(0xA0, pduBody)
        val msgBody = tlv(0x02, byteArrayOf(0)) +
            tlv(0x04, community.toByteArray(StandardCharsets.US_ASCII)) + pdu
        return tlv(0x30, msgBody)
    }

    private fun encodeOid(oid: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(oid[0] * 40 + oid[1])
        for (i in 2 until oid.size) {
            var v = oid[i]
            val stack = mutableListOf<Int>()
            stack.add(v and 0x7F)
            v = v ushr 7
            while (v > 0) {
                stack.add((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            for (j in stack.size - 1 downTo 0) out.write(stack[j])
        }
        return out.toByteArray()
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> { out.write(0x81); out.write(len) }
            else -> { out.write(0x82); out.write((len shr 8) and 0xFF); out.write(len and 0xFF) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun readLen(data: ByteArray, idx: Int): Pair<Int, Int>? {
        if (idx >= data.size) return null
        val first = data[idx].toInt() and 0xFF
        if (first < 128) return first to (idx + 1)
        val numBytes = first and 0x7F
        if (idx + 1 + numBytes > data.size) return null
        var len = 0
        for (i in 0 until numBytes) len = (len shl 8) or (data[idx + 1 + i].toInt() and 0xFF)
        return len to (idx + 1 + numBytes)
    }

    private fun parseFirstVarBind(data: ByteArray): Pair<Int, ByteArray>? {
        var i = 0
        if (i >= data.size || data[i].toInt() != 0x30) return null
        i = readLen(data, i + 1)?.second ?: return null
        if (data[i].toInt() != 0x02) return null
        val (vLen, vStart) = readLen(data, i + 1) ?: return null
        i = vStart + vLen
        if (data[i].toInt() != 0x04) return null
        val (cLen, cStart) = readLen(data, i + 1) ?: return null
        i = cStart + cLen
        if ((data[i].toInt() and 0xFF) != 0xA2) return null
        i = readLen(data, i + 1)?.second ?: return null
        repeat(3) {
            if (data[i].toInt() != 0x02) return null
            val (l, s) = readLen(data, i + 1) ?: return null
            i = s + l
        }
        if (data[i].toInt() != 0x30) return null
        i = readLen(data, i + 1)?.second ?: return null
        if (data[i].toInt() != 0x30) return null
        i = readLen(data, i + 1)?.second ?: return null
        if (data[i].toInt() != 0x06) return null
        val (oLen, oStart) = readLen(data, i + 1) ?: return null
        i = oStart + oLen
        val tag = data[i].toInt() and 0xFF
        val (valLen, valStart) = readLen(data, i + 1) ?: return null
        if (valStart + valLen > data.size) return null
        return tag to data.copyOfRange(valStart, valStart + valLen)
    }
}
