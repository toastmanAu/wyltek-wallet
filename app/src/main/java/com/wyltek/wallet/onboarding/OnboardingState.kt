package com.wyltek.wallet.onboarding

import com.wyltek.wallet.feedback.MerchantProfile
import com.wyltek.wallet.feedback.profileValid

enum class WizardStep { WELCOME, CREATE_WALLET, VERIFY_PHRASE, DETAILS, WIFI, PAIR, DONE }

/** [hasOtherAccounts] only selects the screen's explanation; it never changes the resolved step. */
data class WizardInputs(
    val hasEligibleAccount: Boolean,
    val hasOtherAccounts: Boolean,
    val pendingMnemonic: Boolean,
    val profile: MerchantProfile?,
    val paired: Boolean,
)

/** Wi-Fi is never persisted, so a resumed wizard asks for it again (not paired -> WIFI). */
fun resumeStep(i: WizardInputs): WizardStep = when {
    i.pendingMnemonic -> WizardStep.VERIFY_PHRASE
    !i.hasEligibleAccount -> WizardStep.CREATE_WALLET
    i.profile == null || !profileValid(i.profile) -> WizardStep.DETAILS
    !i.paired -> WizardStep.WIFI
    else -> WizardStep.DONE
}

fun shouldAutoStart(accountCount: Int, wizardDismissed: Boolean): Boolean = accountCount == 0 && !wizardDismissed
