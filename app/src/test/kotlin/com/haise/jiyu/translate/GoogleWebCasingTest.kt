package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Versálkový manga lettering zhoršuje kvalitu GT výrazně (změřeno: "60 TISKOVÝCH MĚSÍCŮ!"
 * místo "tisíc") - proto [GoogleWebTranslateClient.normalizeCasing]. Testuje se přes
 * volání internal metody na instanci s holým OkHttp klientem (síť se v testu nevolá).
 */
class GoogleWebCasingTest {

    private val client = GoogleWebTranslateClient(okhttp3.OkHttpClient())

    @Test
    fun `all-caps manga lettering lowercases for quality`() {
        assertEquals(
            "'s 60 grand a month!",
            client.normalizeCasing("'S 60 GRAND A MONTH!"),
        )
    }

    @Test
    fun `mixed case text stays untouched`() {
        assertEquals("Pochita, wait!", client.normalizeCasing("Pochita, wait!"))
    }

    @Test
    fun `short texts stay untouched`() {
        assertEquals("OK", client.normalizeCasing("OK"))
    }

    @Test
    fun `mostly lowercase stays untouched`() {
        assertEquals("HIS name is DENJI", client.normalizeCasing("HIS name is DENJI"))
    }
}
