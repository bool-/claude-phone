package lol.fucking.phone.core

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Nothing that waits for a yes goes ahead without one, and a yes covers only what was last asked about. */
class ApprovalsTest {
    private var now = 1_000_000L

    @Before
    fun setUp() {
        Approvals.clear()
        Approvals.clock = { now }
    }

    @After
    fun tearDown() {
        Approvals.clear()
        Approvals.clock = System::currentTimeMillis
    }

    private fun draft(body: String = "running late") = PendingTexts.draft("5550100123", "Sam", "Sam, mobile", body)
    private fun sendable(body: String = "running late") = PendingTexts.takeApproved("5550100123", body)

    @Test
    fun aDraftIsNotSentInTheTurnThatMadeIt() {
        draft()
        assertNull(sendable())
        assertTrue("still waiting", PendingTexts.isWaiting("5550100123", "running late"))
    }

    @Test
    fun aPlainYesSendsItOnce() {
        draft()
        Approvals.heard("Yes, send it.")
        assertEquals("running late", sendable()?.body)
        assertNull("one yes, one send", sendable())
    }

    @Test
    fun anyOtherUtteranceDropsIt() {
        listOf("What's the weather?", "No", "Yes but make it ten", "Hmm").forEach { said ->
            draft()
            Approvals.heard(said)
            assertNull("dropped by: $said", Approvals.current())
            Approvals.heard("Yes")
            assertNull("a later yes must not revive it after: $said", sendable())
        }
    }

    @Test
    fun aYesCoversOnlyExactlyWhatWasShown() {
        draft()
        Approvals.heard("Yes")
        assertNull(sendable("something else"))
        assertNull(PendingTexts.takeApproved("5550100199", "running late"))
        assertNotNull(sendable())
    }

    @Test
    fun aNewRequestReplacesTheOldOne() {
        draft()
        PendingPhotos.draft("5550100123", "Sam", "Sam", "content://photo/1")
        Approvals.heard("Yes")
        assertNull("the older draft isn't covered by this yes", sendable())
        assertNotNull(PendingPhotos.takeApproved("5550100123", "content://photo/1"))
    }

    @Test
    fun changingItAfterTheYesNeedsAnotherYes() {
        draft()
        Approvals.heard("Yes")
        draft("something worse")
        assertNull(sendable("something worse"))
        assertNull(sendable())
    }

    @Test
    fun itExpires() {
        draft()
        now += 120_000
        Approvals.heard("Yes")
        assertNull(sendable())
        draft()
        Approvals.heard("Yes")
        now += 120_000
        assertNull("an old yes expires too", sendable())
    }

    @Test
    fun aTapNeedsNoSpokenYesAndWorksOnce() {
        draft()
        assertNull("another card's button", PendingTexts.takeTapped("Alex", "running late"))
        assertEquals("5550100123", PendingTexts.takeTapped("Sam", "running late")?.number)
        assertNull(PendingTexts.takeTapped("Sam", "running late"))
    }

    @Test
    fun heldActionsFollowTheSameRules() = runBlocking {
        var ran = 0
        fun hold() = PendingActions.hold("call 5550100123", listOf("call")) { ran++; ToolResult("Calling.") }
        hold()
        assertNull(PendingActions.takeApproved("call 5550100123"))
        Approvals.heard("Send it") // answers a different question
        assertNull(PendingActions.takeApproved("call 5550100123"))
        hold()
        Approvals.heard("Call them")
        assertNull(PendingActions.takeApproved("call 5550100199"))
        PendingActions.takeApproved("call 5550100123")!!.run()
        assertNull(PendingActions.takeApproved("call 5550100123"))
        hold()
        PendingActions.takeTapped("call 5550100123")!!.run()
        assertEquals(2, ran)
        assertFalse(Approvals.current() != null)
    }
}
