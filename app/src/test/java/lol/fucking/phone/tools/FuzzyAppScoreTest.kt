package lol.fucking.phone.tools

import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzyAppScoreTest {
    private fun matches(query: String, label: String) = Fuzzy.appScore(query, label) >= Fuzzy.MIN_SCORE

    @Test fun googlePrefixDropped() {
        assertTrue(matches("Google Drive", "Drive"))
        assertTrue(matches("google photos", "Photos"))
    }

    @Test fun articlesAndAppSuffix() {
        assertTrue(matches("the Instagram app", "Instagram"))
    }

    @Test fun plainNamesStillMatch() {
        assertTrue(matches("Instagram", "Instagram"))
        assertTrue(matches("whats app", "WhatsApp"))
    }

    @Test fun unrelatedDoesNotMatch() {
        assertTrue(!matches("Google Drive", "Instagram"))
        assertTrue(!matches("Spotify", "Drive"))
    }
}
