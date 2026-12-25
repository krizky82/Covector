package org.matrix.vector.ui.store

import com.google.gson.JsonParser
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Lightweight, bounded-cache translator for Store module titles, summaries, and README HTML.
 * Uses the Google Translate GTX HTTPS endpoint with cancellation-aware OkHttp calls.
 */
object StoreTranslator {
    private const val MAX_TEXT_CACHE = 256
    private const val MAX_HTML_CACHE = 24

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val textCacheLock = Any()
    private val cache =
        object : LinkedHashMap<Pair<String, String>, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, String>?): Boolean =
                size > MAX_TEXT_CACHE
        }

    private val htmlCacheLock = Any()
    private val htmlCache =
        object : LinkedHashMap<Pair<String, String>, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, String>?): Boolean =
                size > MAX_HTML_CACHE
        }

    // Matches HTML tags (<...>) including attributes and closing tags.
    private val TAG_REGEX = Regex("<[^>]+>")
    private val SKIP_OPEN_REGEX = Regex("^<\\s*(script|style|pre|code)(\\s|>|$)", RegexOption.IGNORE_CASE)
    private val SKIP_CLOSE_REGEX = Regex("^<\\s*/\\s*(script|style|pre|code)\\s*>", RegexOption.IGNORE_CASE)

    private fun getCachedText(key: Pair<String, String>): String? =
        synchronized(textCacheLock) { cache[key] }

    private fun putCachedText(key: Pair<String, String>, value: String) {
        synchronized(textCacheLock) { cache[key] = value }
    }

    private fun getCachedHtml(key: Pair<String, String>): String? =
        synchronized(htmlCacheLock) { htmlCache[key] }

    private fun putCachedHtml(key: Pair<String, String>, value: String) {
        synchronized(htmlCacheLock) { htmlCache[key] = value }
    }

    private suspend fun Call.await(): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cont.isCancelled) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isCancelled) {
                            response.close()
                            return
                        }
                        cont.resume(response)
                    }
                }
            )
        }

    suspend fun translate(text: String, targetLang: String): Result<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Result.success(text)
        val lang = targetLang.ifBlank { "en" }
        val key = lang to trimmed
        getCachedText(key)?.let { return Result.success(it) }

        return try {
            val url =
                "https://translate.googleapis.com/translate_a/single" +
                    "?client=gtx&sl=auto&tl=${URLEncoder.encode(lang, "UTF-8")}&dt=t"
            val body = FormBody.Builder().add("q", trimmed).build()
            val request = Request.Builder().url(url).post(body).build()
            val response = client.newCall(request).await()
            val translated =
                withContext(Dispatchers.IO) {
                    response.use { res ->
                        if (!res.isSuccessful) error("HTTP ${res.code}")
                        val raw = res.body.string()
                        val root = JsonParser.parseString(raw).asJsonArray
                        val segments = root.get(0).asJsonArray
                        val sb = StringBuilder()
                        for (segment in segments) {
                            val part = segment.asJsonArray.get(0)
                            if (!part.isJsonNull) sb.append(part.asString)
                        }
                        sb.toString().ifBlank { trimmed }
                    }
                }
            putCachedText(key, translated)
            Result.success(translated)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Translates visible text nodes inside [html] while keeping all HTML tags, attributes,
     * images, links, and `<script>` / `<style>` / `<pre>` / `<code>` blocks untouched.
     */
    suspend fun translateHtml(html: String, targetLang: String): Result<String> {
        if (html.isBlank()) return Result.success(html)
        val lang = targetLang.ifBlank { "en" }
        val cacheKey = lang to html
        getCachedHtml(cacheKey)?.let { return Result.success(it) }

        return try {
            val result =
                withContext(Dispatchers.IO) {
                    val parts = mutableListOf<String>()
                    val translatable = mutableListOf<Pair<Int, String>>() // partIndex -> unescaped trimmed text
                    var pos = 0
                    var skipDepth = 0

                    fun recordText(segment: String) {
                        val idx = parts.size
                        parts += segment
                        if (skipDepth > 0) return
                        val unescaped = unescapeHtml(segment)
                        val trimmed = unescaped.trim()
                        if (trimmed.isNotEmpty() && trimmed.any { it.isLetter() }) {
                            translatable += idx to trimmed
                        }
                    }

                    for (match in TAG_REGEX.findAll(html)) {
                        if (match.range.first > pos) {
                            recordText(html.substring(pos, match.range.first))
                        }
                        val tag = match.value
                        parts += tag
                        if (!tag.endsWith("/>")) {
                            when {
                                SKIP_OPEN_REGEX.containsMatchIn(tag) -> skipDepth++
                                SKIP_CLOSE_REGEX.containsMatchIn(tag) && skipDepth > 0 -> skipDepth--
                            }
                        }
                        pos = match.range.last + 1
                    }
                    if (pos < html.length) {
                        recordText(html.substring(pos))
                    }

                    if (translatable.isEmpty()) return@withContext html

                    // Deduplicate identical strings and bound concurrency.
                    val unique = translatable.map { it.second }.distinct()
                    val sem = Semaphore(6)
                    val map = ConcurrentHashMap<String, String>()
                    coroutineScope {
                        unique
                            .map { text ->
                                async {
                                    sem.withPermit {
                                        translate(text, lang).getOrNull()?.let { map[text] = it }
                                    }
                                }
                            }
                            .forEach { it.await() }
                    }

                    for ((partIdx, trimmed) in translatable) {
                        val translated = map[trimmed] ?: continue
                        val orig = parts[partIdx]
                        val leading = orig.takeWhile { it.isWhitespace() }
                        val trailing = orig.takeLastWhile { it.isWhitespace() }
                        parts[partIdx] = leading + escapeHtml(translated) + trailing
                    }

                    val assembled = parts.joinToString("")
                    // Cache only complete translations so transient partial failures can retry.
                    if (map.size == unique.size) {
                        putCachedHtml(cacheKey, assembled)
                    }
                    assembled
                }
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun unescapeHtml(s: String): String =
        s.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
}
