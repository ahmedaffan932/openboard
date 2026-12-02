package org.dslul.openboard.translator.pro.document

import com.google.gson.JsonParser
import org.dslul.openboard.translator.pro.classes.Misc
import java.net.URLEncoder
import java.util.Locale

/** What one gtx request gave: the translation, and the language gtx detected (its own code), if it said. */
internal data class DocGtxReply(val text: String, val detected: String?)

/**
 * The free Google endpoint (translate_a/single, client=gtx) that MiscTranslate also uses, for documents.
 * Pure functions, so they are unit-tested. Parsed with Gson: org.json is a stub in JVM tests.
 *
 * Documents are sent with POST and the text in the form body: the endpoint answers POST like GET, and a GET
 * URL fails (HTTP 400) at about 26 KB, which a few thousand encoded Hindi or Chinese characters reach.
 */
internal object DocGtx {

    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"

    /** The request URL; the text goes in [form]. [sl] and [tl] are web codes ([toWebCode]), sl may be "auto". */
    fun url(sl: String, tl: String): String =
        "$ENDPOINT?client=gtx&sl=${URLEncoder.encode(sl, "UTF-8")}&tl=${URLEncoder.encode(tl, "UTF-8")}&dt=t"

    /** The form body carrying [text]. */
    fun form(text: String): String = "q=" + URLEncoder.encode(text, "UTF-8")

    /**
     * Reads a gtx answer: [[["translated","source",...],...],null,"fr",...]. The translation is the
     * concatenation of each segment's first element, the detected language is at index 2. Null when the
     * body is not that shape (e.g. an HTML captcha page).
     */
    fun parse(body: String): DocGtxReply? {
        val root = try {
            JsonParser.parseString(body)
        } catch (e: Exception) {                                    // JsonSyntaxException and friends
            return null
        }
        if (!root.isJsonArray) return null
        val array = root.asJsonArray
        if (array.size() == 0) return null
        val segments = array[0]
        val text = StringBuilder()
        when {
            segments.isJsonArray -> for (segment in segments.asJsonArray) {
                if (!segment.isJsonArray || segment.asJsonArray.size() == 0) continue
                val first = segment.asJsonArray[0]
                if (first.isJsonPrimitive) text.append(first.asString)
            }
            segments.isJsonNull -> Unit                             // nothing to translate in the input
            else -> return null
        }
        val detected = if (array.size() > 2 && array[2].isJsonPrimitive) array[2].asString else null
        return DocGtxReply(text.toString(), detected?.takeIf { it.isNotBlank() })
    }

    /** App (ML Kit) language code -> the code the web endpoint expects. "detect" becomes "auto". */
    fun toWebCode(appCode: String): String = when (appCode) {
        Misc.defaultLanguage, "auto" -> "auto"
        "zh" -> "zh-CN"
        "he" -> "iw"
        else -> appCode
    }

    /**
     * Maps a detected language (ML Kit language ID or gtx code, e.g. "zh-CN", "iw", "pt-BR") to one of the
     * app's codes in [supported], or null: undetermined ("und"), not offered, or romanised ("ja-Latn"),
     * which the models cannot read as that language.
     */
    fun toAppCode(code: String?, supported: Collection<String>): String? {
        val tag = code?.trim()?.replace('_', '-') ?: return null
        if (tag.isEmpty()) return null
        val parts = tag.split('-')
        if (parts.drop(1).any { it.equals("Latn", ignoreCase = true) }) return null
        val primary = when (val p = parts[0].lowercase(Locale.ROOT)) {
            "und", "auto" -> return null
            "iw" -> "he"
            "jw" -> "jv"
            "in" -> "id"
            "ji" -> "yi"
            "fil" -> "tl"
            "nb", "nn" -> "no"
            else -> p
        }
        return primary.takeIf { it in supported }
    }
}
