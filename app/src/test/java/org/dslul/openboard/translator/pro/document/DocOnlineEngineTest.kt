package org.dslul.openboard.translator.pro.document

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URLDecoder
import java.util.Locale
import kotlin.random.Random

/**
 * The online engine against a fake gtx server: every paragraph gets exactly its own translation, also when
 * the server merges or splits lines, rate-limits, or fails.
 */
class DocOnlineEngineTest {

    /** The fake "translation": recognisable, and different from the source. */
    private fun fake(s: String) = "[" + s.uppercase(Locale.ROOT) + "]"

    /** A gtx-shaped answer: one segment per line, each but the last ending in "\n" as gtx does. */
    private fun gtxBody(translated: List<String>, source: List<String>, detected: String?): String {
        val segments = JsonArray()
        translated.forEachIndexed { i, t ->
            val end = if (i == translated.lastIndex) "" else "\n"
            val segment = JsonArray()
            segment.add(t + end)
            segment.add(source.getOrElse(i) { "" } + end)
            segment.add(JsonNull.INSTANCE)
            segment.add(JsonNull.INSTANCE)
            segment.add(10)
            segments.add(segment)
        }
        val root = JsonArray()
        root.add(segments)
        root.add(JsonNull.INSTANCE)
        root.add(detected)
        return root.toString()
    }

    private inner class FakeGtx(
        val detected: String? = "en",
        /** Statuses answered before the next real answer, in order. */
        val failures: MutableList<Int> = mutableListOf(),
        /** Changes the translated lines of a multi-line request (merge or split lines). */
        val mangle: (List<String>) -> List<String> = { it },
        val body: ((String) -> String)? = null,
    ) {
        val texts = ArrayList<String>()
        val forms = ArrayList<String>()
        val urls = ArrayList<String>()

        suspend fun post(url: String, form: String): DocHttpReply {
            urls += url
            forms += form
            if (failures.isNotEmpty()) return DocHttpReply(failures.removeAt(0), "")
            val q = URLDecoder.decode(form.removePrefix("q="), "UTF-8")
            texts += q
            body?.let { return DocHttpReply(200, it(q)) }
            val lines = q.split('\n')
            val translated = lines.map(::fake).let { if (lines.size > 1) mangle(it) else it }
            return DocHttpReply(200, gtxBody(translated, lines, detected))
        }
    }

    private class Recorder {
        val sleeps = ArrayList<Long>()
        val progress = ArrayList<Pair<Int, Int>>()
    }

    private fun engine(server: FakeGtx, rec: Recorder, maxChars: Int = 4_000, maxEncoded: Int = 18_000) =
        DocOnlineEngine(
            post = { url, form -> server.post(url, form) },
            sleep = { rec.sleeps += it },
            maxChars = maxChars,
            maxEncoded = maxEncoded,
        )

    private fun expected(paragraphs: List<String>, maxChars: Int = 4_000, maxEncoded: Int = 18_000): List<String> {
        val pieces = DocBatches.pieces(paragraphs, maxChars, maxEncoded)
        return DocBatches.assemble(paragraphs.size, pieces, pieces.map { fake(it.text) })
    }

    private fun document(random: Random, count: Int): List<String> = List(count) { i ->
        when (random.nextInt(6)) {
            0 -> "Short $i."
            1 -> "Это абзац номер $i. " + "Он довольно длинный. ".repeat(random.nextInt(1, 40))
            2 -> "这是第${i}段。" + "内容很长。".repeat(random.nextInt(1, 300))
            3 -> "Paragraph $i is huge. " + "Sentence after sentence goes on. ".repeat(random.nextInt(100, 300))
            4 -> "नमस्ते $i। " + "यह एक वाक्य है। ".repeat(random.nextInt(1, 60))
            else -> "Paragraph $i with some words in it."
        }.trim()
    }

    @Test
    fun everyParagraphGetsItsOwnTranslation() = runBlocking {
        val random = Random(5)
        repeat(10) {
            val paragraphs = document(random, random.nextInt(1, 80))
            val server = FakeGtx()
            val rec = Recorder()
            val result = engine(server, rec).translate(paragraphs, "auto", "fr") { d, t -> rec.progress += d to t }
            assertEquals(expected(paragraphs), result.translations)
            paragraphs.forEachIndexed { i, p ->
                if (p.length <= 4_000 && DocBatches.encodedLength(p) <= 18_000) assertEquals(fake(p), result.translations[i])
            }
            server.forms.forEach { f -> assertTrue("form ${f.length}", f.length - "q=".length <= 18_000) }
            server.texts.forEach { t -> assertTrue(t.length <= 4_000) }
        }
    }

    @Test
    fun oversizedParagraph_isSentInPiecesAndJoinedBack() = runBlocking {
        val big = "One sentence of a huge paragraph. ".repeat(400).trim()        // ~13,600 chars
        val paragraphs = listOf("Intro.", big, "Outro.")
        val server = FakeGtx()
        val result = engine(server, Recorder()).translate(paragraphs, "en", "fr") { _, _ -> }
        assertEquals(3, result.translations.size)
        assertEquals("[INTRO.]", result.translations[0])
        assertEquals("[OUTRO.]", result.translations[2])
        assertEquals(expected(paragraphs), result.translations)
        assertTrue(server.texts.size >= 4)
        // The pieces' translations hold the whole paragraph, nothing lost.
        assertEquals(
            big.uppercase(Locale.ROOT).filterNot { it.isWhitespace() },
            result.translations[1].filterNot { it.isWhitespace() || it == '[' || it == ']' }
        )
    }

    @Test
    fun mergedLines_fallBackToPieceByPiece() = runBlocking {
        val paragraphs = List(10) { "Paragraph $it." }
        // The server joins the first two lines into one: the batch no longer splits back.
        val server = FakeGtx(mangle = { lines -> listOf(lines[0] + " " + lines[1]) + lines.drop(2) })
        val result = engine(server, Recorder()).translate(paragraphs, "en", "fr") { _, _ -> }
        assertEquals(paragraphs.map(::fake), result.translations)
        assertEquals(1 + 10, server.texts.size)                           // the batch, then each piece alone
    }

    @Test
    fun splitLines_fallBackToPieceByPiece() = runBlocking {
        val paragraphs = List(5) { "Paragraph $it." }
        val server = FakeGtx(mangle = { lines -> listOf("extra") + lines })
        val result = engine(server, Recorder()).translate(paragraphs, "en", "fr") { _, _ -> }
        assertEquals(paragraphs.map(::fake), result.translations)
    }

    @Test
    fun blankLinesAddedByTheServer_stillAlign() = runBlocking {
        val paragraphs = List(5) { "Paragraph $it." }
        val server = FakeGtx(mangle = { lines -> lines.flatMap { listOf(it, "") } })
        val result = engine(server, Recorder()).translate(paragraphs, "en", "fr") { _, _ -> }
        assertEquals(paragraphs.map(::fake), result.translations)
        assertEquals(1, server.texts.size)                                // no fallback needed
    }

    @Test
    fun emptyAnswerForAPiece_keepsTheSource() = runBlocking {
        val server = FakeGtx(body = { """[null,null,"en"]""" })
        val result = engine(server, Recorder()).translate(listOf("Hello."), "en", "fr") { _, _ -> }
        assertEquals(listOf("Hello."), result.translations)
    }

    @Test
    fun rateLimited_waitsAndRetries() = runBlocking {
        val paragraphs = List(3) { "Paragraph $it." }
        val server = FakeGtx(failures = mutableListOf(429, 503))
        val rec = Recorder()
        val result = engine(server, rec).translate(paragraphs, "en", "fr") { _, _ -> }
        assertEquals(paragraphs.map(::fake), result.translations)
        assertEquals(listOf(2_000L, 4_000L), rec.sleeps)
        assertEquals(3, server.forms.size)
    }

    @Test
    fun persistentServerError_failsAfterRetries() = runBlocking {
        val server = FakeGtx(failures = MutableList(100) { 500 })
        val rec = Recorder()
        try {
            engine(server, rec).translate(listOf("Hello."), "en", "fr") { _, _ -> }
            fail("expected a failure")
        } catch (e: DocHttpException) {
            assertEquals(500, e.status)
        }
        assertEquals(DocRetry.MAX_ATTEMPTS, server.forms.size)
        assertTrue(rec.sleeps.sum() <= DocRetry.MAX_TOTAL_WAIT_MS)
    }

    @Test
    fun clientError_failsWithoutRetry() = runBlocking {
        val server = FakeGtx(failures = mutableListOf(400))
        try {
            engine(server, Recorder()).translate(listOf("Hello."), "en", "fr") { _, _ -> }
            fail("expected a failure")
        } catch (e: DocHttpException) {
            assertEquals(400, e.status)
        }
        assertEquals(1, server.forms.size)
    }

    @Test
    fun captchaPage_isRetriedThenFails() = runBlocking {
        val server = FakeGtx(body = { "<html>sorry</html>" })
        try {
            engine(server, Recorder()).translate(listOf("Hello."), "en", "fr") { _, _ -> }
            fail("expected a failure")
        } catch (e: DocBadResponseException) {
            // expected
        }
        assertEquals(DocRetry.MAX_ATTEMPTS, server.forms.size)
    }

    @Test
    fun progressCountsBatches_fromZeroToTotal() = runBlocking {
        val paragraphs = List(120) { "Paragraph number $it." }                 // 3 batches of at most 40 pieces
        val rec = Recorder()
        engine(FakeGtx(), rec).translate(paragraphs, "en", "fr") { d, t -> rec.progress += d to t }
        assertEquals(listOf(0 to 3, 1 to 3, 2 to 3, 3 to 3), rec.progress)
    }

    @Test
    fun pausesBetweenRequests() = runBlocking {
        val paragraphs = List(120) { "Paragraph number $it." }
        val rec = Recorder()
        val server = FakeGtx()
        engine(server, rec).translate(paragraphs, "en", "fr") { _, _ -> }
        assertEquals(3, server.forms.size)
        assertEquals(listOf(DocOnlineEngine.PAUSE_MS, DocOnlineEngine.PAUSE_MS), rec.sleeps)
    }

    @Test
    fun reportsDetectedLanguage_andSendsLanguagesInTheUrl() = runBlocking {
        val server = FakeGtx(detected = "ru")
        val result = engine(server, Recorder()).translate(listOf("Привет."), "auto", "en") { _, _ -> }
        assertEquals("ru", result.detected)
        assertTrue(server.urls.single().contains("sl=auto&tl=en"))
    }

    @Test
    fun emptyDocument_sendsNothing() = runBlocking {
        val server = FakeGtx()
        val rec = Recorder()
        val result = engine(server, rec).translate(emptyList(), "en", "fr") { d, t -> rec.progress += d to t }
        assertTrue(result.translations.isEmpty())
        assertTrue(server.forms.isEmpty())
        assertEquals(listOf(0 to 0), rec.progress)
    }

    @Test
    fun cancellation_stopsPromptly() = runBlocking {
        var calls = 0
        val slow = DocOnlineEngine(
            post = { _, _ ->
                calls++
                delay(60_000)                                                    // a request that hangs
                DocHttpReply(200, "[]")
            },
            sleep = { delay(it) },
        )
        val started = System.nanoTime()
        var cancelled = false
        val job = launch {
            try {
                slow.translate(List(100) { "Paragraph $it." }, "en", "fr") { _, _ -> }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        delay(100)
        job.cancel()
        job.join()
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(cancelled)
        assertEquals(1, calls)
        assertTrue("took $ms ms", ms < 5_000)
    }
}
