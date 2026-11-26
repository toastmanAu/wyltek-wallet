package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.ui.security.BiometricResult
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerPinUnlockTest {
    @Test fun success_shows_whetherOrNotThePhoneIsSecure() {
        assertEquals(PinReveal.Show, decidePinReveal(BiometricResult.Success, deviceSecure = true))
        assertEquals(PinReveal.Show, decidePinReveal(BiometricResult.Success, deviceSecure = false))
    }

    @Test fun unavailable_onAPhoneWithAScreenLock_refuses() {
        val d = decidePinReveal(BiometricResult.Unavailable, deviceSecure = true)
        assertTrue(d is PinReveal.Refuse)
        assertTrue((d as PinReveal.Refuse).message != null)
    }

    @Test fun unavailable_onAPhoneWithNoScreenLock_showsWithTheWarning() {
        assertEquals(PinReveal.ShowWithWarning, decidePinReveal(BiometricResult.Unavailable, deviceSecure = false))
        assertEquals(
            "This phone has no screen lock. Anyone holding it can read this PIN.",
            OPIN_NO_LOCK_WARNING
        )
    }

    @Test fun cancelAndError_refuse_andNeverShow_evenWithNoScreenLock() {
        for (secure in listOf(true, false)) {
            assertEquals(PinReveal.Refuse(null), decidePinReveal(BiometricResult.Cancelled, secure))
            assertTrue(decidePinReveal(BiometricResult.Error(7, "x"), secure) is PinReveal.Refuse)
        }
    }

    @Test fun statusWording() {
        val utc = ZoneOffset.UTC
        assertEquals("Not set", ownerPinStatusText(OwnerPinStatus.NotSet, utc))
        assertEquals("Waiting for terminal…", ownerPinStatusText(OwnerPinStatus.Waiting, utc))
        assertEquals("On the terminal since 01:02", ownerPinStatusText(OwnerPinStatus.OnTerminal(3_720), utc))
        assertEquals("Not on a terminal", ownerPinStatusText(OwnerPinStatus.NotOnTerminal, utc))
        assertEquals("…", ownerPinStatusText(null, utc))
    }
}
