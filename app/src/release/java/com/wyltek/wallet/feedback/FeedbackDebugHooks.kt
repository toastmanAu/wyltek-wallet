package com.wyltek.wallet.feedback

import androidx.compose.runtime.Composable

/** Release variant: no hand-entry path exists. */
internal object FeedbackDebugHooks {
    const val ENABLED: Boolean = false

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun Dialog(onDismiss: () -> Unit, onSaved: () -> Unit) = Unit
}
