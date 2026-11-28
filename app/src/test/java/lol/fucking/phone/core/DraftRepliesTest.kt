package lol.fucking.phone.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A plain "no" to "Send it?" cancels the draft at once; a correction goes to the model to redraft. */
class DraftRepliesTest {
    @Test
    fun plainNoCancels() {
        listOf("No", "No.", "Nope", "nah", "No thanks", "Cancel it", "Cancel", "Never mind", "nevermind",
            "Don't send it", "Do not send that", "Forget it", "Stop").forEach {
            assertTrue("should cancel: $it", DraftReplies.isPlainNo(it))
        }
    }

    @Test
    fun correctionsAndYesesDont() {
        listOf("No, make it say ten", "No I want you to tell him he's a goofball", "Yes", "Yeah send it",
            "Send it", "No wait add lol", "Change it to tomorrow").forEach {
            assertFalse("should not cancel: $it", DraftReplies.isPlainNo(it))
        }
    }
}
