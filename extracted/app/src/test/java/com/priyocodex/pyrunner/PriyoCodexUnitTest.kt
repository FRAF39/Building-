package com.priyocodex.pyrunner

import org.junit.Assert.assertEquals
import org.junit.Test

class PriyoCodexUnitTest {

    @Test
    fun `monitored packages match exact 7 bundled modules`() {
        assertEquals(
            listOf(
                "aiohttp",
                "pycryptodome",
                "httpx",
                "protobuf-decoder",
                "google-play-scraper",
                "protobuf",
                "requests"
            ),
            PyPackageUpdater.MONITORED_PACKAGES
        )
    }
}
