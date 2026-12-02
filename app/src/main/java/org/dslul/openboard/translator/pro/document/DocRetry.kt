package org.dslul.openboard.translator.pro.document

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/**
 * An HTTP status other than 2xx. It carries no response text: an error page may echo the document, and
 * exception messages can end up in logs and crash reports.
 */
internal class DocHttpException(val status: Int, val retryAfterMs: Long? = null) : IOException("HTTP $status")

/** A 2xx answer that is not gtx JSON (e.g. a captcha page). */
internal class DocBadResponseException : IOException("Unexpected translation response")

/**
 * When to try a request again. The free endpoint answers a burst of requests with HTTP 429 for a while, so
 * a failed request waits and retries with growing pauses (2, 4, 8, 16 s) instead of failing the whole
 * document at once; the total wait is capped so the user is not left waiting for minutes.
 */
internal object DocRetry {

    /** Tries per request, the first one included. */
    const val MAX_ATTEMPTS = 5
    const val FIRST_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 16_000L

    /** Most time one request spends waiting between its tries. */
    const val MAX_TOTAL_WAIT_MS = 40_000L

    /**
     * Rate limits (429, or a 3xx to Google's "sorry" page), server errors, timeouts and other network
     * errors can pass. Other 4xx answers fail the same way again.
     */
    fun isRetryable(e: Throwable): Boolean = when (e) {
        is DocHttpException -> e.status == 408 || e.status == 429 || e.status in 300..399 || e.status in 500..599
        is IOException -> true
        else -> false
    }

    /**
     * Wait before retry number [retry] (1 = the second try): doubling from [FIRST_DELAY_MS], at most
     * [MAX_DELAY_MS], and at least what the server asked for in Retry-After (also capped).
     */
    fun delayMs(retry: Int, retryAfterMs: Long? = null): Long {
        val exponential = (FIRST_DELAY_MS shl (retry - 1).coerceIn(0, 20)).coerceAtMost(MAX_DELAY_MS)
        val asked = (retryAfterMs ?: 0L).coerceIn(0L, MAX_DELAY_MS)
        return maxOf(exponential, asked)
    }

    /** A Retry-After header in seconds, as milliseconds. The rare HTTP-date form is ignored. */
    fun parseRetryAfter(header: String?): Long? =
        header?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.let { it * 1_000L }

    /**
     * Runs [block], retrying retryable failures as described above; throws the last failure when no try
     * is left. Cancellation is never retried. [sleep] is `delay` outside tests.
     */
    suspend fun <T> run(sleep: suspend (Long) -> Unit, block: suspend () -> T): T {
        var attempt = 1
        var waited = 0L
        while (true) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isRetryable(e) || attempt >= MAX_ATTEMPTS) throw e
                val wait = minOf(delayMs(attempt, (e as? DocHttpException)?.retryAfterMs), MAX_TOTAL_WAIT_MS - waited)
                if (wait <= 0) throw e
                sleep(wait)
                waited += wait
                attempt++
            }
        }
    }
}
