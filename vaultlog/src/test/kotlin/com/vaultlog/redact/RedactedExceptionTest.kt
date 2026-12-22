package com.vaultlog.redact

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

public class RedactedExceptionTest {

    @Test
    public fun `clean exception is passed through unchanged`() {
        val original = IOException("timeout", IllegalStateException())
        assertSame(original, original.redactedWith(Redactors.EMAIL::redact))
    }

    @Test
    public fun `personal data is removed from the whole cause chain`() {
        val original = IOException("sync failed", IllegalStateException("no user john@bank.com"))
        val copy = original.redactedWith(Redactors.EMAIL::redact)
        val trace = copy.stackTraceToString()
        assertFalse(trace.contains("john@bank.com"))
        assertTrue(trace.contains("java.io.IOException: sync failed"))
        assertTrue(trace.contains("java.lang.IllegalStateException"))
        assertArrayEquals(original.stackTrace, copy.stackTrace)
    }

    @Test
    public fun `cyclic causes do not hang`() {
        val first = IOException("a@b.com")
        first.initCause(IllegalStateException("x", first))
        assertFalse(first.redactedWith(Redactors.EMAIL::redact).stackTraceToString().contains("a@b.com"))
    }
}
