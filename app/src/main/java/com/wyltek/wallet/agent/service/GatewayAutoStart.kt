package com.wyltek.wallet.agent.service

/**
 * Whether opening the Vault should start the gateway by itself: a terminal is paired, the gateway is not
 * already running, and there is a LAN or tailnet address to serve on. Without an address (mobile data only)
 * the start could only fail and post a "no local network" notice on every app open.
 */
internal fun gatewayAutoStart(paired: Boolean, running: Boolean, hasBindAddress: Boolean): Boolean =
    paired && !running && hasBindAddress
