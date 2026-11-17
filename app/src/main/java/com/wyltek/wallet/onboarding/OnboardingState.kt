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

/**
 * Whether the wizard opens on its own at launch: on a phone with no wallet unless "Just the wallet" was chosen, and
 * also when the wizard created a shop wallet whose setup was never finished ([setupInProgress]) and no terminal is
 * linked yet. A setup in progress was started after any earlier "Just the wallet", which clears the flag.
 */
fun shouldAutoStart(accountCount: Int, wizardDismissed: Boolean, setupInProgress: Boolean, hasTerminalLink: Boolean): Boolean =
    (accountCount == 0 && !wizardDismissed) || (setupInProgress && !hasTerminalLink)
