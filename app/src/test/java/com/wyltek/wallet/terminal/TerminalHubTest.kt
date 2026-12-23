package com.wyltek.wallet.terminal

import com.wyltek.wallet.feedback.SubmissionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.wyltek.wallet.logo.LogoStatus
import com.wyltek.wallet.ownerpin.OwnerPinStatus
import org.junit.Test
import java.time.ZoneOffset

class TerminalHubTest {
    private val now = 1_800_000_000L
    private fun headline(
        paired: Boolean = true, running: Boolean = true, lan: Boolean = true, last: Long? = null, reach: Reach = Reach.UNKNOWN,
    ) = hubHeadline(paired, running, lan, last, now, reach)

    @Test fun aTerminalGoneFromTheWifiIsNotRespondingAtOnce() {
        val h = headline(last = now - 20, reach = Reach.UNREACHABLE)
        assertEquals("Terminal not responding", h.title)
        assertEquals(HubTone.PROBLEM, h.tone)
        assertTrue(h.detail, h.detail.startsWith("It has gone from the Wi-Fi. Last heard from it 20 seconds ago."))
    }

    @Test fun aCheckInJustNowOutranksAFailedLook() {
        assertEquals(HubTone.GOOD, headline(last = now - TERMINAL_JUST_HEARD_SECONDS, reach = Reach.UNREACHABLE).tone)
        assertEquals(HubTone.PROBLEM, headline(last = now - TERMINAL_JUST_HEARD_SECONDS - 1, reach = Reach.UNREACHABLE).tone)
    }

    @Test fun aSilentTerminalStillOnTheWifiIsConnectedThroughASale() {
        val h = headline(last = now - 200, reach = Reach.REACHABLE)
        assertEquals("Terminal connected", h.title)
        assertTrue(h.detail, h.detail.contains("pause during a sale"))
        assertEquals(HubTone.GOOD, headline(last = now - TERMINAL_SILENT_SECONDS, reach = Reach.REACHABLE).tone)
    }

    @Test fun onTheWifiButSilentTooLongPointsAtPairing() {
        val h = headline(last = now - TERMINAL_SILENT_SECONDS - 1, reach = Reach.REACHABLE)
        assertEquals("Terminal is on, but not checking in", h.title)
        assertEquals(HubTone.WAITING, h.tone)
        assertTrue(h.detail, h.detail.contains("Set-up"))
    }

    @Test fun aLookThatNeverWorkedRaisesNoAlarm() {
        var t = ProbeTrack()
        repeat(5) { t = t.next("192.168.1.9", ok = false) }
        assertEquals(Reach.UNKNOWN, t.reach())
    }

    @Test fun goneNeedsTwoMissesAfterAnAnswer() {
        var t = ProbeTrack().next("192.168.1.9", ok = true)
        assertEquals(Reach.REACHABLE, t.reach())
        t = t.next("192.168.1.9", ok = false)
        assertEquals(Reach.REACHABLE, t.reach())
        t = t.next("192.168.1.9", ok = false)
        assertEquals(Reach.UNREACHABLE, t.reach())
        assertEquals(Reach.REACHABLE, t.next("192.168.1.9", ok = true).reach())
    }

    @Test fun aNewAddressStartsTheRunAgain() {
        var t = ProbeTrack().next("192.168.1.9", ok = true).next("192.168.1.9", ok = false)
        t = t.next("192.168.1.20", ok = false)
        assertEquals(Reach.UNKNOWN, t.reach())
        assertEquals(Reach.UNKNOWN, t.next(null, ok = false).reach())
    }

    @Test fun onlyPrivateIpv4DigitsAreLookedFor() {
        assertEquals(listOf<Byte>(192.toByte(), 168.toByte(), 68, 20), probeTarget("192.168.68.20")!!.toList())
        assertTrue(probeTarget("10.0.0.5") != null)
        assertTrue(probeTarget("172.16.0.1") != null && probeTarget("172.31.255.255") != null)
        for (bad in listOf(null, "", "8.8.8.8", "172.32.0.1", "100.64.0.1", "192.168.1", "192.168.1.256", "192.168.1.1.1",
            "example.com", "192.168.1.a", "fe80::1", "0192.168.1.1", "192.168.-1.1", " 192.168.1.1")) {
            assertEquals(bad, null, probeTarget(bad))
        }
    }

    @Test fun contactRemembersWhereTheNewestCheckInCameFrom() {
        val c = TerminalContactClock()
        c.heard(100, "192.168.1.9", "tid-A"); c.heard(98, "192.168.1.50", "tid-A")
        assertEquals("192.168.1.9", c.sighting.value?.ip)
        c.heard(130, "192.168.1.12", "tid-A")
        assertEquals("192.168.1.12", c.sighting.value?.ip)
    }

    @Test fun noTerminalSaysSoWhateverElseIsTrue() {
        val h = headline(paired = false, running = false, lan = false, last = now)
        assertEquals("No terminal set up", h.title)
        assertEquals(HubTone.NONE, h.tone)
    }

    @Test fun aPhoneOffWifiIsNamedBeforeAnythingAboutTheTerminal() {
        val h = headline(lan = false, last = now)
        assertEquals("This phone is not on Wi-Fi", h.title)
        assertEquals(HubTone.PROBLEM, h.tone)
    }

    @Test fun aLinkThatIsNotRunningYetIsStarting() {
        val h = headline(running = false, last = now)
        assertEquals("Starting the terminal link…", h.title)
        assertEquals(HubTone.WAITING, h.tone)
    }

    @Test fun aRecentCheckInIsConnected() {
        val h = headline(last = now - 12)
        assertEquals("Terminal connected", h.title)
        assertEquals("Last heard from it 12 seconds ago.", h.detail)
        assertEquals(HubTone.GOOD, h.tone)
    }

    @Test fun connectedLastsExactlyToTheFreshLimit() {
        assertEquals(HubTone.GOOD, headline(last = now - TERMINAL_FRESH_SECONDS).tone)
        assertEquals(HubTone.PROBLEM, headline(last = now - TERMINAL_FRESH_SECONDS - 1).tone)
    }

    @Test fun aStaleCheckInSaysHowLongAndWhatToCheck() {
        val h = headline(last = now - 600)
        assertEquals("Terminal not responding", h.title)
        assertTrue(h.detail, h.detail.startsWith("Last heard from it 10 minutes ago."))
        assertTrue(h.detail, h.detail.contains("same Wi-Fi"))
    }

    @Test fun aCheckInFromTheFutureIsNotTrusted() {
        // A clock that stepped back must not read as "connected -5 seconds ago".
        assertEquals(HubTone.WAITING, headline(last = now + 5).tone)
    }

    @Test fun nothingHeardYetIsWaitingNotAFault() {
        val h = headline(last = null)
        assertEquals("Looking for the terminal…", h.title)
        assertEquals(HubTone.WAITING, h.tone)
    }

    @Test fun agoReadsInWholeUnits() {
        assertEquals("just now", agoText(0))
        assertEquals("just now", agoText(4))
        assertEquals("5 seconds ago", agoText(5))
        assertEquals("1 minute ago", agoText(60))
        assertEquals("1 minute ago", agoText(119))
        assertEquals("59 minutes ago", agoText(3599))
        assertEquals("1 hour ago", agoText(3600))
        assertEquals("5 hours ago", agoText(5 * 3600 + 10))
    }

    @Test fun feedbackRowSaysWhenItWasSent() {
        assertEquals("Not sent yet. Tell the team how the terminal worked for you", feedbackRowText(null, ZoneOffset.UTC))
        val rec = SubmissionRecord("s1", submittedAt = 1_797_292_800L, terminalId = "t_1") // 2026-12-15 00:00 UTC
        assertEquals("Sent on 15 Dec 2026. You can send it again", feedbackRowText(rec, ZoneOffset.UTC))
    }

    @Test fun setupRowDependsOnPairing() {
        assertEquals("Pair your terminal with one code", setupRowText(paired = false))
        assertEquals("Change its Wi-Fi or shop details, or pair it again", setupRowText(paired = true))
    }

    @Test fun contactKeepsOnlyTheLatestTime() {
        val c = TerminalContactClock()
        assertEquals(null, c.sighting.value)
        // Two check-ins answered out of order, a moment apart: the later time stays.
        c.heard(100, null, "tid-A"); c.heard(100 - CONTACT_REORDER_SECONDS, null, "tid-A")
        assertEquals(100L, c.sighting.value?.unix)
        c.heard(130, null, "tid-A")
        assertEquals(130L, c.sighting.value?.unix)
    }

    // ── What "waiting for the terminal" means on the PIN and logo screens ──

    @Test fun waitingWithNoTerminalPairedPointsToSetUp() {
        assertEquals(TERMINAL_NOT_PAIRED, waitingForTerminalText(paired = false, hasLan = true, tone = HubTone.NONE))
        assertTrue(TERMINAL_NOT_PAIRED.contains("Set-up"))
    }

    @Test fun waitingWhileThePhoneIsOffWifiSaysSo() {
        val t = waitingForTerminalText(paired = true, hasLan = false, tone = HubTone.PROBLEM)
        assertTrue(t, t.contains("This phone is not on Wi-Fi"))
    }

    @Test fun waitingForAConnectedTerminalSaysWhenItCollects() {
        val t = waitingForTerminalText(paired = true, hasLan = true, tone = HubTone.GOOD)
        assertTrue(t, t.contains("about a minute"))
        assertTrue(t, t.contains("home screen"))
        assertTrue(t, t.contains("not during a sale"))
    }

    @Test fun waitingForATerminalThatIsOffSaysItWillCollectLater() {
        val t = waitingForTerminalText(paired = true, hasLan = true, tone = HubTone.PROBLEM)
        assertTrue(t, t.contains("off or not on the Wi-Fi"))
        assertTrue(t, t.contains("when it is back"))
    }

    @Test fun waitingWithNothingKnownStaysGeneral() {
        val t = waitingForTerminalText(paired = true, hasLan = true, tone = HubTone.WAITING)
        assertTrue(t, t.contains("next time it checks in"))
    }

    @Test fun aWaitingPinSaysTheOldOneStillWorks() {
        val line = pinStatusLine(OwnerPinStatus.Waiting, "WAIT.")
        assertEquals("WAIT. $PIN_OLD_STILL_WORKS", line)
        assertTrue(PIN_OLD_STILL_WORKS.contains("PIN it had"))
    }

    @Test fun aPinWithNoTerminalPointsToSetUp() {
        assertEquals(TERMINAL_NOT_PAIRED, pinStatusLine(OwnerPinStatus.NotOnTerminal, "WAIT."))
    }

    @Test fun otherPinStatesKeepTheirText() {
        assertEquals("Not set", pinStatusLine(OwnerPinStatus.NotSet, "WAIT."))
        assertEquals("…", pinStatusLine(null, "WAIT."))
        assertEquals(
            "On the terminal since 00:00",
            pinStatusLine(OwnerPinStatus.OnTerminal(0), "WAIT.", ZoneOffset.UTC),
        )
    }

    @Test fun aWaitingLogoUsesTheWaitingText() {
        assertEquals("WAIT.", logoStatusLine(LogoStatus.Waiting, nothingPublished = false, waiting = "WAIT."))
    }

    @Test fun otherLogoStatesKeepTheirText() {
        assertEquals("Not sent", logoStatusLine(LogoStatus.NotSent, nothingPublished = true, waiting = "WAIT."))
        assertEquals(
            "Removed from the terminal at 00:00",
            logoStatusLine(LogoStatus.OnTerminal(0), nothingPublished = true, waiting = "WAIT.", zone = ZoneOffset.UTC),
        )
    }

    // ── Review fixes: clock steps, re-pairing, restart, removal ──

    @Test fun aPhoneClockSetBackDoesNotFreezeTheContactTime() {
        // Older by more than a reordering can explain: the phone's clock was corrected, so the new reading wins.
        val c = TerminalContactClock()
        c.heard(10_000, "192.168.1.9", "tid-A")
        c.heard(10_000 - CONTACT_REORDER_SECONDS - 1, "192.168.1.12", "tid-A")
        assertEquals(10_000 - CONTACT_REORDER_SECONDS - 1, c.sighting.value?.unix)
        assertEquals("192.168.1.12", c.sighting.value?.ip)
    }

    @Test fun aNewlyPairedTerminalReplacesTheOldOnesContact() {
        val c = TerminalContactClock()
        c.heard(200, "192.168.1.9", "tid-A")
        c.heard(199, "192.168.1.12", "tid-B")
        assertEquals(TerminalSighting(199, "192.168.1.12", "tid-B"), c.sighting.value)
    }

    @Test fun contactOfAnEarlierPairingIsNotThisTerminals() {
        val c = TerminalContactClock()
        c.heard(200, "192.168.1.9", "tid-A")
        assertEquals(200L, c.contactFor("tid-A")?.unix)
        assertNull(c.contactFor("tid-B"))
        assertNull(c.contactFor(null))
    }

    @Test fun forgettingClearsTheContact() {
        val c = TerminalContactClock()
        c.heard(200, "192.168.1.9", "tid-A")
        c.forget()
        assertNull(c.sighting.value)
    }

    @Test fun noCheckInWellAfterTheLinkCameUpIsAProblem() {
        val h = hubHeadline(true, true, true, null, now, linkUpSeconds = TERMINAL_NO_SHOW_SECONDS)
        assertEquals("Terminal not responding", h.title)
        assertEquals(HubTone.PROBLEM, h.tone)
        assertTrue(h.detail, h.detail.startsWith("No check-in since this app started."))
    }

    @Test fun noCheckInSoonAfterTheLinkCameUpIsStillLooking() {
        val h = hubHeadline(true, true, true, null, now, linkUpSeconds = TERMINAL_NO_SHOW_SECONDS - 1)
        assertEquals("Looking for the terminal…", h.title)
        assertEquals(120L, TERMINAL_NO_SHOW_SECONDS)
    }

    @Test fun aLogoBeingRemovedIsNotCalledNotSent() {
        assertEquals("Not sent. Put your logo on the terminal's screen and receipts", logoRowText(LogoStatus.NotSent, published = false))
        assertEquals("Removing it from the terminal…", logoRowText(LogoStatus.Waiting, published = false))
        assertEquals("Waiting for terminal…", logoRowText(LogoStatus.Waiting, published = true))
    }

    @Test fun onlyPlainDigitsMakeAnAddress() {
        assertNull(probeTarget("١٠.٠.٠.١"))
    }

    @Test fun aCheckInJustAfterTheLastReadIsJustNow() {
        assertEquals(1_005L, headlineClock(1_000, 1_005))
        assertEquals(1_000L + CONTACT_TICK_SLACK_SECONDS, headlineClock(1_000, 1_000 + CONTACT_TICK_SLACK_SECONDS))
    }

    @Test fun aCheckInFarAheadOfThePhonesClockIsNotCalledJustNow() {
        // The phone's clock was set back an hour and the terminal is off: its old check-in must not read as "connected".
        val clock = headlineClock(1_000, 4_600)
        assertEquals(1_000L, clock)
        assertEquals(HubTone.WAITING, hubHeadline(true, true, true, 4_600, clock).tone)
        assertEquals(1_000L, headlineClock(1_000, null))
        assertEquals(1_000L, headlineClock(1_000, 900))
    }
}
