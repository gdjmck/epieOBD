package com.ep007.obd.protocol

import java.io.ByteArrayOutputStream

sealed class UdsResult {
    data class Success(val did: Int, val payload: ByteArray) : UdsResult()
    data class NegativeResponse(val serviceId: Int, val nrc: Int) : UdsResult()
    data class Error(val message: String) : UdsResult()
}

object IsoTpUdsParser {

    fun parseReadDidResponse(rawResponse: String, expectedRxHeader: String): UdsResult {
        if (rawResponse.isBlank() || rawResponse.contains("NO DATA") || rawResponse.contains("ERROR")) {
            return UdsResult.Error("无有效响应: $rawResponse")
        }

        val targetHeader = expectedRxHeader.uppercase()
        val lines = rawResponse.split('\r', '\n')
            .map { it.replace(" ", "").uppercase() }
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

        return UdsResult.Error("非预期的 UDS 服务响应: 0x${sid.toString(16)}")
    }

    private fun reassembleIsoTp(frames: List<String>, headerLen: Int): ByteArray? {
        val buffer = ByteArrayOutputStream()
        var expectedTotalLength = -1
        var expectedNextSeq = 1

        for (frame in frames) {
            val dataHex = frame.substring(headerLen)
            val bytes = hexToBytes(dataHex)
            if (bytes.isEmpty()) continue

            val pci0 = bytes[0].toInt() and 0xFF
            val frameType = (pci0 ushr 4) and 0x0F

            when (frameType) {
                0x0 -> {
                    val sfLen = pci0 and 0x0F
                    if (bytes.size < 1 + sfLen) return null
                    return bytes.copyOfRange(1, 1 + sfLen)
                }
                0x1 -> {
                    if (bytes.size < 2) return null
                    expectedTotalLength = ((pci0 and 0x0F) shl 8) or (bytes[1].toInt() and 0xFF)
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
        if (expectedTotalLength <= 0 || fullData.size < expectedTotalLength) {
            return null
        }
        return fullData.copyOfRange(0, expectedTotalLength)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val result = ByteArray(len)
        for (i in 0 until len) {
            result[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return result
    }
}
