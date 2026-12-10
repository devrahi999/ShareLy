package com.sharely.share.p2p

import java.security.SecureRandom

internal object P2pOtp {
    private val random = SecureRandom()

    fun generate(): String = (100_000 + random.nextInt(900_000)).toString()

    fun isValid(code: String) = code.length == 6 && code[0] in '1'..'9' && code.all { it in '0'..'9' }

    /** Accept a copied OTP, the grouped display, or the first line of a ShareLy invite. */
    fun fromClipboard(text: CharSequence?): String? {
        if (text == null || text.length !in 1..1_024) return null
        return text.trim().lineSequence().first().filterNot(Char::isWhitespace).toString().takeIf(::isValid)
    }

    fun remainingSeconds(millis: Long?) = millis?.let { ((it + 999) / 1000).toInt() }
}
