package com.screencast.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class Fmp4MuxerTest {

    @Test
    fun initAndMediaSegmentsHaveValidIsoBoxesAndDataOffset() {
        val muxer = Fmp4Muxer(1920, 1080)
        // Minimal Baseline Profile SPS & PPS Annex-B
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xE0.toByte(), 0x28, 0x8C.toByte(), 0x8D.toByte(), 0x40)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

        muxer.initialize(sps, pps)
        assertEquals("avc1.42E028", muxer.codecString)
        val init = muxer.initSegment
        assertNotNull(init)
        init!!

        // First box must be 'ftyp', second box must be 'moov'
        val ftypSize = ByteBuffer.wrap(init, 0, 4).int
        assertEquals("ftyp", String(init, 4, 4, Charsets.US_ASCII))
        val moovSize = ByteBuffer.wrap(init, ftypSize, 4).int
        assertEquals("moov", String(init, ftypSize + 4, 4, Charsets.US_ASCII))
        assertEquals(init.size, ftypSize + moovSize)

        // Mux an IDR frame
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val seg = muxer.muxFrame(idr, 33_333L, true)
        assertNotNull(seg)
        seg!!

        val moofSize = ByteBuffer.wrap(seg, 0, 4).int
        assertEquals("moof", String(seg, 4, 4, Charsets.US_ASCII))
        val mdatSize = ByteBuffer.wrap(seg, moofSize, 4).int
        assertEquals("mdat", String(seg, moofSize + 4, 4, Charsets.US_ASCII))
        assertEquals(seg.size, moofSize + mdatSize)
        assertTrue(mdatSize == 8 + 4 + 4) // mdat header (8) + 4-byte AVCC len + 4-byte NAL

        // Check AVCC 4-byte length inside mdat
        val nalLen = ByteBuffer.wrap(seg, moofSize + 8, 4).int
        assertEquals(4, nalLen)
    }
}
