package eu.kanade.tachiyomi.extension.es.echomanga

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

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = fetchDocument(absoluteUrl(chapter.url))
        val imageUrls = extractReaderImages(document)

        if (imageUrls.isEmpty()) {
            throw IllegalStateException(
                "EchoManga: no se encontraron imágenes del capítulo. " +
                    "Es posible que el sitio requiera iniciar sesión en Mihon " +
                    "o que haya cambiado la estructura de su lector.",
            )
        }

        return imageUrls.mapIndexed { index, imageUrl ->
            Page(index, imageUrl = imageUrl)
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
        val readerSelectors = listOf(
            "#reader img",
            "#chapter-reader img",
            ".reader img",
            ".reader-area img",
            ".reading-content img",
            ".chapter-content img",
            ".chapter-images img",
            ".pages img",
            "main img",
        )

        val selectedImages = readerSelectors.asSequence()
            .map(document::select)
            .firstOrNull { it.size >= 2 }
            ?: document.select("img")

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

    private fun imageAttributeUrl(image: Element): String {
        val attributes = listOf(
            "data-src",
            "data-lazy-src",
            "data-original",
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

        val srcset = image.attr("data-srcset").ifBlank { image.attr("srcset") }
        val candidate = srcset.split(',')
            .map { it.trim().substringBefore(' ') }
            .lastOrNull { it.isNotBlank() }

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
}