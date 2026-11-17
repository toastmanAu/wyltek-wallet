package com.wyltek.wallet.feedback

import androidx.compose.runtime.Composable

/** Debug variant: the hand-entry dialog is available. */
internal object FeedbackDebugHooks {
    const val ENABLED: Boolean = true

    @Composable
    fun Dialog(onDismiss: () -> Unit, onSaved: () -> Unit) = FeedbackDebugEntry(onDismiss, onSaved)
}
