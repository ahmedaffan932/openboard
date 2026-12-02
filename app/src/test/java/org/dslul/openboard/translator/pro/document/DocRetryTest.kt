package org.dslul.openboard.translator.pro.document

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/** Backoff schedule and which failures are retried. */
class DocRetryTest {

    @Test
    fun delays_doubleAndAreCapped() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 16_000L, 16_000L), (1..6).map { DocRetry.delayMs(it) })
    }

    @Test
    fun delays_respectRetryAfter_capped() {
        assertEquals(10_000L, DocRetry.delayMs(1, 10_000L))
        assertEquals(DocRetry.MAX_DELAY_MS, DocRetry.delayMs(1, 3_600_000L))
        assertEquals(8_000L, DocRetry.delayMs(3, 1_000L))              // never shorter than the backoff
        assertEquals(2_000L, DocRetry.delayMs(1, -5L))
    }

    @Test
    fun parseRetryAfter_seconds() {
        assertEquals(120_000L, DocRetry.parseRetryAfter("120"))
        assertEquals(0L, DocRetry.parseRetryAfter(" 0 "))
        assertNull(DocRetry.parseRetryAfter(null))
        assertNull(DocRetry.parseRetryAfter("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertNull(DocRetry.parseRetryAfter("-1"))
    }

    @Test
    fun retryable_rateLimitsServerErrorsAndNetworkErrors() {
        assertTrue(DocRetry.isRetryable(DocHttpException(429)))
        assertTrue(DocRetry.isRetryable(DocHttpException(408)))
        assertTrue(DocRetry.isRetryable(DocHttpException(500)))
        assertTrue(DocRetry.isRetryable(DocHttpException(503)))
        assertTrue(DocRetry.isRetryable(DocHttpException(302)))         // redirect to the "sorry" page
        assertTrue(DocRetry.isRetryable(SocketTimeoutException()))
        assertTrue(DocRetry.isRetryable(IOException("reset")))
        assertTrue(DocRetry.isRetryable(DocBadResponseException()))
        assertFalse(DocRetry.isRetryable(DocHttpException(400)))
        assertFalse(DocRetry.isRetryable(DocHttpException(403)))
        assertFalse(DocRetry.isRetryable(DocHttpException(404)))
        assertFalse(DocRetry.isRetryable(IllegalStateException()))
    }

    @Test
    fun httpException_messageHasNoBody() {
        assertEquals("HTTP 429", DocHttpException(429, 5_000L).message)
    }

    @Test
    fun run_retriesThenSucceeds() = runBlocking {
        val waits = ArrayList<Long>()
        var calls = 0
        val result = DocRetry.run({ waits += it }) {
            calls++
            if (calls < 3) throw DocHttpException(429)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, calls)
        assertEquals(listOf(2_000L, 4_000L), waits)
    }

    @Test
    fun run_givesUpAfterMaxAttempts_withTheLastError() = runBlocking {
        val waits = ArrayList<Long>()
        var calls = 0
        val last = DocHttpException(503)
        try {
            DocRetry.run({ waits += it }) {
                calls++
                throw if (calls == DocRetry.MAX_ATTEMPTS) last else SocketTimeoutException()
            }
            fail("expected a failure")
        } catch (e: IOException) {
            assertSame(last, e)
        }
        assertEquals(DocRetry.MAX_ATTEMPTS, calls)
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L), waits)
        assertTrue(waits.sum() <= DocRetry.MAX_TOTAL_WAIT_MS)
    }

    @Test
    fun run_totalWaitIsCapped() = runBlocking {
        val waits = ArrayList<Long>()
        try {
            DocRetry.run({ waits += it }) { throw DocHttpException(429, retryAfterMs = 60_000L) }
            fail("expected a failure")
        } catch (e: DocHttpException) {
            assertEquals(429, e.status)
        }
        assertEquals(DocRetry.MAX_TOTAL_WAIT_MS, waits.sum())
        waits.forEach { assertTrue(it <= DocRetry.MAX_DELAY_MS) }
    }

    @Test
    fun run_doesNotRetryClientErrors() = runBlocking {
        var calls = 0
        try {
            DocRetry.run({ fail("no wait expected") }) {
                calls++
                throw DocHttpException(400)
            }
            fail("expected a failure")
        } catch (e: DocHttpException) {
            assertEquals(400, e.status)
        }
        assertEquals(1, calls)
    }

    @Test
    fun run_neverRetriesCancellation() = runBlocking {
        var calls = 0
        try {
            DocRetry.run({ fail("no wait expected") }) {
                calls++
                throw CancellationException("stop")
            }
            fail("expected cancellation")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
        assertEquals(1, calls)
    }
}
