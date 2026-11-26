package com.wyltek.wallet.ui.security

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * While composed: FLAG_SECURE, so screenshots and the recent-apps thumbnail cannot capture the screen. Used by every
 * screen that can put a secret on display: the wizard's Wi-Fi step (its Show toggle displays the password) and the
 * Terminal PIN screen (the shown PIN). Cleared when it leaves unless the window already had it.
 */
@Composable
fun SecureWindowEffect() {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(activity) {
        val window = activity.window
        val hadSecure = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!hadSecure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}

