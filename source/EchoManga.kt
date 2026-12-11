package eu.kanade.tachiyomi.extension.es.echomanga

// Reader capture: canvas pages, binary stream diagnostics and in-app Cutty verification.

import android.util.Base64
import keiyoushi.utils.applicationContext
import keiyoushi.utils.runWebView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.time.Duration.Companion.minutes

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

/**
 * Fuente experimental para EchoManga.
 *
 * Los selectores son heurísticos porque no se ha podido verificar el DOM real
 * del sitio desde el entorno de desarrollo. La compilación no garantiza por sí
 * sola que el catálogo, el inicio de sesión o el lector funcionen en producción.
 */
@Source
abstract class EchoManga : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host != CACHE_HOST) {
                return@addInterceptor chain.proceed(request)
            }

            val fileName = request.url.pathSegments.lastOrNull().orEmpty()
            val file = if (CACHE_FILE_REGEX.matches(fileName)) File(pageCacheDir, fileName) else null
            val bytes = file?.takeIf { it.isFile }?.readBytes()
            val mime = file?.let(::mimeTypeForFile) ?: "image/jpeg"

            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (bytes != null) 200 else 404)
                .message(if (bytes != null) "OK" else "Not Found")
                .body((bytes ?: ByteArray(0)).toResponseBody(mime.toMediaType()))
                .build()
        }
        .rateLimit(permits = 2, period = 1.seconds)

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val url = if (page <= 1) baseUrl else "$baseUrl/page/$page/"
        return parseMangaList(fetchDocument(url))
    }

    // La URL específica de novedades no está confirmada; se reutiliza el listado.
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        getPopularMangaList(page)

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val encodedQuery = URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
        val url = buildString {
            append(baseUrl.trimEnd('/'))
            append("/explorar?search=")
            append(encodedQuery)
            if (page > 1) {
                append("&page=")
                append(page)
            }
        }
        return parseMangaList(fetchDocument(url))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val sourceHost = baseUrl.toHttpUrlOrNull()?.host ?: return null
        if (!url.host.equals(sourceHost, ignoreCase = true)) return null
        if (!url.encodedPath.startsWith("/manga/")) return null

        val document = fetchDocument(url.toString())
        return parseMangaDetails(document, url.encodedPath)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) {
            return SMangaUpdate(manga, chapters)
        }

        // Los datos de ficha y capítulos se buscan en la misma página para evitar
        // solicitudes duplicadas. Si el sitio separa los capítulos en otro endpoint,
        // habrá que adaptar este punto con la URL real.
        val document = fetchDocument(absoluteUrl(manga.url))
        val updatedManga = if (fetchDetails) {
            parseMangaDetails(document, manga.url, manga.title)
        } else {
            manga
        }
        val updatedChapters = if (fetchChapters) {
            fetchChapterList(manga.url)
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = chapterReaderUrl(chapter)
        sweepPageCache()

        val sessionTag = makeSessionTag(chapterUrl)
        val capture = captureReaderPages(chapterUrl, sessionTag)
        val pages = capture.pages.distinct().mapIndexed { index, imageUrl ->
            Page(index, url = chapterUrl, imageUrl = imageUrl)
        }

        if (pages.isEmpty()) {
            val detail = capture.diagnostics.take(700).ifBlank { "El lector no envió páginas." }
            throw IllegalStateException(
                "EchoManga: Mihon no recibió las páginas del lector. " +
                    "Diagnóstico: $detail",
            )
        }

        return pages
    }

    /**
     * EchoManga paints some reader pages into canvas elements instead of publishing image URLs.
     * A WebView is therefore used to let the site run its own reader, capture those canvases as
     * JPEGs, and expose the saved files through a local OkHttp interceptor for Mihon.
     */
    private suspend fun captureReaderPages(chapterUrl: String, sessionTag: String): ReaderCaptureResult {
        val origin = baseUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
            ?: throw IllegalStateException("EchoManga: la URL base no es válida.")
        val siteHost = baseUrl.toHttpUrlOrNull()?.host.orEmpty()
        val saveBridge = randomBridgeName()
        val doneBridge = randomBridgeName()
        val saver = Executors.newSingleThreadExecutor()
        val savedPages = mutableListOf<String>()
        var diagnostics = ""

        return try {
            runWebView<ReaderCaptureResult>(timeout = 4.minutes) {
                javaScriptEnabled = true
                domStorageEnabled = true
                blockImages = false
                headers["User-Agent"]?.let { userAgent = it }

                // Proxy GETs through the source client so the WebView and Mihon share cookies,
                // browser headers and the same redirect handling.
                interceptRequest { request -> proxyRequest(request, client) }

                webMessageBridge(saveBridge, setOf(origin)) { message ->
                    saver.execute {
                        when {
                            message.startsWith("URL:") -> {
                                val url = message.removePrefix("URL:").trim()
                                if (isUsableReaderImageUrl(url)) savedPages += url
                            }

                            message.startsWith("DATA:") -> {
                                val encoded = message.removePrefix("DATA:")
                                saveBase64Page(encoded, sessionTag, savedPages.size)?.let(savedPages::add)
                            }

                            message.startsWith("BINARY:") -> {
                                val encoded = message.removePrefix("BINARY:")
                                saveBinaryPages(encoded, sessionTag, savedPages)
                            }

                            message.startsWith("DIAG:") -> diagnostics = message.removePrefix("DIAG:").take(1800)
                        }
                    }
                }

                webMessageBridge(doneBridge, setOf(origin)) { message ->
                    saver.execute {
                        val endDetail = message.take(600)
                        val combined = listOf(diagnostics, endDetail).filter { it.isNotBlank() }.joinToString(" | ")
                        resolve(ReaderCaptureResult(savedPages.toList(), combined))
                    }
                }

                injectAtDocumentStart(readerHookScript(saveBridge), setOf(origin))

                onPageStarted { url ->
                    val host = url.toHttpUrlOrNull()?.host.orEmpty()
                    if (isCuttyHost(host)) {
                        // Keep the shortener's own check inside Mihon. This does not skip it:
                        // the user must complete whatever verification the site requires.
                        if (!showToUser()) {
                            reject(IOException("EchoManga: Cutty requiere completar su verificación dentro de Mihon."))
                        }
                    } else if (host == siteHost || host.endsWith(".$siteHost")) {
                        hideFromUser()
                    }
                }

                onPageFinished { url ->
                    val parsed = url.toHttpUrlOrNull() ?: return@onPageFinished
                    if (parsed.host != siteHost && !parsed.host.endsWith(".$siteHost")) return@onPageFinished
                    if (parsed.encodedPath.trimEnd('/') != chapterUrl.toHttpUrlOrNull()?.encodedPath?.trimEnd('/')) return@onPageFinished
                    evaluateJs(readerDriverScript(saveBridge, doneBridge))
                }

                loadUrl(chapterUrl)
            }
        } finally {
            saver.shutdown()
            if (!saver.awaitTermination(8, TimeUnit.SECONDS)) saver.shutdownNow()
        }
    }

    private fun chapterReaderUrl(chapter: SChapter): String {
        val url = absoluteUrl(chapter.url).toHttpUrlOrNull()
            ?: throw IllegalStateException("EchoManga: la URL del capítulo no es válida.")
        val host = baseUrl.toHttpUrlOrNull()?.host ?: return url.toString()
        if (url.host != host && !url.host.endsWith(".$host")) {
            throw IllegalStateException("EchoManga: el enlace del capítulo salió del dominio de la fuente.")
        }
        return url.toString()
    }

    override fun getImageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: page.url
            ?: throw IllegalStateException("EchoManga: página sin URL de imagen.")
        val referer = page.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: "$baseUrl/"
        return Request.Builder()
            .url(imageUrl)
            .headers(headers.newBuilder().set("Referer", referer).build())
            .build()
    }

    private val pageCacheDir: File
        get() = File(applicationContext.cacheDir, "echomanga-reader").apply { mkdirs() }

    private fun pageFile(sessionTag: String, index: Int, extension: String): File =
        File(pageCacheDir, "$sessionTag-$index.$extension")

    private fun makeSessionTag(chapterUrl: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(chapterUrl.toByteArray(Charsets.UTF_8))
        val prefix = digest.take(6).joinToString("") { "%02x".format(it) }
        return "$CACHE_FILE_PREFIX$prefix-${System.currentTimeMillis()}"
    }

    private fun randomBridgeName(): String {
        val chars = ('a'..'z') + ('A'..'Z')
        return (1..14).map { chars.random() }.joinToString("")
    }

    private fun saveBase64Page(encoded: String, sessionTag: String, index: Int): String? = runCatching {
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        savePageBytes(bytes, sessionTag, index)
    }.getOrNull()

    private fun savePageBytes(bytes: ByteArray, sessionTag: String, index: Int): String? {
        val (extension, _) = imageType(bytes) ?: return null
        val file = pageFile(sessionTag, index, extension)
        val part = File(file.path + ".part")
        return runCatching {
            part.writeBytes(bytes)
            if (!part.renameTo(file)) {
                part.delete()
                throw IOException("No se pudo guardar una página del lector.")
            }
            "https://$CACHE_HOST/${file.name}"
        }.getOrNull()
    }

    private fun saveBinaryPages(encoded: String, sessionTag: String, output: MutableList<String>) {
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return
        if (imageType(bytes) != null) {
            savePageBytes(bytes, sessionTag, output.size)?.let(output::add)
            return
        }

        // Some readers package several source images into a ZIP or gzip response.
        val pagesBefore = output.size
        runCatching {
            val zip = ZipInputStream(ByteArrayInputStream(bytes))
            zip.use { input ->
                var entry = input.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && isImageFileName(entry.name)) {
                        val pageBytes = input.readBytes()
                        savePageBytes(pageBytes, sessionTag, output.size)?.let(output::add)
                    }
                    input.closeEntry()
                    entry = input.nextEntry
                }
            }
        }
        if (output.size == pagesBefore && bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            runCatching {
                val unpacked = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                savePageBytes(unpacked, sessionTag, output.size)?.let(output::add)
            }
        }
    }

    private fun imageType(bytes: ByteArray): Pair<String, String>? {
        if (bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()) {
            return "jpg" to "image/jpeg"
        }
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4e.toByte() && bytes[3] == 0x47.toByte()) {
            return "png" to "image/png"
        }
        if (bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP") {
            return "webp" to "image/webp"
        }
        if (bytes.size >= 6 && (String(bytes, 0, 6, Charsets.US_ASCII) == "GIF87a" || String(bytes, 0, 6, Charsets.US_ASCII) == "GIF89a")) {
            return "gif" to "image/gif"
        }
        if (bytes.size >= 12 && String(bytes, 4, 8, Charsets.US_ASCII).contains("ftypavif")) {
            return "avif" to "image/avif"
        }
        return null
    }

    private fun mimeTypeForFile(file: File): String = when (file.extension.lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "avif" -> "image/avif"
        else -> "image/jpeg"
    }

    private fun isImageFileName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "avif")

    private fun isUsableReaderImageUrl(value: String): Boolean {
        val url = value.toHttpUrlOrNull() ?: return false
        if (url.scheme != "https" && url.scheme != "http") return false
        if (url.host == CACHE_HOST) return false
        val lower = url.encodedPath.lowercase()
        if (lower.endsWith(".svg")) return false
        return listOf("logo", "avatar", "banner", "profile", "icon", "placeholder", "discord", "google")
            .none { it in lower }
    }

    private fun isCuttyHost(host: String): Boolean =
        host == "cutty.com" || host.endsWith(".cutty.com") ||
            host == "cutty.io" || host.endsWith(".cutty.io")

    private fun sweepPageCache() {
        val cutoff = System.currentTimeMillis() - 24.hours.inWholeMilliseconds
        pageCacheDir.listFiles()?.forEach { file ->
            if (file.name.startsWith(CACHE_FILE_PREFIX) && file.lastModified() < cutoff) file.delete()
        }
    }

    private data class ReaderCaptureResult(
        val pages: List<String>,
        val diagnostics: String,
    )

    private suspend fun fetchDocument(url: String): Document =
        client.get(url, Fetch.DOCUMENT).asJsoup()

    private fun parseMangaList(document: Document): MangasPage {
        val mangasByUrl = linkedMapOf<String, SManga>()

        for (anchor in document.select("a[href*=/manga/]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val path = relativePath(href)
            if (!path.startsWith("/manga/") || path.trimEnd('/') == "/manga") continue

            val card = anchor.closest(
                "article, .manga-item, .manga-card, .item, .page-item-detail",
            ) ?: anchor.parent()
            val image = anchor.selectFirst("img") ?: card?.selectFirst("img")

            val title = sequenceOf(
                anchor.attr("title"),
                image?.attr("alt").orEmpty(),
                image?.attr("title").orEmpty(),
                anchor.text(),
                card?.text().orEmpty(),
            ).firstOrNull { it.isNotBlank() } ?: continue

            val coverUrl = image?.let(::imageAttributeUrl).orEmpty()
            mangasByUrl.putIfAbsent(
                path,
                SManga(
                    url = path,
                    title = title.trim(),
                    thumbnailUrl = coverUrl.ifBlank { null },
                ),
            )
        }

        val hasNextPage = document.selectFirst(
            "a[rel=next], .pagination a.next, a.next",
        ) != null

        return MangasPage(mangasByUrl.values.toList(), hasNextPage)
    }

    private fun parseMangaDetails(
        document: Document,
        mangaUrl: String,
        fallbackTitle: String = "",
    ): SManga {
        val title = firstText(
            document,
            "h1.entry-title",
            ".post-title h1",
            ".manga-title",
            "main h1",
            "h1",
        ).ifBlank { fallbackTitle }

        if (title.isBlank()) {
            throw IllegalStateException(
                "EchoManga: no se pudo identificar el título del manga en su ficha.",
            )
        }

        val coverElement = document.selectFirst(
            ".summary_image img, .summary-image img, .manga-poster img, " +
                ".poster img, .wp-post-image, meta[property=og:image]",
        )
        val coverUrl = if (coverElement?.tagName() == "meta") {
            coverElement.attr("content")
        } else {
            coverElement?.let(::imageAttributeUrl).orEmpty()
        }

        val description = firstText(
            document,
            ".summary__content",
            ".description-summary",
            ".manga-excerpt",
            ".entry-content",
            "meta[property=og:description]",
        ).ifBlank {
            document.selectFirst("meta[property=og:description]")
                ?.attr("content")
                .orEmpty()
        }

        val genres = document.select(
            ".genres-content a, .manga-tags a, .genres a, " +
                ".manga-genre a, a[rel=tag]",
        ).map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val pageText = document.text().lowercase()
        val mangaStatus = when {
            "completed" in pageText ||
                "completado" in pageText ||
                "finalizado" in pageText -> SManga.Status.COMPLETED

            "ongoing" in pageText ||
                "en emisión" in pageText ||
                "en emision" in pageText ||
                "en curso" in pageText -> SManga.Status.ONGOING

            else -> SManga.Status.UNKNOWN
        }

        return SManga(
            url = mangaUrl,
            title = title.trim(),
            thumbnailUrl = coverUrl.ifBlank { null },
            author = firstText(
                document,
                ".author-content a",
                ".author a",
                ".author",
            ).ifBlank { null },
            artist = firstText(
                document,
                ".artist-content a",
                ".artist a",
                ".artist",
            ).ifBlank { null },
            status = mangaStatus,
            description = description.ifBlank { null },
            genre = genres.joinToString(),
        ).apply {
            initialized = true
        }
    }

    /**
     * EchoManga exposes chapter data through a paginated JSON endpoint.
     * The slug is derived from the manga URL, so this works for every manga
     * rather than being tied to one hard-coded title.
     */
    private suspend fun fetchChapterList(mangaUrl: String): List<SChapter> {
        val mangaSlug = mangaUrl.trimEnd('/').substringAfterLast('/')
        if (mangaSlug.isBlank()) return emptyList()

        val encodedSlug = URLEncoder.encode(mangaSlug, Charsets.UTF_8.name())
        val referer = absoluteUrl(mangaUrl)
        val chaptersByUrl = linkedMapOf<String, SChapter>()
        var page = 1
        var hasMore: Boolean

        do {
            val apiUrl = buildString {
                append(baseUrl.trimEnd('/'))
                append("/api/manga-detail?slug=")
                append(encodedSlug)
                append("&page=")
                append(page)
                append("&pageSize=12&order=newest")
            }

            val response = client.get(apiUrl, Fetch.XHR.from(referer))
                .parseAs<JsonObject>()

            val items = response["items"]?.jsonArray ?: JsonArray(emptyList())
            for (item in items) {
                val chapter = item.jsonObject
                val chapterUrl = chapter["url"]?.jsonPrimitive?.contentOrNull
                    ?: continue
                val path = relativePath(chapterUrl)
                if (!path.startsWith("/manga/$mangaSlug/")) continue

                // Use the API's clean name (e.g. "Capítulo 9"), not relativeTime.
                val chapterName = chapter["name"]?.jsonPrimitive?.contentOrNull
                    ?.trim()
                    .orEmpty()
                if (chapterName.isBlank()) continue

                chaptersByUrl.putIfAbsent(
                    path,
                    SChapter(
                        url = path,
                        name = chapterName,
                        dateUpload = 0L,
                    ),
                )
            }

            hasMore = response["hasMore"]?.jsonPrimitive?.booleanOrNull ?: false
            page++
        } while (hasMore && page <= 100)

        return chaptersByUrl.values.toList()
    }

    private fun imageAttributeUrl(image: Element): String {
        val attributes = listOf(
            "data-src",
            "data-lazy-src",
            "data-original-src",
            "data-original",
            "data-lazy",
            "data-url",
            "src",
        )

        for (attribute in attributes) {
            val value = image.attr(attribute).trim()
            if (value.isBlank() || value.startsWith("data:image", ignoreCase = true)) {
                continue
            }

            val absolute = image.absUrl(attribute)
            if (absolute.isNotBlank()) return absolute
            if (
                value.startsWith("http://", ignoreCase = true) ||
                value.startsWith("https://", ignoreCase = true)
            ) {
                return value
            }
            if (value.startsWith("//")) return "https:$value"
        }

        val srcset = sequenceOf(
            image.attr("data-srcset"),
            image.attr("data-lazy-srcset"),
            image.attr("srcset"),
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        // Elegir la variante de mayor resolución disponible en srcset.
        val candidate = srcset.split(',')
            .map { entry ->
                val parts = entry.trim().split(Regex("\\s+"))
                val descriptor = parts.getOrNull(1).orEmpty()
                val score = descriptor.removeSuffix("w").toIntOrNull()
                    ?: descriptor.removeSuffix("x").toDoubleOrNull()?.times(1000)?.toInt()
                    ?: 0
                parts.firstOrNull().orEmpty() to score
            }
            .filter { it.first.isNotBlank() }
            .maxByOrNull { it.second }
            ?.first

        return candidate?.let {
            runCatching { URI(image.baseUri()).resolve(it).toString() }
                .getOrDefault(it)
        }.orEmpty()
    }

    private fun looksLikePageImage(url: String): Boolean {
        val cleanUrl = url.substringBefore('?').lowercase()
        return cleanUrl.endsWith(".jpg") ||
            cleanUrl.endsWith(".jpeg") ||
            cleanUrl.endsWith(".png") ||
            cleanUrl.endsWith(".webp") ||
            cleanUrl.endsWith(".avif") ||
            cleanUrl.endsWith(".gif") ||
            // Algunos CDN sirven imágenes mediante rutas sin extensión.
            (
                (url.startsWith("https://") || url.startsWith("http://")) &&
                    !cleanUrl.endsWith(".svg")
                )
    }

    private fun firstText(document: Document, vararg selectors: String): String {
        for (selector in selectors) {
            val element = document.selectFirst(selector) ?: continue
            val value = if (element.tagName() == "meta") {
                element.attr("content")
            } else {
                element.text()
            }
            if (value.isNotBlank()) return value.trim()
        }
        return ""
    }

    private fun absoluteUrl(pathOrUrl: String): String = when {
        pathOrUrl.startsWith("https://", ignoreCase = true) ||
            pathOrUrl.startsWith("http://", ignoreCase = true) -> pathOrUrl

        pathOrUrl.startsWith("//") -> "https:$pathOrUrl"
        else -> "${baseUrl.trimEnd('/')}/${pathOrUrl.trimStart('/')}"
    }

    private fun relativePath(urlOrPath: String): String {
        val parsedUrl = absoluteUrl(urlOrPath).toHttpUrlOrNull() ?: return ""
        val sourceHost = baseUrl.toHttpUrlOrNull()?.host ?: return ""
        if (!parsedUrl.host.equals(sourceHost, ignoreCase = true)) return ""
        return parsedUrl.encodedPath
    }

    private fun readerHookScript(saveBridge: String): String = READER_HOOK_SCRIPT
        .replace("__PAGE_BRIDGE__", saveBridge)

    private fun readerDriverScript(saveBridge: String, doneBridge: String): String = READER_DRIVER_SCRIPT
        .replace("__PAGE_BRIDGE__", saveBridge)
        .replace("__DONE_BRIDGE__", doneBridge)

    private companion object {
        private const val CACHE_HOST = "echomanga-cache.local"
        private const val CACHE_FILE_PREFIX = "echomanga-"
        private val CACHE_FILE_REGEX = Regex("""echomanga-[a-f0-9]{12}-\d+-\d+\.(jpg|png|webp|gif|avif)""")

        /** Captures the final canvas and blob URL that EchoManga paints into the reader. */
        private val READER_HOOK_SCRIPT = """
            (function(){
                if (window.__echoMangaHooksInstalled) return;
                window.__echoMangaHooksInstalled = true;
                window.__echoMangaDrawn = new WeakMap();
                window.__echoMangaCanvases = [];
                window.__echoMangaLastDraw = 0;
                var drawNumber = 0;

                // Keep references to closed shadow roots while preserving the page-visible
                // shadowRoot === null behavior for roots created with mode:'closed'.
                try {
                    var closedRoots = new WeakMap();
                    var originalAttach = Element.prototype.attachShadow;
                    var descriptor = Object.getOwnPropertyDescriptor(Element.prototype, 'shadowRoot');
                    var originalGetter = descriptor && descriptor.get;
                    Element.prototype.attachShadow = function(init){
                        var requestedMode = init && init.mode ? init.mode : 'open';
                        var options = {};
                        if (init) Object.keys(init).forEach(function(key){ options[key] = init[key]; });
                        options.mode = 'open';
                        var shadow = originalAttach.call(this, options);
                        if (requestedMode === 'closed') closedRoots.set(this, shadow);
                        return shadow;
                    };
                    Object.defineProperty(Element.prototype, 'shadowRoot', {
                        configurable: true,
                        get: function(){
                            if (closedRoots.has(this)) return null;
                            return originalGetter ? originalGetter.call(this) : null;
                        }
                    });
                    window.__echoMangaShadowRootFor = function(element){
                        try {
                            if (closedRoots.has(element)) return closedRoots.get(element);
                            return originalGetter ? originalGetter.call(element) : element.shadowRoot;
                        } catch(e) { return null; }
                    };
                } catch(e) {
                    window.__echoMangaShadowHookError = String(e);
                }

                // A lot of modern readers turn the binary page response into a blob URL and
                // draw that blob into a canvas. Remember which blob was last painted into each
                // canvas so the Kotlin side can save the actual decoded image.
                try {
                    var originalDrawImage = CanvasRenderingContext2D.prototype.drawImage;
                    CanvasRenderingContext2D.prototype.drawImage = function(image){
                        try {
                            var source = image && typeof image.src === 'string' ? image.src : '';
                            var canvas = this.canvas;
                            var list = window.__echoMangaCanvases;
                            var existing = list.findIndex(function(item){ return item.canvas === canvas; });
                            if (existing >= 0) list.splice(existing, 1);
                            var item = { canvas: canvas, src: source, seq: ++drawNumber };
                            list.push(item);
                            if (list.length > 20) list.shift();
                            window.__echoMangaDrawn.set(canvas, item);
                            window.__echoMangaLastDraw = Date.now();
                        } catch(e) {}
                        return originalDrawImage.apply(this, arguments);
                    };
                } catch(e) {}

                window.__echoMangaApi = {
                    prefetch: '', streamCount: 0, streamLength: 0,
                    streamMime: '', streamHex: '', streamError: ''
                };

                function pathOf(value){
                    try { return new URL(value, location.href).pathname; }
                    catch(e) { return String(value || ''); }
                }
                function hexHead(buffer){
                    var bytes = new Uint8Array(buffer);
                    return Array.from(bytes.slice(0, 32)).map(function(byte){
                        return byte.toString(16).padStart(2, '0');
                    }).join(' ');
                }
                function base64Of(buffer){
                    var bytes = new Uint8Array(buffer);
                    var binary = '';
                    for (var offset = 0; offset < bytes.length; offset += 0x8000) {
                        binary += String.fromCharCode.apply(null, bytes.subarray(offset, offset + 0x8000));
                    }
                    return btoa(binary);
                }
                function isImage(buffer, mime){
                    var bytes = new Uint8Array(buffer);
                    if ((mime || '').toLowerCase().indexOf('image/') === 0) return true;
                    if (bytes.length >= 3 && bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255) return true;
                    if (bytes.length >= 8 && bytes[0] === 137 && bytes[1] === 80 && bytes[2] === 78 && bytes[3] === 71) return true;
                    if (bytes.length >= 12 && String.fromCharCode.apply(null, bytes.slice(0, 4)) === 'RIFF' && String.fromCharCode.apply(null, bytes.slice(8, 12)) === 'WEBP') return true;
                    if (bytes.length >= 6 && ['GIF87a','GIF89a'].indexOf(String.fromCharCode.apply(null, bytes.slice(0, 6))) >= 0) return true;
                    if (bytes.length >= 12 && String.fromCharCode.apply(null, bytes.slice(4, 12)).indexOf('ftypavif') >= 0) return true;
                    return false;
                }
                function sendBinary(buffer, mime){
                    var api = window.__echoMangaApi;
                    var bytes = new Uint8Array(buffer);
                    api.streamCount++;
                    api.streamLength = bytes.length;
                    api.streamMime = mime || 'application/octet-stream';
                    api.streamHex = hexHead(buffer);
                    if (bytes.length <= 2000000 && (isImage(buffer, mime) || (bytes[0] === 80 && bytes[1] === 75))) {
                        try { window['__PAGE_BRIDGE__'].postMessage('BINARY:' + base64Of(buffer)); } catch(e) {}
                    }
                }
                function inspectResponse(url, response){
                    var path = pathOf(url);
                    if (path.indexOf('/api/reader-prefetch') >= 0) {
                        response.clone().text().then(function(text){
                            window.__echoMangaApi.prefetch = text.slice(0, 1200);
                        }).catch(function(error){ window.__echoMangaApi.streamError = String(error); });
                    }
                    if (path.indexOf('/api/reader-stream') >= 0) {
                        response.clone().arrayBuffer().then(function(buffer){
                            sendBinary(buffer, response.headers.get('content-type'));
                        }).catch(function(error){ window.__echoMangaApi.streamError = String(error); });
                    }
                }
                try {
                    var originalFetch = window.fetch;
                    window.fetch = function(){
                        var args = arguments;
                        var url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                        return originalFetch.apply(this, args).then(function(response){
                            inspectResponse(url || response.url, response);
                            return response;
                        });
                    };
                } catch(e) {}

                try {
                    var originalOpen = XMLHttpRequest.prototype.open;
                    var originalSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.open = function(method, url){
                        this.__echoMangaUrl = url;
                        return originalOpen.apply(this, arguments);
                    };
                    XMLHttpRequest.prototype.send = function(){
                        var xhr = this;
                        xhr.addEventListener('load', function(){
                            var path = pathOf(xhr.__echoMangaUrl);
                            if (path.indexOf('/api/reader-prefetch') >= 0) {
                                try { window.__echoMangaApi.prefetch = String(xhr.responseText || '').slice(0, 1200); } catch(e) {}
                            }
                            if (path.indexOf('/api/reader-stream') >= 0) {
                                try {
                                    var response = xhr.response;
                                    if (response instanceof ArrayBuffer) sendBinary(response, xhr.getResponseHeader('content-type'));
                                    else if (response instanceof Blob) response.arrayBuffer().then(function(buffer){ sendBinary(buffer, response.type || xhr.getResponseHeader('content-type')); });
                                    else if (typeof xhr.responseText === 'string') {
                                        var buffer = new TextEncoder().encode(xhr.responseText).buffer;
                                        sendBinary(buffer, xhr.getResponseHeader('content-type'));
                                    }
                                } catch(e) { window.__echoMangaApi.streamError = String(e); }
                            }
                        });
                        return originalSend.apply(this, arguments);
                    };
                } catch(e) {}
            })();
        """.trimIndent()

        /** Scans reader images and canvases while moving through lazy-loaded or paginated pages. */
        private val READER_DRIVER_SCRIPT = """
            (async function(){
                if (window.__echoMangaDriverStarted) return;
                window.__echoMangaDriverStarted = true;
                var sleep = function(ms){ return new Promise(function(resolve){ setTimeout(resolve, ms); }); };
                var sent = new Set();
                var startAt = Date.now();
                var idle = 0;
                var navAttempts = 0;
                var lastPageMarker = '';
                var totalCaptured = 0;
                var canvasFailures = 0;
                var rootSelectors = [
                    '#reader', '#chapter-reader', '.reader', '.reader-area',
                    '.reading-content', '.chapter-content', '.chapter-images', '.pages',
                    '[id*=reader]', '[class*=reader]'
                ];
                function sendUrl(url){
                    if (!url || sent.has('u:' + url)) return false;
                    sent.add('u:' + url);
                    window['__PAGE_BRIDGE__'].postMessage('URL:' + url);
                    totalCaptured++;
                    return true;
                }
                function sendData(dataUri, key){
                    if (!dataUri || dataUri.indexOf('data:image/') !== 0 || sent.has('d:' + key)) return false;
                    sent.add('d:' + key);
                    window['__PAGE_BRIDGE__'].postMessage('DATA:' + dataUri.substring(dataUri.indexOf(',') + 1));
                    totalCaptured++;
                    return true;
                }
                function findRoot(){
                    var found = [];
                    for (var i = 0; i < rootSelectors.length; i++) {
                        try {
                            var node = document.querySelector(rootSelectors[i]);
                            if (node && found.indexOf(node) < 0) found.push(node);
                        } catch(e) {}
                    }
                    return found.sort(function(a,b){
                        var ac = a.querySelectorAll('img,canvas').length;
                        var bc = b.querySelectorAll('img,canvas').length;
                        return (bc * 100000 + b.scrollHeight) - (ac * 100000 + a.scrollHeight);
                    })[0] || document.querySelector('main') || document.body;
                }
                function gather(root){
                    var out = [];
                    var seenRoots = new Set();
                    function walk(node){
                        if (!node || seenRoots.has(node)) return;
                        seenRoots.add(node);
                        if (node.nodeType === 1 && (node.tagName === 'IMG' || node.tagName === 'CANVAS')) out.push(node);
                        var children = node.children || [];
                        for (var i = 0; i < children.length; i++) {
                            var child = children[i];
                            walk(child);
                            try {
                                var shadow = window.__echoMangaShadowRootFor ? window.__echoMangaShadowRootFor(child) : child.shadowRoot;
                                if (shadow) walk(shadow);
                            } catch(e) {}
                        }
                    }
                    walk(root);
                    return out;
                }
                function imageUrl(img){
                    var values = [img.currentSrc, img.getAttribute('data-src'), img.getAttribute('data-lazy-src'), img.getAttribute('data-original'), img.getAttribute('data-url'), img.getAttribute('src')];
                    for (var i = 0; i < values.length; i++) {
                        if (!values[i]) continue;
                        try { return new URL(values[i], location.href).href; } catch(e) {}
                    }
                    return '';
                }
                function isNoiseImage(el, url){
                    var text = (url + ' ' + (el.alt || '') + ' ' + (el.className || '') + ' ' + (el.id || '')).toLowerCase();
                    return /(logo|avatar|banner|profile|icon|placeholder|discord|google|cover-thumbnail)/.test(text) || /\\.svg([?#]|$)/i.test(url);
                }
                function dataUriFromBlobUrl(url){
                    return fetch(url).then(function(response){ return response.blob(); }).then(function(blob){
                        return new Promise(function(resolve, reject){
                            var reader = new FileReader();
                            reader.onload = function(){ resolve(reader.result); };
                            reader.onerror = reject;
                            reader.readAsDataURL(blob);
                        });
                    });
                }
                function currentScroller(root){
                    var docRoot = document.scrollingElement || document.documentElement;
                    var candidates = [];
                    try {
                        Array.from(root.querySelectorAll('*')).forEach(function(el){
                            var style = getComputedStyle(el);
                            if (/(auto|scroll)/.test(style.overflowY) && el.scrollHeight > el.clientHeight + 120) candidates.push(el);
                        });
                    } catch(e) {}
                    candidates.sort(function(a,b){ return (b.scrollHeight-b.clientHeight)-(a.scrollHeight-a.clientHeight); });
                    return candidates[0] || (root.scrollHeight > root.clientHeight + 120 ? root : docRoot);
                }
                function findPageSelect(root){
                    var selector = 'select#pages, select[name=page], select[id*=page], select[name*=page]';
                    return root.querySelector(selector) || document.querySelector(selector);
                }
                function findNext(root){
                    var selectors = [
                        '#block-right', '#reader-next', '#next-page', '#nextPage',
                        '.reader-next', '.page-next', '.next-page', '[data-action=next-page]',
                        '[data-page-next]', 'button[aria-label*=\\"next page\\" i]',
                        'button[title*=\\"next page\\" i]', 'button[aria-label*=\\"siguiente pagina\\" i]',
                        'button[title*=\\"siguiente pagina\\" i]',
                        'button[id*=next i]', 'a[id*=next i]', '[class*=page-next i]',
                        '[class*=reader-next i]'
                    ];
                    var roots = root === document ? [document] : [root, document];
                    for (var r = 0; r < roots.length; r++) {
                        for (var i = 0; i < selectors.length; i++) {
                            var element = roots[r].querySelector(selectors[i]);
                            if (element && !element.disabled && element.getAttribute('aria-disabled') !== 'true') return element;
                        }
                    }
                    return null;
                }
                function readerMarker(root){
                    var select = findPageSelect(root);
                    if (select) return 'select:' + select.selectedIndex + '/' + select.options.length;
                    var current = root.querySelector('[aria-current=page], .current-page, .page-current, [class*=page-number]')
                        || document.querySelector('[aria-current=page], .current-page, .page-current, [class*=page-number]');
                    if (current) return 'label:' + (current.textContent || '').trim();
                    var drawn = window.__echoMangaCanvases || [];
                    if (drawn.length) {
                        var last = drawn[drawn.length - 1];
                        return 'canvas:' + last.seq + ':' + last.src;
                    }
                    var canvas = root.querySelector('canvas');
                    var meta = canvas && window.__echoMangaDrawn ? window.__echoMangaDrawn.get(canvas) : null;
                    if (meta) return 'canvas:' + meta.seq + ':' + meta.src;
                    var img = root.querySelector('img') || document.querySelector('#reader img, #chapter-reader img, [class*=reader] img');
                    return 'img:' + (img ? imageUrl(img) : 'none');
                }
                async function captureElements(root){
                    var elements = gather(root);
                    var added = 0;
                    for (var i = 0; i < elements.length; i++) {
                        var el = elements[i];
                        if (el.tagName === 'IMG') {
                            var url = imageUrl(el);
                            if (!url || isNoiseImage(el, url)) continue;
                            var width = el.naturalWidth || el.width || 0;
                            var height = el.naturalHeight || el.height || 0;
                            if ((width > 0 && width < 120) || (height > 0 && height < 120)) continue;
                            if (url.indexOf('blob:') === 0 || url.indexOf('data:image/') === 0) {
                                var key = 'blob:' + url;
                                if (!sent.has('d:' + key)) {
                                    try {
                                        var data = url.indexOf('data:image/') === 0 ? url : await dataUriFromBlobUrl(url);
                                        if (sendData(data, key)) added++;
                                    } catch(e) {}
                                }
                            } else if (url.indexOf('http://') === 0 || url.indexOf('https://') === 0) {
                                if (sendUrl(url)) added++;
                            }
                        } else if (el.tagName === 'CANVAS') {
                            var cw = el.width || el.clientWidth || 0;
                            var ch = el.height || el.clientHeight || 0;
                            if (cw < 100 || ch < 100) continue;
                            var drawn = window.__echoMangaDrawn ? window.__echoMangaDrawn.get(el) : null;
                            if (drawn && drawn.src && drawn.src.indexOf('blob:') === 0) {
                                var blobKey = 'canvas-blob:' + drawn.src;
                                if (!sent.has('d:' + blobKey)) {
                                    try {
                                        var blobData = await dataUriFromBlobUrl(drawn.src);
                                        if (sendData(blobData, blobKey)) { added++; continue; }
                                    } catch(e) {}
                                }
                            }
                            var seq = drawn ? drawn.seq : 0;
                            if (drawn && Date.now() - (window.__echoMangaLastDraw || 0) < 300) continue;
                            try {
                                var canvasData = el.toDataURL('image/jpeg', 0.92);
                                var canvasKey = 'canvas:' + cw + 'x' + ch + ':' + seq + ':' + canvasData.length + ':' + canvasData.substring(0,80) + ':' + canvasData.slice(-80);
                                if (sendData(canvasData, canvasKey)) added++;
                            } catch(e) { canvasFailures++; }
                        }
                    }
                    return added;
                }

                var root = null;
                for (var wait = 0; wait < 60; wait++) {
                    root = findRoot();
                    if (root && (root.querySelectorAll('img,canvas').length > 0 || (window.__echoMangaCanvases || []).length > 0)) break;
                    await sleep(250);
                }
                if (!root) root = document.body;

                while (Date.now() - startAt < 175000) {
                    var added = await captureElements(root);
                    if (added > 0) idle = 0;
                    else idle++;

                    var scroller = currentScroller(root);
                    var maxScroll = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
                    var atBottom = scroller.scrollTop + scroller.clientHeight >= maxScroll - 12;
                    if (!atBottom && maxScroll > 0) {
                        var step = Math.max(300, Math.floor((scroller.clientHeight || window.innerHeight) * 0.75));
                        scroller.scrollTop = Math.min(scroller.scrollTop + step, maxScroll);
                        if (scroller === (document.scrollingElement || document.documentElement)) window.scrollTo(0, scroller.scrollTop);
                    } else if (idle >= 2) {
                        var select = findPageSelect(root);
                        if (select && select.selectedIndex < select.options.length - 1 && navAttempts < 500) {
                            var oldIndex = select.selectedIndex;
                            select.selectedIndex = oldIndex + 1;
                            select.dispatchEvent(new Event('change', { bubbles: true }));
                            navAttempts++;
                            scroller.scrollTop = 0;
                            idle = 0;
                        } else {
                            var next = findNext(root);
                            var marker = readerMarker(root);
                            if (next && navAttempts < 500 && marker !== lastPageMarker) {
                                next.click();
                                navAttempts++;
                                lastPageMarker = marker;
                                scroller.scrollTop = 0;
                                idle = 0;
                            }
                        }
                    }

                    if (atBottom && idle >= 10) break;
                    await sleep(450);
                }

                // One final pass after the last scroll/navigation and give the site time to finish
                // its page-stream conversion before returning the list to Kotlin.
                await sleep(900);
                await captureElements(root);
                var api = window.__echoMangaApi || {};
                var diag = {
                    host: location.hostname,
                    path: location.pathname,
                    title: document.title,
                    pagesCaptured: totalCaptured,
                    canvasCount: gather(root).filter(function(el){ return el.tagName === 'CANVAS'; }).length,
                    canvasFailures: canvasFailures,
                    shadowHookError: window.__echoMangaShadowHookError || '',
                    prefetch: api.prefetch || '',
                    streamCount: api.streamCount || 0,
                    streamLength: api.streamLength || 0,
                    streamMime: api.streamMime || '',
                    streamHex: api.streamHex || '',
                    streamError: api.streamError || ''
                };
                try { window['__DONE_BRIDGE__'].postMessage(JSON.stringify(diag)); } catch(e) {}
            })();
        """.trimIndent()
    }

}
