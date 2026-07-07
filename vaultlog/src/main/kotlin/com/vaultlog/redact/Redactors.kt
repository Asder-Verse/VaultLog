package com.vaultlog.redact

/**
 * Scrubs PII from a message before it is persisted or forwarded anywhere.
 * Redaction runs exactly once, in the pipeline, ahead of every sink.
 */
public fun interface Redactor {
    public fun redact(message: String): String
}

public object Redactors {

    private val EMAIL_RX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    /** Masks e-mail addresses, keeping the first character: j•••@masked */
    public val EMAIL: Redactor = Redactor { msg ->
        EMAIL_RX.replace(msg) { m -> m.value.first() + "•••@masked" }
    }

    private val PHONE_RX = Regex("""(?<!\d)\+?\d[\d\s-]{8,13}\d(?!\d)""")

    /** Masks 10–15 digit phone-like runs, keeping the last two digits. */
    public val PHONE: Redactor = Redactor { msg ->
        PHONE_RX.replace(msg) { m -> "•••" + m.value.takeLast(2) }
    }

    private val PAN_CANDIDATE_RX = Regex("""(?<!\d)(?:\d[ -]?){13,19}(?!\d)""")

    /**
     * Masks card PANs: 13–19 digit candidates are confirmed with a Luhn check
     * before masking to their last four digits, so order IDs and timestamps
     * that merely look numeric survive intact.
     */
    public val CARD_PAN: Redactor = Redactor { msg ->
        PAN_CANDIDATE_RX.replace(msg) { m ->
            val digits = m.value.filter(Char::isDigit)
            if (luhnValid(digits)) "••••" + digits.takeLast(4) else m.value
        }
    }

    internal fun luhnValid(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (alternate) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}
