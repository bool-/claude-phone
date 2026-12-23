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

    @Test
    fun plainYesApproves() {
        listOf("Yes", "Yes.", "yeah", "Yep", "Yup!", "Yes please", "Yes, send it.", "Yeah send it", "Send it", "Send that",
            "OK", "Okay, go ahead", "Go ahead and send it", "Do it", "Confirm", "Sure", "Yes yes", "Um, yes", "O.K.",
            "Yes, thank you", "Sounds good, send it", "Send it now please").forEach {
            assertTrue("should approve: $it", DraftReplies.isPlainYes(it))
        }
    }

    @Test
    fun anythingElseIsNotAYes() {
        listOf("", "No", "Yes but make it ten", "Yeah no", "Yes, and tell him I'm late", "OK never mind", "Don't send it",
            "Do not send it", "What's the weather", "Yes send it to Sam instead", "Send it tomorrow", "Yesterday",
            "Okay so where were we", "Wait", "Is that right", "Sure is cold today", "Send Sam a text", "Call them").forEach {
            assertFalse("should not approve: $it", DraftReplies.isPlainYes(it))
        }
    }

    @Test
    fun theVerbHasToBeTheOneThatWasAsked() {
        assertTrue(DraftReplies.isPlainYes("Call them", listOf("call", "dial")))
        assertTrue(DraftReplies.isPlainYes("Yes, delete it", listOf("delete")))
        assertTrue(DraftReplies.isPlainYes("Open it", listOf("open")))
        // "Delete it" about a drafted text means the opposite of sending it.
        assertFalse(DraftReplies.isPlainYes("Delete it", listOf("send", "text")))
        assertFalse(DraftReplies.isPlainYes("Send it", listOf("delete")))
        assertTrue(DraftReplies.isPlainYes("Yes", emptyList()))
    }
}
