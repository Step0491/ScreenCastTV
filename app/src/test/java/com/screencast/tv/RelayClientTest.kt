package com.screencast.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class RelayClientTest {

    @Test
    fun buildWsAndViewerUrlsNormalizeSchemes() {
        assertEquals(
            "wss://screencasttv.onrender.com/ws?room=4821&role=host",
            RelayClient.buildWsUri("https://screencasttv.onrender.com/", "4821").toString()
        )
        assertEquals(
            "https://screencasttv.onrender.com/?room=4821",
            RelayClient.buildViewerUrl("https://screencasttv.onrender.com/", "4821")
        )
    }
}
