package com.wyltek.wallet.onboarding

import com.wyltek.wallet.feedback.MerchantProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class OnboardingStateTest {
    private val addr = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"
    private val valid = MerchantProfile("Jane", "Jane Cafe", "Nairobi", addr)
    private val invalid = valid.copy(name = "")

    private fun inputs(
        eligible: Boolean = true,
        other: Boolean = false,
        pending: Boolean = false,
        profile: MerchantProfile? = valid,
        paired: Boolean = true,
    ) = WizardInputs(eligible, other, pending, profile, paired)

    @Test fun pendingMnemonicResumesVerify() =
        assertEquals(WizardStep.VERIFY_PHRASE, resumeStep(inputs(pending = true, eligible = false, profile = null, paired = false)))

    @Test fun noEligibleAccountCreatesWallet() =
        assertEquals(WizardStep.CREATE_WALLET, resumeStep(inputs(eligible = false)))

    @Test fun nullProfileGoesToDetails() =
        assertEquals(WizardStep.DETAILS, resumeStep(inputs(profile = null)))

    @Test fun invalidProfileGoesToDetails() =
        assertEquals(WizardStep.DETAILS, resumeStep(inputs(profile = invalid)))

    @Test fun notPairedGoesToWifi() =
        assertEquals(WizardStep.WIFI, resumeStep(inputs(paired = false)))

    @Test fun everythingDoneIsDone() =
        assertEquals(WizardStep.DONE, resumeStep(inputs()))

    @Test fun pendingBeatsEligibleAccountAndProfile() =
        assertEquals(WizardStep.VERIFY_PHRASE, resumeStep(inputs(pending = true)))

    @Test fun noEligibleBeatsNullProfileAndUnpaired() =
        assertEquals(WizardStep.CREATE_WALLET, resumeStep(inputs(eligible = false, profile = null, paired = false)))

    @Test fun noEligibleBeatsInvalidProfile() =
        assertEquals(WizardStep.CREATE_WALLET, resumeStep(inputs(eligible = false, profile = invalid, paired = true)))

    @Test fun noEligibleBeatsNotPaired() =
        assertEquals(WizardStep.CREATE_WALLET, resumeStep(inputs(eligible = false, profile = valid, paired = false)))

    @Test fun pendingBeatsNullProfile() =
        assertEquals(WizardStep.VERIFY_PHRASE, resumeStep(inputs(pending = true, profile = null, paired = true)))

    @Test fun pendingBeatsNotPaired() =
        assertEquals(WizardStep.VERIFY_PHRASE, resumeStep(inputs(pending = true, profile = valid, paired = false)))

    @Test fun pendingBeatsNoEligibleNoProfileUnpaired() =
        assertEquals(WizardStep.VERIFY_PHRASE, resumeStep(inputs(pending = true, eligible = false, profile = null, paired = false)))

    @Test fun exhaustiveTableMatchesRule() {
        for (pending in listOf(true, false)) for (eligible in listOf(true, false))
            for (profile in listOf(null, invalid, valid)) for (paired in listOf(true, false)) for (other in listOf(true, false)) {
                val profileOk = profile == valid
                val expected = when {
                    pending -> WizardStep.VERIFY_PHRASE
                    !eligible -> WizardStep.CREATE_WALLET
                    !profileOk -> WizardStep.DETAILS
                    !paired -> WizardStep.WIFI
                    else -> WizardStep.DONE
                }
                assertEquals(
                    "pending=$pending eligible=$eligible profile=${profile?.name} paired=$paired other=$other",
                    expected,
                    resumeStep(WizardInputs(eligible, other, pending, profile, paired)),
                )
            }
    }

    @Test fun noProfileBeatsNotPaired() =
        assertEquals(WizardStep.DETAILS, resumeStep(inputs(profile = null, paired = false)))

    @Test fun otherAccountsDoNotChangeStep() {
        for (eligible in listOf(true, false)) for (profile in listOf(null, invalid, valid)) for (paired in listOf(true, false)) for (pending in listOf(true, false)) {
            assertEquals(
                resumeStep(inputs(eligible, false, pending, profile, paired)),
                resumeStep(inputs(eligible, true, pending, profile, paired)),
            )
        }
        assertEquals(WizardStep.CREATE_WALLET, resumeStep(inputs(eligible = false, other = true)))
    }

    @Test fun autoStartOnlyForZeroAccountsNotDismissed() {
        assertEquals(true, shouldAutoStart(0, false, setupInProgress = false, hasTerminalLink = false))
        assertEquals(false, shouldAutoStart(0, true, setupInProgress = false, hasTerminalLink = false))
        assertEquals(false, shouldAutoStart(1, false, setupInProgress = false, hasTerminalLink = false))
    }

    @Test fun autoStartResumesASetupLeftUnfinished() {
        // The wizard created the shop wallet, then the app was closed before a terminal said hello.
        assertEquals(true, shouldAutoStart(1, false, setupInProgress = true, hasTerminalLink = false))
        assertEquals(true, shouldAutoStart(3, false, setupInProgress = true, hasTerminalLink = false))
        // A terminal is linked: nothing to finish.
        assertEquals(false, shouldAutoStart(1, false, setupInProgress = true, hasTerminalLink = true))
        // An earlier "Just the wallet" does not hide a setup the merchant started again later.
        assertEquals(true, shouldAutoStart(1, true, setupInProgress = true, hasTerminalLink = false))
        assertEquals(false, shouldAutoStart(1, false, setupInProgress = false, hasTerminalLink = false))
    }

    @Test fun pairedWithoutAPinGoesToThePinStep() =
        assertEquals(WizardStep.OWNER_PIN, resumeStep(WizardInputs(true, false, false, valid, paired = true, hasOwnerPin = false)))

    @Test fun notPairedStillAsksForWifiFirst() =
        assertEquals(WizardStep.WIFI, resumeStep(WizardInputs(true, false, false, valid, paired = false, hasOwnerPin = false)))
}
