package com.wyltek.wallet.agent

private const val SHANNONS_PER_CKB = 100_000_000L

/** Shown under the auto-approve field when it does not hold a positive whole number of CKB. */
const val AUTO_LIMIT_ERROR = "Enter an auto-approve limit above 0. Sends above it will ask you first."

/**
 * Parses the Agent screen's auto-approve limit (whole CKB) into shannons, or null when the
 * input is blank, not a whole number, 0 or less, or too large to hold in shannons.
 *
 * Null must never become 0: in the policy (rust-core/src/agent/policy.rs `decide`) an auto
 * limit of 0 means NO limit, so every send would go out without asking.
 */
fun parseAutoLimitCkb(input: String): Long? {
    val ckb = input.toLongOrNull() ?: return null
    if (ckb <= 0L || ckb > Long.MAX_VALUE / SHANNONS_PER_CKB) return null
    return ckb * SHANNONS_PER_CKB
}

/** True when the auto-approve field must stop minting: SEND_CKB is ticked and the limit is invalid. */
fun autoLimitBlocksMint(sendCkbTicked: Boolean, input: String): Boolean =
    sendCkbTicked && parseAutoLimitCkb(input) == null

/** Shown under the cumulative-cap field when it holds anything but a whole number of CKB (or blank). */
const val CUMULATIVE_ERROR = "Enter a whole number of CKB, or leave it blank for no limit."

/**
 * Parses the Agent screen's cumulative cap (whole CKB) into shannons. Blank means 0, which the
 * policy (rust-core/src/agent/policy.rs) reads as NO lifetime limit. A negative number, a
 * fraction, text or a value too large to hold in shannons gives null: the caller must refuse to
 * mint rather than let it wrap or turn into 0.
 */
fun parseCumulativeCkb(input: String): Long? {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return 0L
    val ckb = trimmed.toLongOrNull() ?: return null
    if (ckb < 0L || ckb > Long.MAX_VALUE / SHANNONS_PER_CKB) return null
    return ckb * SHANNONS_PER_CKB
}

/** True when the cumulative-cap field must stop minting: SEND_CKB is ticked (the cap only exists then) and it is invalid. */
fun cumulativeBlocksMint(sendCkbTicked: Boolean, input: String): Boolean =
    sendCkbTicked && parseCumulativeCkb(input) == null
