package fr.ywc.app

import org.junit.Assert.assertEquals
import org.junit.Test

class QrCodeTest {
    @Test
    fun boundaryRoundsUpToNextTenSecondMarkInSeconds() {
        assertEquals(1764686410L, QrCode.boundary(1764686400000))
        assertEquals(1764686410L, QrCode.boundary(1764686409999))
        assertEquals(1764686420L, QrCode.boundary(1764686410000))
    }

    @Test
    fun payloadMatchesReadmeFormula() {
        // Reference values computed independently with Python's hashlib.
        assertEquals(
            "12345-818252cfc1af7da16599333e4651ee590ed969e6db6a992416fda8bc7f56c573-arkose+",
            QrCode.payload("12345", "secrettoken", 1764686400000),
        )
        assertEquals(
            "12345-5850270a5de617055a628955be5b2634260a20c84f1813be0fc55556f7984832-arkose+",
            QrCode.payload("12345", "secrettoken", 1764686410000),
        )
    }

    @Test
    fun sha256IsLowercaseHex() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            QrCode.sha256Hex(""),
        )
    }
}
