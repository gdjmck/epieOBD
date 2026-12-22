package com.ep007.obd.protocol

import java.io.ByteArrayOutputStream
import java.util.Locale

sealed class UdsResult {
    data class Success(val did: Int, val payload: ByteArray) : UdsResult()
    data class NegativeResponse(val serviceId: Int, val nrc: Int) : UdsResult()
    data class Error(val message: String) : UdsResult()
}

data class DtcEntry(
    val code: String,
    val statusByte: Int?,
    val ecuHeader: String
)

object IsoTpUdsParser {

    private val HEADER_11BIT_REGEX = Regex("^7[0-9A-F]{2}")

    private fun isTransportError(upper: String): Boolean {
        return upper.isBlank() ||
            upper.contains("NO DATA") ||
            upper.contains("ERROR") ||
            upper.contains("BUFFER FULL") ||
            upper.contains("STOPPED") ||
            upper.contains("UNABLE TO CONNECT") ||
            upper.contains("?")
    }

    private fun normalizeLines(rawResponse: String): List<String> {
        return rawResponse.uppercase(Locale.US)
            .split('\r', '\n')
            .map { it.replace(" ", "").trim() }
            .filter { it.isNotEmpty() && it != "SEARCHING..." }
    }

    fun parseReadDidResponse(rawResponse: String, expectedRxHeader: String): UdsResult {
        val upper = rawResponse.uppercase(Locale.US)
        if (isTransportError(upper)) {
            return UdsResult.Error("无有效响应: ${rawResponse.trim()}")
        }

        val targetHeader = expectedRxHeader.trim().uppercase(Locale.US)
        val lines = normalizeLines(rawResponse)
            .filter { it.startsWith(targetHeader) && it.length > targetHeader.length + 2 }

        if (lines.isEmpty()) {
            return UdsResult.Error("未匹配到目标 ECU ($targetHeader) 的报文")
        }

        return parseUdsFramesForHeader(lines, targetHeader.length)
    }

    /**
     * 解析 700..7FF 范围内任意 Header 返回的 UDS 报文（用于全车 ECU 自动探针）
     */
    fun parseAnyHeaderReadDidResponses(rawResponse: String): List<Pair<String, UdsResult>> {
        val upper = rawResponse.uppercase(Locale.US)
        if (isTransportError(upper)) return emptyList()

        val grouped = linkedMapOf<String, MutableList<String>>()
        for (line in normalizeLines(rawResponse)) {
            val match = HEADER_11BIT_REGEX.find(line) ?: continue
            val header = match.value
            if (line.length > header.length + 2) {
                grouped.getOrPut(header) { mutableListOf() }.add(line)
            }
        }

        return grouped.map { (header, frames) ->
            header to parseUdsFramesForHeader(frames, header.length)
        }
    }

    private fun parseUdsFramesForHeader(lines: List<String>, headerLen: Int): UdsResult {
        val reassembled = reassembleIsoTp(lines, headerLen)
            ?: return UdsResult.Error("ISO-TP 多帧重组失败或帧序不连续")

        if (reassembled.isEmpty()) return UdsResult.Error("重组后数据为空")

        val sid = reassembled[0].toInt() and 0xFF

        if (sid == 0x7F && reassembled.size >= 3) {
            val reqSid = reassembled[1].toInt() and 0xFF
            val nrc = reassembled[2].toInt() and 0xFF
            return UdsResult.NegativeResponse(reqSid, nrc)
        }

        if (sid == 0x62 && reassembled.size >= 3) {
            val did = ((reassembled[1].toInt() and 0xFF) shl 8) or (reassembled[2].toInt() and 0xFF)
            val payload = reassembled.copyOfRange(3, reassembled.size)
            return UdsResult.Success(did, payload)
        }

        return UdsResult.Error("非预期的 UDS 服务响应: 0x${sid.toString(16).uppercase(Locale.US)}")
    }

    /**
     * 解析 10 03 扩展会话响应（确认 50 03）
     */
    fun parseSessionResponse(rawResponse: String, expectedRxHeader: String, targetSession: Int): Result<Unit> {
        val upper = rawResponse.uppercase(Locale.US)
        if (isTransportError(upper)) {
            return Result.failure(IllegalStateException("无响应: ${rawResponse.trim()}"))
        }
        val targetHeader = expectedRxHeader.trim().uppercase(Locale.US)
        val lines = normalizeLines(rawResponse)
            .filter { it.startsWith(targetHeader) && it.length > targetHeader.length + 2 }
        if (lines.isEmpty()) {
            return Result.failure(IllegalStateException("未匹配到 $targetHeader 会话响应"))
        }
        val data = reassembleIsoTp(lines, targetHeader.length)
            ?: return Result.failure(IllegalStateException("会话响应解析失败"))
        if (data.size >= 2 && (data[0].toInt() and 0xFF) == 0x50 && (data[1].toInt() and 0xFF) == targetSession) {
            return Result.success(Unit)
        }
        if (data.size >= 3 && (data[0].toInt() and 0xFF) == 0x7F) {
            val nrc = data[2].toInt() and 0xFF
            return Result.failure(IllegalStateException("拒绝进入会话: NRC 0x%02X (%s)".format(Locale.US, nrc, nrcDescription(nrc))))
        }
        return Result.failure(IllegalStateException("非预期会话响应: ${formatHex(data)}"))
    }

    /**
     * 解析标准 OBD-II 01xx 支持位图（0100 / 0120 / 0140 / 0160 / 0180 / 01A0）
     */
    fun parseObd01SupportedPids(rawResponse: String, basePid: Int): Result<Map<String, List<Int>>> {
        val upper = rawResponse.uppercase(Locale.US)
        if (isTransportError(upper)) {
            return Result.failure(IllegalStateException("无响应"))
        }
        val grouped = linkedMapOf<String, MutableList<String>>()
        for (line in normalizeLines(rawResponse)) {
            val match = HEADER_11BIT_REGEX.find(line) ?: continue
            val header = match.value
            if (line.length > header.length + 2) {
                grouped.getOrPut(header) { mutableListOf() }.add(line)
            }
        }
        val resultMap = linkedMapOf<String, List<Int>>()
        for ((header, frames) in grouped) {
            val payload = reassembleIsoTp(frames, header.length) ?: continue
            if (payload.size >= 6 &&
                (payload[0].toInt() and 0xFF) == 0x41 &&
                (payload[1].toInt() and 0xFF) == (basePid and 0xFF)
            ) {
                val supported = mutableListOf<Int>()
                for (bitIdx in 0 until 32) {
                    val byteVal = payload[2 + (bitIdx / 8)].toInt() and 0xFF
                    val mask = 1 shl (7 - (bitIdx % 8))
                    if ((byteVal and mask) != 0) {
                        supported.add(basePid + bitIdx + 1)
                    }
                }
                resultMap[header] = supported
            }
        }
        if (resultMap.isEmpty()) {
            return Result.failure(IllegalStateException("未解析到 41 %02X 位图响应".format(Locale.US, basePid)))
        }
        return Result.success(resultMap)
    }

    /**
     * 解析标准 OBD-II 03 故障码（43 count [hi lo]...）
     */
    fun parseObd03Dtcs(rawResponse: String): Result<List<DtcEntry>> {
        val upper = rawResponse.uppercase(Locale.US)
        if (isTransportError(upper)) {
            return Result.failure(IllegalStateException("无响应: ${rawResponse.trim()}"))
        }
        val grouped = linkedMapOf<String, MutableList<String>>()
        for (line in normalizeLines(rawResponse)) {
            val match = HEADER_11BIT_REGEX.find(line) ?: continue
            val header = match.value
            if (line.length > header.length + 2) {
                grouped.getOrPut(header) { mutableListOf() }.add(line)
            }
        }
        val dtcs = mutableListOf<DtcEntry>()
        for ((header, frames) in grouped) {
            val payload = reassembleIsoTp(frames, header.length) ?: continue
            if (payload.isEmpty() || (payload[0].toInt() and 0xFF) != 0x43) continue
            // CAN ISO 15765-4 格式: 43 <count> <b0 b1>...
            val startIdx = if (payload.size >= 2 && (payload.size - 2) % 2 == 0) 2 else 1
            var i = startIdx
            while (i + 1 < payload.size) {
                val b0 = payload[i].toInt() and 0xFF
                val b1 = payload[i + 1].toInt() and 0xFF
                if (b0 != 0 || b1 != 0) {
                    dtcs.add(DtcEntry(formatJ2012Dtc(b0, b1, null), null, header))
                }
                i += 2
            }
        }
        return Result.success(dtcs)
    }

    /**
     * 解析 UDS 19 02 FF 故障码响应（59 02 <mask> [hi mid lo status]...）
     */
    fun parseUds19Dtcs(rawResponse: String, expectedRxHeader: String): Result<List<DtcEntry>> {
        val upper = rawResponse.uppercase(Locale.US)
        if (isTransportError(upper)) {
            return Result.failure(IllegalStateException("无响应: ${rawResponse.trim()}"))
        }
        val targetHeader = expectedRxHeader.trim().uppercase(Locale.US)
        val lines = normalizeLines(rawResponse)
            .filter { it.startsWith(targetHeader) && it.length > targetHeader.length + 2 }
        if (lines.isEmpty()) {
            return Result.failure(IllegalStateException("未匹配到 $targetHeader 的 19 02 响应"))
        }
        val payload = reassembleIsoTp(lines, targetHeader.length)
            ?: return Result.failure(IllegalStateException("DTC 多帧重组失败"))
        if (payload.size >= 3 && (payload[0].toInt() and 0xFF) == 0x7F) {
            val nrc = payload[2].toInt() and 0xFF
            return Result.failure(IllegalStateException("NRC 0x%02X (%s)".format(Locale.US, nrc, nrcDescription(nrc))))
        }
        if (payload.size < 3 || (payload[0].toInt() and 0xFF) != 0x59) {
            return Result.failure(IllegalStateException("非预期响应: ${formatHex(payload)}"))
        }
        val dtcs = mutableListOf<DtcEntry>()
        var i = 3
        while (i + 3 < payload.size) {
            val b0 = payload[i].toInt() and 0xFF
            val b1 = payload[i + 1].toInt() and 0xFF
            val b2 = payload[i + 2].toInt() and 0xFF
            val status = payload[i + 3].toInt() and 0xFF
            dtcs.add(DtcEntry(formatJ2012Dtc(b0, b1, b2), status, targetHeader))
            i += 4
        }
        return Result.success(dtcs)
    }

    private fun formatJ2012Dtc(b0: Int, b1: Int, b2: Int?): String {
        val prefix = when ((b0 ushr 6) and 0x03) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            else -> 'U'
        }
        val d1 = (b0 ushr 4) and 0x03
        val d2 = b0 and 0x0F
        val base = "%c%d%X%02X".format(Locale.US, prefix, d1, d2, b1 and 0xFF)
        return if (b2 != null) "$base-%02X".format(Locale.US, b2 and 0xFF) else base
    }

    private fun reassembleIsoTp(frames: List<String>, headerLen: Int): ByteArray? {
        val buffer = ByteArrayOutputStream()
        var expectedTotalLength = -1
        var expectedNextSeq = 1
        var pendingFallback: ByteArray? = null

        for (frame in frames) {
            val dataHex = frame.substring(headerLen)
            val bytes = hexToBytesOrNull(dataHex) ?: continue
            if (bytes.isEmpty()) continue

            val pci0 = bytes[0].toInt() and 0xFF
            val frameType = (pci0 ushr 4) and 0x0F

            when (frameType) {
                0x0 -> {
                    val sfLen = pci0 and 0x0F
                    if (sfLen !in 1..7 || bytes.size < 1 + sfLen) return null
                    val sfPayload = bytes.copyOfRange(1, 1 + sfLen)
                    val isResponsePending = sfPayload.size >= 3 &&
                        (sfPayload[0].toInt() and 0xFF) == 0x7F &&
                        (sfPayload[2].toInt() and 0xFF) == 0x78
                    if (isResponsePending) {
                        pendingFallback = sfPayload
                        continue
                    }
                    return sfPayload
                }
                0x1 -> {
                    if (bytes.size < 2) return null
                    val totalLen = ((pci0 and 0x0F) shl 8) or (bytes[1].toInt() and 0xFF)
                    if (totalLen <= 0) return null
                    expectedTotalLength = totalLen
                    buffer.reset()
                    buffer.write(bytes, 2, bytes.size - 2)
                    expectedNextSeq = 1
                }
                0x2 -> {
                    val seq = pci0 and 0x0F
                    if (expectedTotalLength == -1 || seq != expectedNextSeq) {
                        return null
                    }
                    buffer.write(bytes, 1, bytes.size - 1)
                    expectedNextSeq = (expectedNextSeq + 1) and 0x0F
                }
            }
        }

        val fullData = buffer.toByteArray()
        if (expectedTotalLength > 0 && fullData.size >= expectedTotalLength) {
            return fullData.copyOfRange(0, expectedTotalLength)
        }
        return pendingFallback
    }

    private fun hexToBytesOrNull(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val len = hex.length / 2
        val result = ByteArray(len)
        for (i in 0 until len) {
            val high = hexCharToNibble(hex[i * 2])
            val low = hexCharToNibble(hex[i * 2 + 1])
            if (high < 0 || low < 0) return null
            result[i] = ((high shl 4) or low).toByte()
        }
        return result
    }

    private fun hexCharToNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    fun formatHex(bytes: ByteArray, spaced: Boolean = true): String {
        val sep = if (spaced) " " else ""
        return bytes.joinToString(sep) { "%02X".format(Locale.US, it.toInt() and 0xFF) }
    }

    fun nrcDescription(nrc: Int): String = when (nrc and 0xFF) {
        0x10 -> "generalReject"
        0x11 -> "serviceNotSupported"
        0x12 -> "subFunctionNotSupported"
        0x13 -> "incorrectMessageLength"
        0x14 -> "responseTooLong"
        0x22 -> "conditionsNotCorrect"
        0x31 -> "requestOutOfRange"
        0x33 -> "securityAccessDenied(可能存在但需安全解锁)"
        0x78 -> "responsePending"
        0x7E -> "subFuncNotSupportedInSession"
        0x7F -> "serviceNotSupportedInSession"
        else -> "NRC 0x%02X".format(Locale.US, nrc and 0xFF)
    }

    fun decodePrintableAscii(payload: ByteArray): String? {
        if (payload.isEmpty()) return null
        val trimmed = payload.dropLastWhile {
            val v = it.toInt() and 0xFF
            v == 0x00 || v == 0xFF || v == 0x20
        }
        if (trimmed.isEmpty()) return null
        val printableCount = trimmed.count {
            val v = it.toInt() and 0xFF
            v in 0x20..0x7E
        }
        if (printableCount * 10 < trimmed.size * 8) return null
        return trimmed.map {
            val v = it.toInt() and 0xFF
            if (v in 0x20..0x7E) v.toChar() else '.'
        }.joinToString("").trim().ifEmpty { null }
    }

    fun extractNumericValue(
        payload: ByteArray,
        byteOffset: Int,
        byteLength: Int,
        bigEndian: Boolean,
        signed: Boolean
    ): Long? {
        if (byteOffset < 0 || byteLength !in listOf(1, 2, 4) || byteOffset + byteLength > payload.size) {
            return null
        }
        var raw = 0L
        for (i in 0 until byteLength) {
            val srcIdx = if (bigEndian) byteOffset + i else byteOffset + (byteLength - 1 - i)
            raw = (raw shl 8) or (payload[srcIdx].toLong() and 0xFFL)
        }
        return if (signed) {
            when (byteLength) {
                1 -> raw.toByte().toLong()
                2 -> raw.toShort().toLong()
                else -> raw.toInt().toLong()
            }
        } else {
            raw
        }
    }

    fun buildPayloadHint(payload: ByteArray): String {
        if (payload.isEmpty()) return "空数据"

        val printableCount = payload.count {
            val v = it.toInt() and 0xFF
            v in 0x20..0x7E
        }
        if (payload.size >= 4 && printableCount * 10 >= payload.size * 8) {
            val text = payload.map {
                val v = it.toInt() and 0xFF
                if (v in 0x20..0x7E) v.toChar() else '.'
            }.joinToString("").trim()
            if (text.isNotEmpty()) {
                return "ASCII:\"$text\""
            }
        }

        return when (payload.size) {
            1 -> {
                val u8 = payload[0].toInt() and 0xFF
                "u8=$u8 (偏移-40=${u8 - 40})"
            }
            2 -> {
                val u16 = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                val s16 = u16.toShort().toInt()
                "u16=$u16 (×0.1=%.1f) s16=$s16".format(Locale.US, u16 * 0.1)
            }
            4 -> {
                val u0 = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                val u1 = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
                "w0=$u0(%.1f) w1=$u1(%.1f/-1000=%.1f)".format(
                    Locale.US,
                    u0 * 0.1,
                    u1 * 0.1,
                    u1 * 0.1 - 1000.0
                )
            }
            else -> "${payload.size}字节"
        }
    }
}
