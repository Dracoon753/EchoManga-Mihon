package eu.kanade.tachiyomi.extension.es.echomanga

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.fetch
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.WebViewTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.io.IOException
import keiyoushi.utils.tryParse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Instant
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds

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
        rateLimit(permits = 2, period = 1.seconds)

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
        val encodedQuery = URLEncoder.encode(query, Charsets.UTF_8.name())
        val url = if (page <= 1) {
            "$baseUrl/?s=$encodedQuery"
        } else {
            "$baseUrl/page/$page/?s=$encodedQuery"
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

        // Los detalles siguen viniendo de la ficha web; los capítulos se leen
        // del endpoint JSON paginado que EchoManga publica para cada manga.
        val updatedManga = if (fetchDetails) {
            parseMangaDetails(fetchDocument(absoluteUrl(manga.url)), manga.url, manga.title)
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

    override fun getChapterUrl(chapter: SChapter): String = chapterReaderUrl(chapter.url)

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        // Mihon can retain chapter URLs created by older extension versions.
        // Normalize those saved /manga/.../... routes before opening the reader.
        val chapterUrl = chapterReaderUrl(chapter.url)

        // Prefer the site's rendered reader. The static HTML request is only a
        // fallback, avoiding a second full chapter load on the normal path.
        val renderedImages = try {
            collectRenderedImages(chapterUrl)
        } catch (e: WebViewTimeoutException) {
            emptyList()
        } catch (e: CancellationException) {
            throw e
        }

        val imageUrls = (
            if (renderedImages.isNotEmpty()) {
                renderedImages
            } else {
                extractReaderImages(fetchDocument(chapterUrl))
            }
            )
            .filter { it.startsWith("https://") || it.startsWith("http://") }
            .distinct()

        if (imageUrls.isEmpty()) {
            throw IOException(
                "EchoManga: no se encontraron imágenes públicas en el lector. " +
                    "Puede que el sitio exija completar su validación en la web.",
            )
        }

        return imageUrls.mapIndexed { index, imageUrl ->
            Page(index, url = chapterUrl, imageUrl = imageUrl)
        }
    }

    // EchoManga's image host may require the actual chapter as its Referer.
    override fun getImageRequest(page: Page): Request =
        super.getImageRequest(page).newBuilder()
            .fetch(Fetch.IMAGE.from(page.url))
            .build()

    /**
     * Uses the normal page renderer and scrolls through the reader so lazy-loaded
     * and virtualized page images have a chance to appear in the DOM.
     * It only collects direct HTTP(S) image URLs; it does not decode stream data.
     */
    private suspend fun collectRenderedImages(chapterUrl: String): List<String> {
        val expectedHost = baseUrl.toHttpUrlOrNull()?.host
            ?: throw IOException("EchoManga: host base inválido.")

        var previousCount = -1
        var stableAtBottom = 0

        return runWebView<List<String>>(timeout = 25.seconds) {
            domStorageEnabled = true
            userAgent = headers["User-Agent"] ?: ""

            onReceivedError { request, error ->
                if (request.isForMainFrame) {
                    reject(IOException("EchoManga: error al abrir el lector (" + error.errorCode + ")."))
                }
            }

            poll(300.milliseconds) {
                evaluateJs(READER_SCROLL_SCRIPT) { result ->
                    val state = runCatching {
                        result.parseAs<String>().parseAs<ReaderScrollState>()
                    }.getOrNull() ?: return@evaluateJs

                    if (state.host.isNotBlank() && state.host != expectedHost && !state.host.endsWith(".$expectedHost")) {
                        reject(IOException("EchoManga: el sitio redirigió a una validación externa. Complétala en la web y vuelve a abrir el capítulo."))
                        return@evaluateJs
                    }
                    if (state.path.isNotBlank() && !state.path.startsWith("/leer/")) {
                        reject(
                            IOException(
                                "EchoManga: la página terminó fuera del lector. " +
                                    "Ruta recibida: ${state.path}. " +
                                    "Ruta solicitada: ${chapterUrl.toHttpUrlOrNull()?.encodedPath.orEmpty()}.",
                            ),
                        )
                        return@evaluateJs
                    }
                    if (!state.readerFound) return@evaluateJs

                    val urls = state.pages
                        .filter { it.startsWith("https://") || it.startsWith("http://") }
                        .distinct()

                    if (urls.size > previousCount) {
                        previousCount = urls.size
                        stableAtBottom = 0
                    } else if (state.atBottom) {
                        stableAtBottom++
                    } else {
                        stableAtBottom = 0
                    }

                    // Canvas-only readers do not expose downloadable page URLs to Mihon.
                    // Report this distinctly instead of waiting for the full WebView timeout.
                    if (state.atBottom && stableAtBottom >= 6 && urls.size <= 1 && state.canvasCount > 0) {
                        reject(IOException("EchoManga: el lector dibuja las páginas en canvas y no publica URLs de imagen que Mihon pueda descargar."))
                        return@evaluateJs
                    }

                    // Wait for the page count to settle before accepting the rendered list.
                    if (state.atBottom && stableAtBottom >= 10 && urls.isNotEmpty()) {
                        resolve(urls)
                    }
                }
            }

            loadUrl(chapterUrl)
        }
    }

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

            val coverUrl = extractMangaCardCover(anchor, card)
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

        val coverSelectors = listOf(
            "meta[property=og:image]",
            "meta[name=twitter:image]",
            "meta[property=og:image:secure_url]",
            ".summary_image img",
            ".summary-image img",
            ".manga-poster img",
            ".poster img",
            "[class*=cover] img",
            "[class*=poster] img",
            ".wp-post-image",
            "main img",
            "[style*=background-image]",
        )
        val coverUrl = coverSelectors.asSequence()
            .mapNotNull(document::selectFirst)
            .map(::imageAttributeUrl)
            .firstOrNull(String::isNotBlank)
            .orEmpty()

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
     * Recupera los capítulos mediante la API paginada del sitio.
     * No necesita abrir cada capítulo para construir la lista.
     */
    private suspend fun fetchChapterList(mangaUrl: String): List<SChapter> {
        val mangaSlug = mangaUrl.trimEnd('/').substringAfterLast('/').substringBefore('?')
        if (mangaSlug.isBlank()) return emptyList()

        val apiBase = baseUrl.toHttpUrlOrNull()
            ?: throw IllegalStateException("EchoManga: la URL base no es válida.")

        val chapters = mutableListOf<SChapter>()
        var page = 1

        while (page <= 100) {
            val apiUrl = apiBase.newBuilder()
                .addPathSegments("api/manga-detail")
                .addQueryParameter("slug", mangaSlug)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("pageSize", "12")
                .addQueryParameter("order", "newest")
                .build()

            val payload = client.get(apiUrl, Fetch.XHR).parseAs<JsonObject>()
            val items = payload["items"] as? JsonArray
                ?: return parseChapterList(fetchDocument(absoluteUrl(mangaUrl)), mangaUrl)

            if (items.isEmpty()) break

            items.forEach { value ->
                val item = value as? JsonObject ?: return@forEach
                // The API's "url" field points to the manga-facing path.
                // EchoManga's actual reader route is /leer/{manga}/{chapter}.
                val chapterSlug = (item["slug"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    .ifBlank {
                        val rawUrl = (item["url"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                        relativePath(rawUrl).substringAfterLast('/')
                    }
                if (chapterSlug.isBlank() || !chapterSlug.matches(Regex("[A-Za-z0-9._-]+"))) return@forEach
                val chapterPath = "/leer/$mangaSlug/$chapterSlug"

                val chapterName = (item["name"] as? JsonPrimitive)?.contentOrNull
                val chapterNumber = (item["chapterNumber"] as? JsonPrimitive)
                    ?.contentOrNull
                    ?.toFloatOrNull()
                val publishedAt = (item["date"] as? JsonPrimitive)?.contentOrNull

                chapters += SChapter.create().apply {
                    url = chapterPath
                    name = chapterName?.takeIf(String::isNotBlank)
                        ?: chapterSlug.takeIf(String::isNotBlank)
                        ?: chapterPath.substringAfterLast('/')
                    if (chapterNumber != null) this.chapterNumber = chapterNumber
                    dateUpload = Instant.tryParse(publishedAt)
                }
            }

            val hasMore = (payload["hasMore"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (!hasMore) break
            page++
        }

        if (page > 100) {
            throw IllegalStateException("EchoManga: la paginación superó el límite de seguridad.")
        }

        return chapters.distinctBy { it.url }
    }

    private fun parseChapterList(
        document: Document,
        mangaUrl: String,
    ): List<SChapter> {
        val mangaSlug = mangaUrl.trimEnd('/').substringAfterLast('/')
        val chaptersByUrl = linkedMapOf<String, SChapter>()

        for (anchor in document.select("a[href*=/leer/]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val path = relativePath(href)
            if (!path.startsWith("/leer/")) continue
            if (mangaSlug.isNotBlank() && !path.contains("/leer/$mangaSlug/")) continue

            val chapterName = sequenceOf(
                anchor.text(),
                anchor.attr("title"),
            ).firstOrNull { it.isNotBlank() } ?: continue

            chaptersByUrl.putIfAbsent(
                path,
                SChapter(
                    url = path,
                    name = chapterName.trim(),
                    dateUpload = 0L,
                ),
            )
        }

        return chaptersByUrl.values.toList()
    }

    private fun extractReaderImages(document: Document): List<String> {
        // Never fall back to every image on the page: that can mistake the manga
        // cover, avatar, or recommendation cards for chapter pages.
        val readerSelectors = listOf(
            "#reader img",
            "#chapter-reader img",
            ".reader img",
            ".reader-area img",
            ".reading-content img",
            ".chapter-content img",
            ".chapter-images img",
            ".pages img",
            "[id*=reader] img",
            "[class*=reader] img",
            "img[alt^=Page]",
            "img[data-page-number]",
            "img[data-page]",
        )

        val selectedImages = linkedSetOf<Element>()
        readerSelectors.forEach { selector ->
            selectedImages.addAll(document.select(selector))
        }

        val imageUrls = linkedSetOf<String>()

        for (image in selectedImages) {
            val imageUrl = imageAttributeUrl(image)
            if (imageUrl.isBlank()) continue
            if (imageUrl.startsWith("data:", ignoreCase = true)) continue

            val searchableText = listOf(
                imageUrl,
                image.attr("alt"),
                image.attr("class"),
                image.attr("id"),
            ).joinToString(" ").lowercase()

            if (
                listOf(
                    "logo",
                    "avatar",
                    "banner",
                    "profile",
                    "icon",
                    "discord",
                    "google",
                    "placeholder",
                ).any { searchableText.contains(it) }
            ) {
                continue
            }

            val width = image.attr("width").toIntOrNull()
            val height = image.attr("height").toIntOrNull()
            if (width != null && width < 180) continue
            if (height != null && height < 180) continue

            if (looksLikePageImage(imageUrl)) {
                imageUrls += imageUrl
            }
        }

        return imageUrls.toList()
    }

    private fun extractMangaCardCover(anchor: Element, card: Element?): String {
        val containers = mutableListOf<Element>()
        containers.add(anchor)

        var parent = anchor.parent()
        var depth = 0
        while (parent != null && depth < 5) {
            if (!containers.contains(parent)) containers.add(parent)
            if (card != null && parent == card) break
            parent = parent.parent()
            depth++
        }
        if (card != null && !containers.contains(card)) containers.add(card)

        val imageSelectors = listOf(
            "img",
            "picture source",
            "source[srcset]",
            "[data-cover]",
            "[data-poster]",
            "[data-thumbnail]",
            "[data-background]",
            "[data-bg]",
            "[style*=background-image]",
        )
        val excludedTerms = listOf("logo", "avatar", "banner", "profile", "icon", "placeholder")

        for (container in containers) {
            for (selector in imageSelectors) {
                val elements = container.select(selector)
                for (element in elements) {
                    val url = imageAttributeUrl(element)
                    if (url.isBlank()) continue

                    val searchable = url + " " + element.attr("alt") + " " +
                        element.attr("class") + " " + element.attr("id").lowercase()
                    if (excludedTerms.any { searchable.contains(it, ignoreCase = true) }) continue
                    return url
                }
            }
        }

        return ""
    }

    private fun imageAttributeUrl(image: Element): String {
        if (image.tagName() == "meta") {
            val content = image.attr("content").trim()
            if (content.startsWith("http://", true) || content.startsWith("https://", true)) {
                return content
            }
        }

        val attributes = listOf(
            "data-cover",
            "data-poster",
            "data-thumbnail",
            "data-original",
            "data-lazy-src",
            "data-src",
            "data-url",
            "data-image",
            "data-background",
            "data-bg",
            "src",
            "content",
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

        val srcset = image.attr("data-srcset").ifBlank { image.attr("srcset") }
        val candidate = srcset.split(',')
            .map { it.trim().substringBefore(' ') }
            .lastOrNull { it.isNotBlank() }
        if (candidate != null) {
            val resolved = runCatching {
                URI(image.baseUri()).resolve(candidate).toString()
            }.getOrDefault(candidate)
            if (resolved.isNotBlank()) return resolved
        }

        val background = Regex("""url\(['"]?(.*?)['"]?\)""")
            .find(image.attr("style"))
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            .orEmpty()
        if (background.isNotBlank()) {
            return runCatching {
                URI(image.baseUri()).resolve(background).toString()
            }.getOrDefault(background)
        }

        return ""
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

    @Serializable
    private data class ReaderScrollState(
        val host: String = "",
        val path: String = "",
        val readerFound: Boolean = false,
        val canvasCount: Int = 0,
        val pages: List<String> = emptyList(),
        val atBottom: Boolean = false,
    )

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

    private fun chapterReaderUrl(pathOrUrl: String): String {
        val url = absoluteUrl(pathOrUrl).toHttpUrlOrNull()
            ?: throw IOException("EchoManga: la URL del capítulo no es válida.")

        val segments = url.encodedPath.trim('/').split('/').filter(String::isNotBlank)
        val readerPath = when {
            segments.size >= 3 && segments[0] == "leer" -> {
                "/leer/${segments[1]}/${segments[2]}"
            }

            // Compatibility with chapter records saved before the /leer/ route fix.
            segments.size >= 3 && segments[0] == "manga" -> {
                "/leer/${segments[1]}/${segments[2]}"
            }

            else -> throw IOException(
                "EchoManga: no se reconoce la ruta guardada del capítulo: ${url.encodedPath}",
            )
        }

        return url.newBuilder()
            .encodedPath(readerPath)
            .build()
            .toString()
    }

    private fun absoluteUrl(pathOrUrl: String): String = when {
        pathOrUrl.startsWith("https://", ignoreCase = true) ||
            pathOrUrl.startsWith("http://", ignoreCase = true) -> pathOrUrl

        pathOrUrl.startsWith("//") -> "https:$pathOrUrl"
        else -> "${baseUrl.trimEnd('/')}/${pathOrUrl.trimStart('/')}"
    }

    companion object {
        private const val READER_SCROLL_SCRIPT = """
            (function() {
                const readerSelectors = [
                    '#reader', '#chapter-reader', '.reader', '.reader-area',
                    '.reading-content', '.chapter-content', '.chapter-images',
                    '.pages', '[id*=reader]', '[class*=reader]'
                ];
                const roots = [];
                for (const selector of readerSelectors) {
                    for (const node of document.querySelectorAll(selector)) {
                        if (!roots.includes(node)) roots.push(node);
                    }
                }

                const pageSelectors = [
                    'img[alt^="Page"]', 'img[data-page-number]', 'img[data-page]',
                    'img[class*=page]', 'img[id*=page]'
                ];
                const root = roots.sort((a, b) =>
                    (b.querySelectorAll('img').length + b.querySelectorAll('canvas').length) -
                    (a.querySelectorAll('img').length + a.querySelectorAll('canvas').length)
                )[0] || null;

                let images = [];
                if (root) {
                    images = Array.from(root.querySelectorAll('img'));
                } else {
                    for (const selector of pageSelectors) {
                        images.push(...document.querySelectorAll(selector));
                    }
                }

                const store = window.__echoMangaRenderedPages ||
                    (window.__echoMangaRenderedPages = []);
                const coverNodes = document.querySelectorAll(
                    '.summary_image img, .summary-image img, .manga-poster img, .poster img, .wp-post-image, meta[property="og:image"]'
                );
                const covers = new Set(Array.from(coverNodes).map(node =>
                    node.tagName === 'META' ? node.getAttribute('content') : (node.currentSrc || node.src || '')
                ).filter(Boolean));

                for (const img of images) {
                    const candidates = [
                        img.getAttribute('data-src'),
                        img.getAttribute('data-lazy-src'),
                        img.getAttribute('data-original'),
                        img.getAttribute('data-url'),
                        img.currentSrc,
                        img.getAttribute('src')
                    ];
                    const src = candidates.find(value =>
                        value && /^https?:\/\//i.test(value.trim())
                    );
                    if (!src || covers.has(src)) continue;

                    const lower = src.toLowerCase();
                    if (/\.svg(\?|$)/.test(lower)) continue;
                    if (/(logo|avatar|banner|placeholder|profile|icon|cover-thumbnail)/.test(lower)) continue;

                    const width = img.naturalWidth || img.width || 0;
                    const height = img.naturalHeight || img.height || 0;
                    if ((width > 0 && width < 150) || (height > 0 && height < 150)) continue;

                    if (!store.includes(src)) store.push(src);
                }

                const docRoot = document.scrollingElement || document.documentElement;
                const scrollables = Array.from(document.querySelectorAll('*')).filter(el => {
                    const style = getComputedStyle(el);
                    return /(auto|scroll)/.test(style.overflowY) &&
                        el.scrollHeight > el.clientHeight + 120;
                });
                const scroller = scrollables
                    .filter(el => !root || root.contains(el) || el === root)
                    .sort((a, b) => (b.scrollHeight - b.clientHeight) - (a.scrollHeight - a.clientHeight))[0]
                    || (root && root.scrollHeight > root.clientHeight + 120 ? root : docRoot);

                const step = Math.max(350, Math.floor((scroller.clientHeight || window.innerHeight) * 0.75));
                const maxScroll = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
                scroller.scrollTop = Math.min(scroller.scrollTop + step, maxScroll);
                if (scroller === docRoot) window.scrollTo(0, scroller.scrollTop);

                const atBottom = scroller.scrollTop + scroller.clientHeight >= scroller.scrollHeight - 12;
                const canvasNodes = root ? root.querySelectorAll('canvas') : document.querySelectorAll('canvas');
                const canvasCount = Array.from(canvasNodes).filter(canvas =>
                    (canvas.width || canvas.clientWidth) >= 150 &&
                    (canvas.height || canvas.clientHeight) >= 150
                ).length;
                return JSON.stringify({
                    host: location.hostname,
                    path: location.pathname,
                    readerFound: !!root || images.length > 0 || canvasCount > 0,
                    canvasCount: canvasCount,
                    pages: store.slice(),
                    atBottom: atBottom
                });
            })()
        """
    }

    private fun relativePath(urlOrPath: String): String {
        val parsedUrl = absoluteUrl(urlOrPath).toHttpUrlOrNull() ?: return ""
        val sourceHost = baseUrl.toHttpUrlOrNull()?.host ?: return ""
        if (!parsedUrl.host.equals(sourceHost, ignoreCase = true)) return ""
        return parsedUrl.encodedPath
    }
}