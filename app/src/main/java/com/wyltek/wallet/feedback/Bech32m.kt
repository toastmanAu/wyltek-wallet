package com.wyltek.wallet.feedback

private const val CHARSET: String = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
private const val BECH32M_CONST: Int = 0x2bc830a3
private const val MAX_LEN: Int = 200
private val GEN: IntArray = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

private fun polymod(values: List<Int>): Int {
    var chk = 1
    for (v in values) {
        val top: Int = chk ushr 25
        chk = ((chk and 0x1ffffff) shl 5) xor v
        for (i in 0 until 5) if (((top ushr i) and 1) == 1) chk = chk xor GEN[i]
    }
    return chk
}

private fun hrpExpand(hrp: String): List<Int> =
    hrp.map { it.code shr 5 } + 0 + hrp.map { it.code and 31 }

/**
 * BIP-350 bech32m verifier (constant 0x2bc830a3), mirroring the Worker's bech32mValid: all lowercase,
 * 8..200 characters, last '1' separates the human-readable part, which must be one of [hrps].
 * Legacy bech32 (constant 1) is refused.
 */
fun bech32mValid(addr: String, hrps: List<String>): Boolean {
    if (addr.length < 8 || addr.length > MAX_LEN) return false
    if (addr != addr.lowercase()) return false
    val sep: Int = addr.lastIndexOf('1')
    if (sep < 1 || addr.length - sep - 1 < 6) return false
    val hrp: String = addr.substring(0, sep)
    if (hrp !in hrps) return false
    if (hrp.any { it.code < 33 || it.code > 126 }) return false
    val data: List<Int> = addr.substring(sep + 1).map { ch ->
        CHARSET.indexOf(ch).also { if (it < 0) return false }
    }
    return polymod(hrpExpand(hrp) + data) == BECH32M_CONST
}
