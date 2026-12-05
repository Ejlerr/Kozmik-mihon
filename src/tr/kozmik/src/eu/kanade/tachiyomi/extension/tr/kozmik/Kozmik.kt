package eu.kanade.tachiyomi.extension.tr.kozmik

import android.util.Base64
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.runWebView
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Kozmik : KeiSource() {

    override suspend fun getPopularManga(page: Int): MangasPage = fetchPosts(page)

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchPosts(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage =
        fetchPosts(page, query)

    private suspend fun fetchPosts(page: Int, query: String? = null): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("feeds/posts/default")
            .addQueryParameter("alt", "rss")
            .addQueryParameter("max-results", PAGE_SIZE.toString())
            .addQueryParameter("start-index", (((page - 1) * PAGE_SIZE) + 1).toString())
            .apply { if (!query.isNullOrBlank()) addQueryParameter("q", query) }
            .build()

        val document = client.get(url.toString(), Fetch.DOCUMENT).asJsoup()
        val entries = document.select("item, entry")
        val mangas = entries.mapNotNull { entry ->
            val postUrl = entry.selectFirst("link[rel=alternate]")?.attr("href")
                ?.takeIf(String::isNotBlank)
                ?: entry.selectFirst("link")?.text()?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val title = entry.selectFirst("title")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            val thumbnail = entry.selectFirst("media\\:thumbnail, thumbnail")?.attr("url")
                ?.takeIf(String::isNotBlank)
                ?: entry.selectFirst("enclosure")?.attr("url")?.takeIf(String::isNotBlank)
            val summary = entry.selectFirst("description, summary, content")?.text()?.trim().orEmpty()
            val labels = entry.select("category").mapNotNull { category ->
                (category.attr("term").ifBlank { category.text() }).trim().takeIf(String::isNotBlank)
            }.distinct()

            SManga.create().apply {
                this.url = postUrl
                this.title = title
                thumbnail_url = thumbnail
                description = summary
                genre = labels.joinToString(", ")
            }
        }
        return MangasPage(mangas, entries.size == PAGE_SIZE)
    }

    override fun getMangaUrl(manga: SManga): String = manga.url

    override suspend fun getMangaByUrl(url: okhttp3.HttpUrl): SManga? =
        parsePost(url.toString()).first

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) return SMangaUpdate(manga, chapters)

        val (details, viewerUrl) = parsePost(manga.url)
        val updatedManga = if (fetchDetails) details else manga
        val updatedChapters = if (fetchChapters && viewerUrl != null) {
            listOf(SChapter.create().apply {
                url = viewerUrl
                name = "Online Oku"
                chapter_number = 1f
                date_upload = System.currentTimeMillis()
            })
        } else if (fetchChapters) {
            emptyList()
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun parsePost(postUrl: String): Pair<SManga, String?> {
        val document = client.get(postUrl, Fetch.DOCUMENT).asJsoup()
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst("h1.post-title, h1.entry-title, h1")?.text()?.trim()
            ?: document.title()

        val viewerUrl = document.selectFirst("a[href*='online.fliphtml5.com']")?.absUrl("href")
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst("iframe[src*='online.fliphtml5.com']")?.absUrl("src")
                ?.takeIf(String::isNotBlank)

        val cover = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst(".post-body img, .entry-content img")?.absUrl("src")
                ?.takeIf(String::isNotBlank)
        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst(".post-body, .entry-content")?.text().orEmpty()

        val manga = SManga.create().apply {
            url = postUrl
            this.title = title
            thumbnail_url = cover
            this.description = description
            initialized = true
        }
        return manga to viewerUrl
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val bookId = BOOK_ID.find(chapter.url)?.groupValues?.get(1)
            ?: throw IllegalStateException("FlipHTML5 kitap bağlantısı bulunamadı: ${chapter.url}")
        val configUrl = "https://online.fliphtml5.com/$bookId/javascript/config.js"
        val configScript = client.get(configUrl, Fetch.XHR).body?.string()
            ?: throw IllegalStateException("FlipHTML5 yapılandırması boş döndü")
        val configJson = configScript.substringAfter("var htmlConfig =", configScript).trim().removeSuffix(";")
        val config = JSONObject(configJson)
        val rawPages = config.opt("fliphtml5_pages")

        val pages = when (rawPages) {
            is JSONArray -> rawPages
            is String -> {
                val value = rawPages.trim()
                if (value.startsWith("[")) JSONArray(value) else JSONArray(decodeEncryptedPages(value))
            }
            else -> throw IllegalStateException("fliphtml5_pages alanı bulunamadı veya desteklenmiyor")
        }

        return buildList {
            for (index in 0 until pages.length()) {
                val item = pages.opt(index)
                val filename = when (item) {
                    is String -> item
                    is JSONObject -> {
                        val n = item.opt("n")
                        when (n) {
                            is JSONArray -> n.optString(0)
                            is String -> n
                            else -> ""
                        }
                    }
                    else -> ""
                }.trim()
                if (filename.isBlank()) continue
                val pageUrl = if (filename.startsWith("http://") || filename.startsWith("https://")) {
                    filename
                } else if (filename.startsWith("files/")) {
                    "https://online.fliphtml5.com/$bookId/$filename"
                } else {
                    "https://online.fliphtml5.com/$bookId/files/large/${filename.removePrefix("./").removePrefix("/")}"
                }
                add(Page(index, imageUrl = pageUrl))
            }
        }
    }

    private suspend fun decodeEncryptedPages(encrypted: String): String {
        val input = Base64.encodeToString(encrypted.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val html = """
            <!doctype html><html><head>
            <script>var Module = { onRuntimeInitialized: function () { window.__kozmikWasmReady = true; } };</script>
            <script src="$DESTRING_URL"></script>
            </head><body></body></html>
        """.trimIndent()

        return try {
            runWebView<String>(timeout = 45.seconds) {
                javaScriptEnabled = true
                blockImages = true
                poll(250.milliseconds) {
                    val script = """(function(){
                        if (!window.__kozmikWasmReady || !window.Module || !Module._DeString ||
                            typeof window.allocateUTF8 !== 'function' || typeof window.UTF8ToString !== 'function') return null;
                        try {
                          var input = atob('$input');
                          var ptr = window.allocateUTF8(input);
                          var outputPtr = Module._DeString(ptr);
                          var output = window.UTF8ToString(outputPtr);
                          return JSON.stringify(output);
                        } catch (e) { return JSON.stringify('ERROR:' + String(e)); }
                    })()"""
                    evaluateJs(script) { result ->
                        if (result.isNullOrBlank() || result == "null") return@evaluateJs
                        val decoded = runCatching { org.json.JSONTokener(result).nextValue() as? String }.getOrNull()
                        if (decoded != null && decoded.startsWith("ERROR:")) {
                            reject(IllegalStateException("FlipHTML5 çözümleyicisi: ${decoded.removePrefix("ERROR:")}"))
                        } else if (!decoded.isNullOrBlank()) {
                            resolve(decoded.trimEnd().let { text ->
                                val jsonEnd = maxOf(text.lastIndexOf(']'), text.lastIndexOf('}'))
                                if (jsonEnd >= 0) text.substring(0, jsonEnd + 1) else text
                            })
                        }
                    }
                }
                loadData("https://static.fliphtml5.com/", html)
            }
        } catch (e: TimeoutCancellationException) {
            throw IllegalStateException("FlipHTML5 WASM çözümleyicisi zaman aşımına uğradı", e)
        }
    }

    companion object {
        private const val PAGE_SIZE = 30
        private const val DESTRING_URL = "https://static.fliphtml5.com/resourceFiles/html5_templates/js/deString.js"
        private val BOOK_ID = Regex("online\\.fliphtml5\\.com/([^/?#]+/[^/?#]+)")
    }
}
