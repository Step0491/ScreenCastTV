package com.screencast.tv

import org.junit.Assert.assertTrue
import org.junit.Test

class SdpTunerTest {

    @Test
    fun tuneSdpPrioritizesH264AndInjectsBitrateAndStereoOpus() {
        val sampleSdp = listOf(
            "v=0",
            "o=- 1 2 IN IP4 127.0.0.1",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 minptime=10;useinbandfec=1",
            "m=video 9 UDP/TLS/RTP/SAVPF 96 98 102",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:98 H264/90000",
            "a=fmtp:98 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
            "a=rtpmap:102 H264/90000",
            "a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640c1f"
        ).joinToString("\r\n")

        val tuned = WebRtcCaster.tuneSdp(sampleSdp, 4000)

        assertTrue(tuned.contains("m=video 9 UDP/TLS/RTP/SAVPF 98 102 96"))
        assertTrue(tuned.contains("x-google-max-bitrate=4000"))
        assertTrue(tuned.contains("x-google-start-bitrate=2000"))
        assertTrue(tuned.contains("stereo=1;sprop-stereo=1;maxaveragebitrate=128000"))
    }
}
