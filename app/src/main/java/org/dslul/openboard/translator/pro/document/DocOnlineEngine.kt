package org.dslul.openboard.translator.pro.document

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One HTTP answer: status, body (empty unless 2xx), and Retry-After in ms when the server sent one. */
internal class DocHttpReply(val status: Int, val body: String, val retryAfterMs: Long? = null)

/**
 * Translates a document's paragraphs with the free gtx endpoint (never a paid API).
 *
 * Paragraphs are packed into batches ([DocBatches]); each batch is one POST, with a short pause between
 * requests and retries with backoff ([DocRetry]). A batch whose answer does not split back into exactly
 * one line per piece is translated again piece by piece, so a paragraph is never paired with another
 * paragraph's translation. [post] and [sleep] are swapped in tests.
 */
internal class DocOnlineEngine(
    private val post: suspend (url: String, form: String) -> DocHttpReply = { url, form -> DocHttp.post(url, form) },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val maxChars: Int = DocBatches.MAX_CHARS,
    private val maxEncoded: Int = DocBatches.MAX_ENCODED,
) {

    /** One translation per paragraph, in order, and the language gtx detected (its code) when sl was "auto". */
    class Result(val translations: List<String>, val detected: String?)

    private var requests = 0

    /**
     * Translates [paragraphs] (each on one line) from [sl] ("auto" lets gtx detect) into [tl], both web
     * codes. [progress] gets (batches done, batches) from (0, n) to (n, n). Throws the last request failure
     * when a request still fails after its retries.
     */
    suspend fun translate(
        paragraphs: List<String>,
        sl: String,
        tl: String,
        progress: suspend (done: Int, total: Int) -> Unit,
    ): Result {
        val pieces = DocBatches.pieces(paragraphs, maxChars, maxEncoded)
        val batches = DocBatches.batches(pieces, maxChars, maxEncoded)
        progress(0, batches.size)
        val translations = ArrayList<String>(pieces.size)
        var detected: String? = null
        batches.forEachIndexed { i, batch ->
            val reply = request(sl, tl, DocBatches.requestText(batch))
            if (detected == null) detected = reply.detected
            val split = DocBatches.splitResult(reply.text, batch.size)
            if (split != null) {
                split.forEachIndexed { j, t -> translations += t.ifEmpty { batch[j].text } }
            } else {
                for (piece in batch) {
                    val single = request(sl, tl, piece.text)
                    translations += DocBatches.oneLine(single.text).ifEmpty { piece.text }
                }
            }
            progress(i + 1, batches.size)
        }
        return Result(DocBatches.assemble(paragraphs.size, pieces, translations), detected)
    }

    /** One request with retries, after a short pause when it is not the first one. */
    private suspend fun request(sl: String, tl: String, text: String): DocGtxReply {
        if (requests++ > 0) sleep(PAUSE_MS)
        return DocRetry.run(sleep) {
            val reply = post(DocGtx.url(sl, tl), DocGtx.form(text))
            if (reply.status !in 200..299) throw DocHttpException(reply.status, reply.retryAfterMs)
            DocGtx.parse(reply.body) ?: throw DocBadResponseException()
        }
    }

    companion object {
        /** Pause between two requests, so a long document does not look like a burst. */
        const val PAUSE_MS = 300L
    }
}

/** The POST behind [DocOnlineEngine], on the IO dispatcher; cancelling the caller aborts the connection. */
internal object DocHttp {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    // A real browser User-Agent, as in MiscTranslate: Google answers library default agents with 429.
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 12; Pixel 3a) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val io = Dispatchers.IO.asExecutor()

    /**
     * POSTs [form] (form-encoded) to [url]. A blocking read cannot be interrupted, so cancellation
     * disconnects the connection from an IO thread (closing a TLS socket on the main thread is not allowed)
     * and the caller resumes at once.
     */
    suspend fun post(url: String, form: String): DocHttpReply = suspendCancellableCoroutine { cont ->
        val connection = URL(url).openConnection() as HttpURLConnection
        cont.invokeOnCancellation { io.execute { connection.disconnect() } }
        io.execute {
            val result = runCatching { exchange(connection, form) }
            connection.disconnect()
            result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
        }
    }

    private fun exchange(connection: HttpURLConnection, form: String): DocHttpReply {
        val bytes = form.toByteArray(Charsets.UTF_8)
        connection.requestMethod = "POST"
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false                   // a redirect is Google's "sorry" page
        connection.doOutput = true
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
        connection.setFixedLengthStreamingMode(bytes.size)
        connection.outputStream.use { it.write(bytes) }
        val status = connection.responseCode
        if (status !in 200..299) {
            return DocHttpReply(status, "", DocRetry.parseRetryAfter(connection.getHeaderField("Retry-After")))
        }
        val body = connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        return DocHttpReply(status, body)
    }
}
