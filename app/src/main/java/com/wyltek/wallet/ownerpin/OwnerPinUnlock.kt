package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.ui.security.BiometricResult
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

const val OPIN_NO_LOCK_WARNING = "This phone has no screen lock. Anyone holding it can read this PIN."
const val OPIN_UNLOCK_FAILED = "Could not confirm it is you. Try again."
const val OPIN_LOCK_UNUSABLE = "This phone's screen lock could not be used. Try again."

/** What the screen may do after the unlock prompt. */
sealed interface PinReveal {
    data object Show : PinReveal
    data object ShowWithWarning : PinReveal
    /** [message] null: the user simply backed out. */
    data class Refuse(val message: String?) : PinReveal
}

/**
 * Showing or changing the PIN needs a successful biometric or screen-lock check. "Unavailable" is only acceptable
 * when the phone has no screen lock at all ([deviceSecure] false); with a lock it means the check could not run,
 * which is not a pass.
 */
fun decidePinReveal(result: BiometricResult, deviceSecure: Boolean): PinReveal = when (result) {
    BiometricResult.Success -> PinReveal.Show
    BiometricResult.Unavailable -> if (deviceSecure) PinReveal.Refuse(OPIN_LOCK_UNUSABLE) else PinReveal.ShowWithWarning
    BiometricResult.Cancelled -> PinReveal.Refuse(null)
    is BiometricResult.Error -> PinReveal.Refuse(OPIN_UNLOCK_FAILED)
}

private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** [status] null: not known yet. */
fun ownerPinStatusText(status: OwnerPinStatus?, zone: ZoneId = ZoneId.systemDefault()): String = when (status) {
    null -> "…"
    OwnerPinStatus.NotSet -> "Not set"
    OwnerPinStatus.Waiting -> "Waiting for terminal…"
    is OwnerPinStatus.OnTerminal -> "On the terminal since " + HH_MM.format(Instant.ofEpochSecond(status.sinceUnix).atZone(zone))
    OwnerPinStatus.NotOnTerminal -> "Not on a terminal"
}
