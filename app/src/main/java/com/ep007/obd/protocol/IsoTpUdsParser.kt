package com.ep007.obd.protocol

import java.io.ByteArrayOutputStream
import java.util.Locale

sealed class UdsResult {
    data class Success(val did: Int, val payload: ByteArray) : UdsResult()
    data class NegativeResponse(val serviceId: Int, val nrc: Int) : UdsResult()
    data class Error(val message: String) : UdsResult()
}

object IsoTpUdsParser {

    fun parseReadDidResponse(rawResponse: String, expectedRxHeader: String): UdsResult {
        val upper = rawResponse.uppercase(Locale.US)
        if (upper.isBlank() ||
            upper.contains("NO DATA") ||
            upper.contains("ERROR") ||
            upper.contains("BUFFER FULL") ||
            upper.contains("STOPPED") ||
            upper.contains("UNABLE TO CONNECT") ||
            upper.contains("?")
        ) {
            return UdsResult.Error("无有效响应: ${rawResponse.trim()}")
        }

        val targetHeader = expectedRxHeader.trim().uppercase(Locale.US)
        val lines = upper.split('\r', '\n')
            .map { it.replace(" ", "") }
            .filter { it.startsWith(targetHeader) && it.length > targetHeader.length + 2 }

        if (lines.isEmpty()) {
            return UdsResult.Error("未匹配到目标 ECU ($targetHeader) 的报文")
        }

        val reassembled = reassembleIsoTp(lines, targetHeader.length)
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
                        (sfPayload[1].toInt() and 0xFF) == 0x22 &&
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
