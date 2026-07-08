package com.vaultlog

import com.vaultlog.core.SessionIds
import com.vaultlog.redact.Redactors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

public class VaultLogUnitTest {

    @Test
    public fun `session ids are time ordered`() {
        val earlier = SessionIds.new(nowMillis = 1_000_000_000_000)
        val later = SessionIds.new(nowMillis = 1_000_000_000_001)
        assertTrue(earlier < later)
        assertEquals(36, earlier.length)
        assertEquals('7', earlier[14]) // UUID version nibble
    }

    @Test
    public fun `luhn accepts valid pan and rejects invalid`() {
        assertTrue(Redactors.luhnValid("4111111111111111"))
        assertFalse(Redactors.luhnValid("4111111111111112"))
        assertFalse(Redactors.luhnValid("1234"))
    }

    @Test
    public fun `card pan redactor masks valid pans only`() {
        val redacted = Redactors.CARD_PAN.redact("pay with 4111 1111 1111 1111 order 1234567890123")
        assertTrue(redacted.contains("••••1111"))
        assertFalse(redacted.contains("4111 1111"))
        // 13-digit non-Luhn order id survives
        assertTrue(redacted.contains("1234567890123"))
    }

    @Test
    public fun `email redactor keeps first char`() {
        assertEquals(
            "contact j•••@masked now",
            Redactors.EMAIL.redact("contact john.doe@bank.com now"),
        )
    }

    @Test
    public fun `phone redactor masks keeping last two digits`() {
        val redacted = Redactors.PHONE.redact("call 9876543210 now")
        assertTrue(redacted.contains("•••10"))
        assertFalse(redacted.contains("9876543210"))
    }

    @Test
    public fun `phone redactor leaves short numbers untouched`() {
        // Too few digits to be a phone number — must survive intact.
        assertEquals("order 12345 placed", Redactors.PHONE.redact("order 12345 placed"))
    }

    @Test
    public fun `session ids are unique across many mints`() {
        val ids = (0 until 1_000).map { SessionIds.new() }.toSet()
        assertEquals(1_000, ids.size)
    }
}
