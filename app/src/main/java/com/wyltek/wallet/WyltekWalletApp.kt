package com.wyltek.wallet

import android.app.Application
import com.wyltek.wallet.agent.AgentGateway
import com.wyltek.wallet.feedback.SecureKeyValueBlobs
import com.wyltek.wallet.logo.DirLogoFiles
import com.wyltek.wallet.logo.LogoStore

class WyltekWalletApp : Application() {
    val agentGateway: AgentGateway by lazy { AgentGateway(this) }
    /**
     * The merchant logo published to the terminal: one instance for the app, shared by the logo screen and the
     * gateway. Lazy, and held here so the logo screen does not build the whole AgentGateway to reach it. First use
     * builds the encrypted store, so it should not be first touched on the main thread where that can be avoided.
     */
    val logoStore: LogoStore by lazy { LogoStore(DirLogoFiles(this), SecureKeyValueBlobs(this)) }
    override fun onCreate() { super.onCreate() }
}
