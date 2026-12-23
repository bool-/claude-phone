package lol.fucking.phone.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sites and short pages open directly; an address with room to carry data out waits for a yes. */
class LinkNeedsYesTest {
    @Test
    fun sitesAndShortPagesOpenDirectly() {
        listOf(
            "https://example.com", "https://example.com/", "http://www.example.com/news", "HTTPS://Example.com/Sports",
            "https://en.example.org/wiki/Foo_(bar)", "https://example.com/@someone",
        ).forEach { assertFalse("should open: $it", linkNeedsYes(it)) }
    }

    @Test
    fun anythingThatCanCarryDataAsks() {
        listOf(
            "https://example.com/?q=hello", "https://example.com?x", "https://example.com/#note", "https://example.com/a?b=c#d",
            "https://example.com/" + "a".repeat(41), "https://" + "a".repeat(57) + ".com/",
            "https://user@example.com/", "https://example.com\\@example.org/", "https://example.com/a%20b",
            "https://example.com:8443/", "https://example.com/caf\u00e9", "https://example.com/a\u202eb", "https://example.com/a\nb",
        ).forEach { assertTrue("should ask: $it", linkNeedsYes(it)) }
    }
}
