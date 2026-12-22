package eu.kanade.tachiyomi.source.localserver

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.service.ChapterRecognition
import java.net.URLEncoder
import kotlin.time.Duration.Companion.days

/**
 * Fuente que lee series desde un servidor HTTP local en la PC.
 *
 * El servidor expone una API JSON:
 *   /api/series                              -> lista de series
 *   /api/chapters?series=...                 -> capítulos (orden natural desc, con fecha)
 *   /api/pages?series=...&chapter=...        -> páginas de un capítulo (orden natural,
 *                                               extrayendo imágenes de .cbz/.zip/.epub)
 *   /api/cover?series=...                    -> portada (cover.* o primera imagen)
 *   /api/info?series=...                     -> details.json de la serie (opcional)
 *
 * La URL del servidor se configura en Ajustes > Avanzado > Servidor local.
 * Valor por defecto: [URL_DEFAULT].
 */
@Inject
@SingleIn(AppScope::class)
class LocalServerSource(
    private val preferenceStore: PreferenceStore,
) : HttpSource(), Source, UnmeteredSource {

    private val serverUrlPref: Preference<String> = preferenceStore.getString(URL_KEY, URL_DEFAULT)

    override val baseUrl: String
        get() = serverUrlPref.get()

    override val name: String = "Servidor Local PC"

    override val lang: String = "es"

    override val supportsLatest: Boolean = true

    override val id: Long = ID

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        const val ID = 9876543210L
        const val URL_KEY = "local_server_url"
        const val URL_DEFAULT = "http://192.168.1.104:8080"
        private val LATEST_THRESHOLD = 7.days.inWholeMilliseconds
    }

    // ---------------- DTOs del server ----------------

    @Serializable
    data class SeriesDto(val title: String, val path: String, val lastModified: Long = 0L)

    @Serializable
    data class SeriesListDto(val series: List<SeriesDto> = emptyList())

    @Serializable
    data class ChapterDto(val name: String, val path: String, val date: Long = 0L)

    @Serializable
    data class ChapterListDto(val chapters: List<ChapterDto> = emptyList())

    @Serializable
    data class PagesDto(val pages: List<String> = emptyList())

    @Serializable
    data class InfoDto(
        val title: String? = null,
        val author: String? = null,
        val artist: String? = null,
        val description: String? = null,
        val genre: List<String> = emptyList(),
        val status: Int? = null,
    )

    // ---------------- Listado de series ----------------

    override suspend fun getPopularManga(page: Int): MangasPage =
        getSearchManga(page, "", FilterList())

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val threshold = System.currentTimeMillis() - LATEST_THRESHOLD
        val mangas = fetchSeries()
            .filter { it.lastModified >= threshold }
            .sortedByDescending { it.lastModified }
            .map { it.toSManga() }
        return MangasPage(mangas, false)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val mangas = fetchSeries()
            .filter { query.isBlank() || it.title.contains(query, ignoreCase = true) }
            .map { it.toSManga() }
        return MangasPage(mangas, false)
    }

    private fun fetchSeries(): List<SeriesDto> =
        json.decodeFromString(SeriesListDto.serializer(), fetchBody("$baseUrl/api/series")).series

    private fun SeriesDto.toSManga(): SManga = SManga.create().apply {
        title = this@toSManga.title
        url = path
        thumbnail_url = "$baseUrl/api/cover?series=${enc(path)}"
    }

    // ---------------- Detalles y capítulos ----------------

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val updatedManga = if (fetchDetails) fetchDetails(manga) else manga
        val updatedChapters = if (fetchChapters) fetchChapters(manga) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun fetchDetails(manga: SManga): SManga {
        val info = json.decodeFromString(
            InfoDto.serializer(),
            fetchBody("$baseUrl/api/info?series=${enc(manga.url)}"),
        )
        return manga.apply {
            if (!info.title.isNullOrBlank()) title = info.title
            info.author?.let { author = it }
            info.artist?.let { artist = it }
            info.description?.let { description = it }
            if (info.genre.isNotEmpty()) genre = info.genre.joinToString(", ")
            info.status?.let { status = it }
            initialized = true
        }
    }

    private fun fetchChapters(manga: SManga): List<SChapter> {
        // El servidor ya devuelve los capítulos en orden descendente (más reciente primero)
        val dto = json.decodeFromString(
            ChapterListDto.serializer(),
            fetchBody("$baseUrl/api/chapters?series=${enc(manga.url)}"),
        )
        return dto.chapters.map { c ->
            SChapter.create().apply {
                url = "${manga.url}/${c.path}"
                name = c.name
                date_upload = c.date
                chapter_number = ChapterRecognition
                    .parseChapterNumber(manga.title, name, null)
                    .toFloat()
            }
        }
    }

    // ---------------- Páginas de un capítulo ----------------

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val series = chapter.url.substringBefore('/')
        val chapterName = chapter.url.substringAfter('/')
        val dto = json.decodeFromString(
            PagesDto.serializer(),
            fetchBody("$baseUrl/api/pages?series=${enc(series)}&chapter=${enc(chapterName)}"),
        )
        // El servidor devuelve las páginas en orden natural, con la ruta ya URL-encoded
        return dto.pages.mapIndexed { index, path -> Page(index, "", baseUrl + path) }
    }

    override fun getFilterList(): FilterList = FilterList()

    // ---------------- Helpers ----------------

    private fun fetchBody(url: String): String {
        client.newCall(GET(url, headers)).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("HTTP ${response.code} al obtener $url")
            }
            return response.body.string()
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
