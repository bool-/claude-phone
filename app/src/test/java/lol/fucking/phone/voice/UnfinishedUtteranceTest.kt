package lol.fucking.phone.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cut-off check: requests cut off mid-sentence must wait for the rest; whole requests must not. */
class UnfinishedUtteranceTest {
    @Test
    fun cutOffRequestsFromTheLogWaitForTheRest() {
        listOf(
            "Turn off the fucking",
            "Remind me to",
            "No I said",
            "And",
            "I just need you to give me the",
            "Text Jamie that I want to",
            "Play the",
            "um",
            // Cut off mid-sentence on a helper verb or a bare number.
            "What time does",
            "The shopping list needs to be",
            "How do you change the battery on a 2012",
        ).forEach { assertTrue("should wait: $it", Utterance.looksUnfinished(it)) }
    }

    @Test
    fun wholeRequestsGoStraightThrough() {
        listOf(
            "What time is it?",
            "What's the weather like",
            "Read my latest texts",
            "Text Ray that I'll be there soon",
            "Play Mr Brightside",
            "Set a timer for 7 minutes",
            "Is Costco open right now",
            "Yes send that",
            "Thanks, that's all.",
            "What's it about",
            "Who is it for",
            "What should I do",
            "What happened in 2025",
            "Set an alarm for 8 A.M",
        ).forEach { assertFalse("should not wait: $it", Utterance.looksUnfinished(it)) }
    }
}
