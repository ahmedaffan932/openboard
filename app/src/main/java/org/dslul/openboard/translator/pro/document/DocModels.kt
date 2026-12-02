package org.dslul.openboard.translator.pro.document

/*
 * Shared types of the Document Translator (PDF -> translated text, version 1).
 *
 * Reading (PdfTextReader), translating (DocTranslator) and the screens (DocumentActivity,
 * DocumentResultActivity, DocumentStore) only meet through these types, so each part can be built
 * and tested on its own. Language codes are the app's codes (ML Kit TranslateLanguage, e.g. "en",
 * "hi"); Misc.defaultLanguage means "detect".
 */

/** One PDF page's text in reading order. [number] is 1-based. [ocr] = read with text recognition (no text layer). */
data class DocPage(val number: Int, val text: String, val ocr: Boolean)

/**
 * A PDF read for translation. [pageCount] is the whole file's page count; [pages] are the pages that were read
 * (the first `maxPages`), including pages whose text came out empty.
 */
data class DocContent(val title: String, val pageCount: Int, val pages: List<DocPage>) {
    /** Pages that were read with text recognition. */
    val ocrPages: Int get() = pages.count { it.ocr }

    /** True when only the first pages of a longer file were read. */
    val truncated: Boolean get() = pages.size < pageCount

    /** True when no page gave any text. */
    val isBlank: Boolean get() = pages.all { it.text.isBlank() }
}

/** One paragraph of a translated document: the original and its translation, from page [page]. */
data class DocParagraph(val page: Int, val source: String, val translated: String)

/** A finished translation, as shown on the result screen and saved in My documents. */
data class TranslatedDoc(
    val id: String,
    val title: String,
    /** Source language actually used (a detected language replaces "detect"). */
    val from: String,
    val to: String,
    /** Pages in the file, and how many of them were translated. */
    val pageCount: Int,
    val pagesTranslated: Int,
    val ocrPages: Int,
    val createdAt: Long,
    val paragraphs: List<DocParagraph>,
)

/** What a translation produced: the paragraphs, and the source language it used. */
data class DocTranslation(val from: String, val paragraphs: List<DocParagraph>)

/** Progress of a long job: [done] of [total] (pages while reading, text pieces while translating). */
fun interface DocProgress {
    fun onProgress(done: Int, total: Int)
}

/** Why a PDF could not be read or translated. The screens map each one to a message. */
sealed class DocError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class TooLarge(val limitMb: Int) : DocError("PDF larger than $limitMb MB")
    class PasswordProtected(cause: Throwable? = null) : DocError("Password-protected PDF", cause)
    class Unreadable(cause: Throwable? = null) : DocError("Not a readable PDF", cause)
    class NoText : DocError("No readable text in the PDF")
    class Offline : DocError("No connection and no on-device language model")
    class TranslateFailed(cause: Throwable? = null) : DocError("Translation failed", cause)
}
