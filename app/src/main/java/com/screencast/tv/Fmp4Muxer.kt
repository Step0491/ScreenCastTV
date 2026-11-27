package com.screencast.tv

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class Fmp4Muxer(
    private val width: Int,
    private val height: Int,
    private val timescale: Int = 90_000
) {
    private var sequenceNumber = 1
    private var baseDecodeTime = 0L
    private var lastPtsUs = -1L

    var initSegment: ByteArray? = null
        private set

    var codecString: String = "avc1.42E01F"
        private set

    fun initialize(spsWithStartCode: ByteArray, ppsWithStartCode: ByteArray) {
        val sps = stripStartCode(spsWithStartCode)
        val pps = stripStartCode(ppsWithStartCode)
        if (sps.size >= 4) {
            codecString = String.format(
                "avc1.%02X%02X%02X",
                sps[1].toInt() and 0xFF,
                sps[2].toInt() and 0xFF,
                sps[3].toInt() and 0xFF
            )
        }

        val ftyp = buildFtyp()
        val moov = buildMoov(sps, pps)
        val out = ByteArrayOutputStream(ftyp.size + moov.size)
        out.write(ftyp)
        out.write(moov)
        initSegment = out.toByteArray()
    }

    fun muxFrame(annexBFrame: ByteArray, ptsUs: Long, isKeyFrame: Boolean): ByteArray? {
        if (initSegment == null) return null

        val avccPayload = annexBToAvcc(annexBFrame)
        if (avccPayload.isEmpty()) return null

        val duration = if (lastPtsUs < 0) {
            timescale / 30
        } else {
            val deltaUs = (ptsUs - lastPtsUs).coerceIn(1_000L, 500_000L)
            ((deltaUs * timescale) / 1_000_000L).toInt().coerceAtLeast(1)
        }
        lastPtsUs = ptsUs

        val currentSeq = sequenceNumber++
        val currentDecodeTime = baseDecodeTime
        baseDecodeTime += duration

        val sampleFlags = if (isKeyFrame) 0x02000000 else 0x01010000

        // Calculate exact moof size first to set trun data_offset = moofSize + 8
        val moofPlaceholder = buildMoof(
            seq = currentSeq,
            decodeTime = currentDecodeTime,
            duration = duration,
            sampleSize = avccPayload.size,
            sampleFlags = sampleFlags,
            dataOffset = 0
        )
        val moof = buildMoof(
            seq = currentSeq,
            decodeTime = currentDecodeTime,
            duration = duration,
            sampleSize = avccPayload.size,
            sampleFlags = sampleFlags,
            dataOffset = moofPlaceholder.size + 8
        )

        val out = ByteArrayOutputStream(moof.size + 8 + avccPayload.size)
        out.write(moof)
        writeInt32(out, 8 + avccPayload.size)
        out.write("mdat".toByteArray(Charsets.US_ASCII))
        out.write(avccPayload)
        return out.toByteArray()
    }

    private fun buildFtyp(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("isom".toByteArray(Charsets.US_ASCII))
        writeInt32(body, 0x200)
        body.write("isom".toByteArray(Charsets.US_ASCII))
        body.write("iso2".toByteArray(Charsets.US_ASCII))
        body.write("avc1".toByteArray(Charsets.US_ASCII))
        body.write("mp41".toByteArray(Charsets.US_ASCII))
        return box("ftyp", body.toByteArray())
    }

    private fun buildMoov(sps: ByteArray, pps: ByteArray): ByteArray {
        val mvhd = buildMvhd()
        val trak = buildTrak(sps, pps)
        val mvex = buildMvex()
        val body = ByteArrayOutputStream()
        body.write(mvhd)
        body.write(trak)
        body.write(mvex)
        return box("moov", body.toByteArray())
    }

    private fun buildMvhd(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(0) // version 0
        writeInt24(b, 0) // flags
        writeInt32(b, 0) // creation_time
        writeInt32(b, 0) // modification_time
        writeInt32(b, timescale)
        writeInt32(b, 0) // duration
        writeInt32(b, 0x00010000) // rate 1.0
        writeInt16(b, 0x0100) // volume 1.0
        b.write(ByteArray(10)) // reserved
        writeIdentityMatrix(b)
        b.write(ByteArray(24)) // pre_defined
        writeInt32(b, 2) // next_track_ID
        return box("mvhd", b.toByteArray())
    }

    private fun buildTrak(sps: ByteArray, pps: ByteArray): ByteArray {
        val tkhd = buildTkhd()
        val mdia = buildMdia(sps, pps)
        val body = ByteArrayOutputStream()
        body.write(tkhd)
        body.write(mdia)
        return box("trak", body.toByteArray())
    }

    private fun buildTkhd(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(0) // version 0
        writeInt24(b, 0x000003) // track_enabled | track_in_movie
        writeInt32(b, 0) // creation_time
        writeInt32(b, 0) // modification_time
        writeInt32(b, 1) // track_ID
        writeInt32(b, 0) // reserved
        writeInt32(b, 0) // duration
        b.write(ByteArray(8)) // reserved
        writeInt16(b, 0) // layer
        writeInt16(b, 0) // alternate_group
        writeInt16(b, 0) // volume
        writeInt16(b, 0) // reserved
        writeIdentityMatrix(b)
        writeInt32(b, width shl 16)
        writeInt32(b, height shl 16)
        return box("tkhd", b.toByteArray())
    }

    private fun buildMdia(sps: ByteArray, pps: ByteArray): ByteArray {
        val mdhd = buildMdhd()
        val hdlr = buildHdlr()
        val minf = buildMinf(sps, pps)
        val body = ByteArrayOutputStream()
        body.write(mdhd)
        body.write(hdlr)
        body.write(minf)
        return box("mdia", body.toByteArray())
    }

    private fun buildMdhd(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(0) // version 0
        writeInt24(b, 0)
        writeInt32(b, 0)
        writeInt32(b, 0)
        writeInt32(b, timescale)
        writeInt32(b, 0)
        writeInt16(b, 0x55C4) // "und"
        writeInt16(b, 0)
        return box("mdhd", b.toByteArray())
    }

    private fun buildHdlr(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(0)
        writeInt24(b, 0)
        writeInt32(b, 0)
        b.write("vide".toByteArray(Charsets.US_ASCII))
        b.write(ByteArray(12))
        b.write("VideoHandler\u0000".toByteArray(Charsets.US_ASCII))
        return box("hdlr", b.toByteArray())
    }

    private fun buildMinf(sps: ByteArray, pps: ByteArray): ByteArray {
        val vmhd = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 1)
            write(ByteArray(8))
        }.let { box("vmhd", it.toByteArray()) }

        val url = box("url ", byteArrayOf(0, 0, 0, 1))
        val dref = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 0)
            writeInt32(this, 1)
            write(url)
        }.let { box("dref", it.toByteArray()) }
        val dinf = box("dinf", dref)

        val stbl = buildStbl(sps, pps)
        val body = ByteArrayOutputStream()
        body.write(vmhd)
        body.write(dinf)
        body.write(stbl)
        return box("minf", body.toByteArray())
    }

    private fun buildStbl(sps: ByteArray, pps: ByteArray): ByteArray {
        val avcC = buildAvcC(sps, pps)
        val avc1Body = ByteArrayOutputStream().apply {
            write(ByteArray(6)) // reserved
            writeInt16(this, 1) // data_reference_index
            write(ByteArray(16)) // pre_defined + reserved
            writeInt16(this, width)
            writeInt16(this, height)
            writeInt32(this, 0x00480000) // horizresolution 72 dpi
            writeInt32(this, 0x00480000) // vertresolution 72 dpi
            writeInt32(this, 0) // reserved
            writeInt16(this, 1) // frame_count
            write(ByteArray(32)) // compressorname
            writeInt16(this, 0x0018) // depth 24
            writeInt16(this, 0xFFFF) // pre_defined -1
            write(avcC)
        }
        val avc1 = box("avc1", avc1Body.toByteArray())

        val stsd = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 0)
            writeInt32(this, 1)
            write(avc1)
        }.let { box("stsd", it.toByteArray()) }

        val emptyFullBox8 = ByteArray(8)
        val stts = box("stts", emptyFullBox8)
        val stsc = box("stsc", emptyFullBox8)
        val stsz = box("stsz", ByteArray(12))
        val stco = box("stco", emptyFullBox8)

        val body = ByteArrayOutputStream()
        body.write(stsd)
        body.write(stts)
        body.write(stsc)
        body.write(stsz)
        body.write(stco)
        return box("stbl", body.toByteArray())
    }

    private fun buildAvcC(sps: ByteArray, pps: ByteArray): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(1) // configurationVersion
        b.write(if (sps.size > 1) sps[1].toInt() else 0x42)
        b.write(if (sps.size > 2) sps[2].toInt() else 0xE0)
        b.write(if (sps.size > 3) sps[3].toInt() else 0x1F)
        b.write(0xFF) // 4-byte NAL length prefix
        b.write(0xE1) // 1 SPS
        writeInt16(b, sps.size)
        b.write(sps)
        b.write(1) // 1 PPS
        writeInt16(b, pps.size)
        b.write(pps)
        return box("avcC", b.toByteArray())
    }

    private fun buildMvex(): ByteArray {
        val trex = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 0)
            writeInt32(this, 1) // track_ID
            writeInt32(this, 1) // default_sample_description_index
            writeInt32(this, 0) // default_sample_duration
            writeInt32(this, 0) // default_sample_size
            writeInt32(this, 0) // default_sample_flags
        }.let { box("trex", it.toByteArray()) }
        return box("mvex", trex)
    }

    private fun buildMoof(
        seq: Int,
        decodeTime: Long,
        duration: Int,
        sampleSize: Int,
        sampleFlags: Int,
        dataOffset: Int
    ): ByteArray {
        val mfhd = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 0)
            writeInt32(this, seq)
        }.let { box("mfhd", it.toByteArray()) }

        val tfhd = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 0x020000) // default-base-is-moof
            writeInt32(this, 1) // track_ID
        }.let { box("tfhd", it.toByteArray()) }

        val tfdt = ByteArrayOutputStream().apply {
            write(1) // version 1 (64-bit)
            writeInt24(this, 0)
            writeInt64(this, decodeTime)
        }.let { box("tfdt", it.toByteArray()) }

        val trun = ByteArrayOutputStream().apply {
            write(0)
            writeInt24(this, 0x000701) // data_offset + duration + size + flags
            writeInt32(this, 1) // sample_count = 1
            writeInt32(this, dataOffset)
            writeInt32(this, duration)
            writeInt32(this, sampleSize)
            writeInt32(this, sampleFlags)
        }.let { box("trun", it.toByteArray()) }

        val traf = ByteArrayOutputStream().apply {
            write(tfhd)
            write(tfdt)
            write(trun)
        }.let { box("traf", it.toByteArray()) }

        val moofBody = ByteArrayOutputStream().apply {
            write(mfhd)
            write(traf)
        }.toByteArray()
        return box("moof", moofBody)
    }

    companion object {
        fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
            val nals = mutableListOf<ByteArray>()
            var i = 0
            var nalStart = -1
            while (i < data.size) {
                val startCodeLen = when {
                    i + 3 < data.size &&
                        data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                        data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> 4
                    i + 2 < data.size &&
                        data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                        data[i + 2].toInt() == 1 -> 3
                    else -> 0
                }
                if (startCodeLen > 0) {
                    if (nalStart >= 0 && i > nalStart) {
                        nals.add(data.copyOfRange(nalStart, i))
                    }
                    i += startCodeLen
                    nalStart = i
                } else {
                    i++
                }
            }
            if (nalStart >= 0 && nalStart < data.size) {
                nals.add(data.copyOfRange(nalStart, data.size))
            }
            return nals
        }

        private fun stripStartCode(data: ByteArray): ByteArray {
            val nals = splitAnnexBNals(data)
            return nals.firstOrNull() ?: data
        }

        private fun annexBToAvcc(data: ByteArray): ByteArray {
            val nals = splitAnnexBNals(data)
            if (nals.isEmpty()) {
                val out = ByteArrayOutputStream(4 + data.size)
                writeInt32(out, data.size)
                out.write(data)
                return out.toByteArray()
            }
            val out = ByteArrayOutputStream(data.size + nals.size * 4)
            for (nal in nals) {
                if (nal.isEmpty()) continue
                writeInt32(out, nal.size)
                out.write(nal)
            }
            return out.toByteArray()
        }

        private fun box(type: String, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(8 + payload.size)
            writeInt32(out, 8 + payload.size)
            out.write(type.toByteArray(Charsets.US_ASCII))
            out.write(payload)
            return out.toByteArray()
        }

        private fun writeInt16(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun writeInt24(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun writeInt32(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 24) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun writeInt64(out: ByteArrayOutputStream, value: Long) {
            val buf = ByteBuffer.allocate(8).putLong(value).array()
            out.write(buf)
        }

        private fun writeIdentityMatrix(out: ByteArrayOutputStream) {
            writeInt32(out, 0x00010000)
            writeInt32(out, 0)
            writeInt32(out, 0)
            writeInt32(out, 0)
            writeInt32(out, 0x00010000)
            writeInt32(out, 0)
            writeInt32(out, 0)
            writeInt32(out, 0)
            writeInt32(out, 0x40000000)
        }
    }
}
