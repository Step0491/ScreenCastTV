package com.screencast.tv

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Self-contained block IMA ADPCM Stereo encoder (4:1 compression).
 * Each block embeds its initial predictor & step index for both L and R channels,
 * so dropping any packet on congested Wi-Fi never corrupts subsequent audio blocks.
 *
 * Block layout (Little-Endian):
 *  - [0..1]   L predictor (Int16)
 *  - [2]      L stepIndex (UInt8)
 *  - [3]      reserved (0)
 *  - [4..5]   R predictor (Int16)
 *  - [6]      R stepIndex (UInt8)
 *  - [7]      reserved (0)
 *  - [8..end] interleaved nibbles: low nibble = L sample, high nibble = R sample
 */
object ImaAdpcmCodec {

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    fun encodeStereoBlock(pcm16Le: ByteArray): ByteArray {
        val frameCount = pcm16Le.size / 4
        if (frameCount <= 1) return ByteArray(0)

        val input = ByteBuffer.wrap(pcm16Le).order(ByteOrder.LITTLE_ENDIAN)
        var predL = input.short.toInt()
        var predR = input.short.toInt()
        var idxL = 0
        var idxR = 0

        val out = ByteArray(8 + (frameCount - 1))
        val hdr = ByteBuffer.wrap(out, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putShort(predL.toShort())
        hdr.put(idxL.toByte())
        hdr.put(0)
        hdr.putShort(predR.toShort())
        hdr.put(idxR.toByte())
        hdr.put(0)

        var outPos = 8
        for (i in 1 until frameCount) {
            val sampleL = input.short.toInt()
            val sampleR = input.short.toInt()

            val resL = encodeSample(sampleL, predL, idxL)
            val nibL = resL and 0x0F
            predL = (resL shr 16)
            idxL = (resL shr 8) and 0xFF

            val resR = encodeSample(sampleR, predR, idxR)
            val nibR = resR and 0x0F
            predR = (resR shr 16)
            idxR = (resR shr 8) and 0xFF

            out[outPos++] = (nibL or (nibR shl 4)).toByte()
        }
        return out
    }

    private fun encodeSample(sample: Int, predictor: Int, index: Int): Int {
        val step = STEP_TABLE[index]
        var diff = sample - predictor
        var code = 0
        if (diff < 0) {
            code = 8
            diff = -diff
        }

        var delta = step shr 3
        var stepTmp = step
        if (diff >= stepTmp) {
            code = code or 4
            diff -= stepTmp
            delta += stepTmp
        }
        stepTmp = stepTmp shr 1
        if (diff >= stepTmp) {
            code = code or 2
            diff -= stepTmp
            delta += stepTmp
        }
        stepTmp = stepTmp shr 1
        if (diff >= stepTmp) {
            code = code or 1
            delta += stepTmp
        }

        var newPred = if ((code and 8) != 0) predictor - delta else predictor + delta
        newPred = newPred.coerceIn(-32768, 32767)
        val newIndex = (index + INDEX_TABLE[code]).coerceIn(0, 88)

        return (newPred shl 16) or ((newIndex and 0xFF) shl 8) or (code and 0x0F)
    }
}
