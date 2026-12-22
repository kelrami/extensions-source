package eu.kanade.tachiyomi.extension.ru.senkurocustom

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@Source
abstract class SenkuroCustom : KeiSource() {

    private val apiUrl: String
        get() = "https://api.${baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')}/graphql"

    override val supportsFilterFetching = true

    // Хэши Persisted Queries, снятые с senkuro.com
    private object Hashes {
        const val FETCH_MANGAS = "125525d81baea4e40cb92b0824444673215ca2c248b054b5f89668bfd0452898"
        const val FETCH_MANGA = "c075450ba28ec5a5696cc79f409d9f354083ca6d202873506f3cd6469f71200b"
        const val FETCH_MANGA_CHAPTERS = "50a5b49edd0bd215f4ac45cbe6e3e6b4f20b8bcaf0e0c9fea39697dbe919906b"
        const val FETCH_MANGA_CHAPTER = "8e166106650d3659d21e7aadc15e7e59e5def36f1793a9b15287c73a1e27aa50"
        const val SEARCH = "43cdedb6f6d2c0bba04815c4e6822558c37f655976cb6bc722361f71905bf5fd"
        const val FETCH_FILTERS = "1e4fb028e6a80b23b4f6840159e2b9cbfb8b19da4341ebc064d4e74bf8daa9a3"
    }

    // Простой кэш курсоров для пагинации каталога (key -> (page -> cursor))
    private val cursorCache = mutableMapOf<String, MutableMap<Int, String?>>()

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        add("Origin", baseUrl)
    }

    private suspend inline fun <reified T> graphqlCall(
        operationName: String,
        sha256Hash: String,
        variables: JsonObject? = null,
    ): T {
        val body = GraphQLRequest(
            operationName = operationName,
            variables = variables,
            extensions = PersistedExtensions(
                persistedQuery = PersistedQuery(sha256Hash = sha256Hash, version = 1),
            ),
        )
        val response = client.post(apiUrl, Fetch.XHR, body.toJsonRequestBody())
        val parsed = response.parseAs<GraphQLResponse<T>>()
        if (!parsed.errors.isNullOrEmpty()) {
            throw IllegalStateException(
                "GraphQL error in $operationName: ${parsed.errors.joinToString { it.message }}",
            )
        }
        return parsed.data ?: throw IllegalStateException("Empty data in $operationName")
    }

    // ── Catalog / Search ─────────────────────────────────────────────────────

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        fetchCatalog(page = page, orderField = "POPULARITY_SCORE", orderDirection = "DESC")

    override suspend fun getLatestMangaList(page: Int): MangasPage =
        fetchCatalog(page = page, orderField = "LAST_CHAPTER_AT", orderDirection = "DESC")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        var orderField = "POPULARITY_SCORE"
        var orderDirection = "DESC"
        val includeTypes = mutableListOf<String>()
        val excludeTypes = mutableListOf<String>()
        val includeStatus = mutableListOf<String>()
        val excludeStatus = mutableListOf<String>()
        val includeTranslation = mutableListOf<String>()
        val excludeTranslation = mutableListOf<String>()
        val includeRating = mutableListOf<String>()
        val excludeRating = mutableListOf<String>()
        val includeLabels = mutableListOf<String>()
        val excludeLabels = mutableListOf<String>()

        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> {
                    orderField = filter.selectedField()
                    orderDirection = if (filter.state?.ascending == true) "ASC" else "DESC"
                }
                is TypeFilter -> filter.state.forEach {
                    when (it.state) {
                        Filter.TriState.STATE_INCLUDE -> includeTypes += it.value
                        Filter.TriState.STATE_EXCLUDE -> excludeTypes += it.value
                        else -> Unit
                    }
                }
                is StatusFilter -> filter.state.forEach {
                    when (it.state) {
                        Filter.TriState.STATE_INCLUDE -> includeStatus += it.value
                        Filter.TriState.STATE_EXCLUDE -> excludeStatus += it.value
                        else -> Unit
                    }
                }
                is TranslationStatusFilter -> filter.state.forEach {
                    when (it.state) {
                        Filter.TriState.STATE_INCLUDE -> includeTranslation += it.value
                        Filter.TriState.STATE_EXCLUDE -> excludeTranslation += it.value
                        else -> Unit
                    }
                }
                is RatingFilter -> filter.state.forEach {
                    when (it.state) {
                        Filter.TriState.STATE_INCLUDE -> includeRating += it.value
                        Filter.TriState.STATE_EXCLUDE -> excludeRating += it.value
                        else -> Unit
                    }
                }
                is LabelFilter -> filter.state.forEach {
                    when (it.state) {
                        Filter.TriState.STATE_INCLUDE -> includeLabels += it.value
                        Filter.TriState.STATE_EXCLUDE -> excludeLabels += it.value
                        else -> Unit
                    }
                }
                else -> Unit
            }
        }

        val cleanQuery = query.trim().takeIf { it.isNotEmpty() }

        if (cleanQuery != null) {
            return fetchBySearchQuery(
                query = cleanQuery,
                types = includeTypes to excludeTypes,
                statuses = includeStatus to excludeStatus,
                translationStatuses = includeTranslation to excludeTranslation,
                ratings = includeRating to excludeRating,
            )
        }

        return fetchCatalog(
            page = page,
            orderField = orderField,
            orderDirection = orderDirection,
            types = includeTypes to excludeTypes,
            statuses = includeStatus to excludeStatus,
            translationStatuses = includeTranslation to excludeTranslation,
            ratings = includeRating to excludeRating,
            labels = includeLabels to excludeLabels,
        )
    }

    private suspend fun fetchBySearchQuery(
        query: String,
        types: Pair<List<String>, List<String>>,
        statuses: Pair<List<String>, List<String>>,
        translationStatuses: Pair<List<String>, List<String>>,
        ratings: Pair<List<String>, List<String>>,
    ): MangasPage {
        val variables = buildJsonObject {
            put("query", query)
            put("type", "MANGA")
        }
        val data = graphqlCall<SearchData>("search", Hashes.SEARCH, variables)

        val mangas = data.search.edges
            .map { it.node }
            .filter { node ->
                matchesTriFilter(node.mangaType, types) &&
                    matchesTriFilter(node.mangaStatus, statuses) &&
                    matchesTriFilter(node.translitionStatus, translationStatuses) &&
                    matchesTriFilter(node.mangaRating, ratings)
            }
            .map { node ->
                SManga.create().apply {
                    url = node.slug
                    title = node.titles.pickPreferred(node.originalName)
                    thumbnailUrl = node.cover?.original?.url ?: node.cover?.main?.url ?: node.cover?.preview?.url
                }
            }

        return MangasPage(mangas, hasNextPage = false)
    }

    private fun matchesTriFilter(value: String?, filter: Pair<List<String>, List<String>>): Boolean {
        val (include, exclude) = filter
        if (include.isNotEmpty() && value !in include) return false
        if (exclude.isNotEmpty() && value in exclude) return false
        return true
    }

    private suspend fun fetchCatalog(
        page: Int,
        orderField: String,
        orderDirection: String,
        types: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        statuses: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        translationStatuses: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        ratings: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        labels: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
    ): MangasPage {
        val cacheKey = listOf(orderField, orderDirection, types, statuses, translationStatuses, ratings, labels).joinToString("|")
        val pageMap = cursorCache.getOrPut(cacheKey) { mutableMapOf(1 to null) }
        if (page == 1) {
            pageMap.clear()
            pageMap[1] = null
        }
        val afterCursor = pageMap[page]

        val variables = buildJsonObject {
            put("after", afterCursor?.let(::JsonPrimitive) ?: JsonNull)
            put("bookmarkCollections", filterBlock())
            put("chapters", JsonObject(emptyMap()))
            put("format", filterBlock())
            put("label", filterBlock(labels.first, labels.second))
            put("orderDirection", orderDirection)
            put("orderField", orderField)
            put("originCountry", filterBlock())
            put("rating", filterBlock(ratings.first, ratings.second))
            put("releasedOn", JsonObject(emptyMap()))
            put("search", JsonNull)
            put("source", filterBlock())
            put("status", filterBlock(statuses.first, statuses.second))
            // Опечатка "translitionStatus" — такая же в API сайта
            put("translitionStatus", filterBlock(translationStatuses.first, translationStatuses.second))
            put("type", filterBlock(types.first, types.second))
        }

        val data = graphqlCall<FetchMangasData>("fetchMangas", Hashes.FETCH_MANGAS, variables)
        val connection = data.mangas
        if (connection.pageInfo.hasNextPage && connection.pageInfo.endCursor != null) {
            pageMap[page + 1] = connection.pageInfo.endCursor
        }

        val mangas = connection.edges.map { edge ->
            val node = edge.node
            SManga.create().apply {
                url = node.slug
                title = node.titles.pickPreferred(node.originalName?.content)
                thumbnailUrl = node.cover?.original?.url ?: node.cover?.main?.url ?: node.cover?.preview?.url
            }
        }
        return MangasPage(mangas, connection.pageInfo.hasNextPage)
    }

    private fun filterBlock(
        include: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("include", buildJsonArray { include.forEach { add(JsonPrimitive(it)) } })
        put("exclude", buildJsonArray { exclude.forEach { add(JsonPrimitive(it)) } })
    }

    // ── Details / Chapters ───────────────────────────────────────────────────

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val mangaIndex = segments.indexOf("manga")
        val slug = segments.getOrNull(mangaIndex + 1) ?: return null
        val detail = fetchMangaDetail(slug) ?: return null
        return detail.toSManga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val detail = fetchMangaDetail(manga.url)
            ?: throw IllegalStateException("Manga not found: ${manga.url}")

        val updatedManga = if (fetchDetails) detail.toSManga() else manga
        val updatedChapters = if (fetchChapters) fetchAllChapters(detail) else chapters

        return SMangaUpdate(
            manga = updatedManga,
            chapters = updatedChapters,
        )
    }

    private suspend fun fetchMangaDetail(slug: String): MangaDetailDto? {
        val variables = buildJsonObject { put("slug", slug) }
        return graphqlCall<FetchMangaData>("fetchManga", Hashes.FETCH_MANGA, variables).manga
    }

    private fun MangaDetailDto.toSManga(): SManga = SManga.create().apply {
        url = slug
        title = titles.pickPreferred(originalName?.content)
        thumbnailUrl = cover?.original?.url ?: cover?.main?.url ?: cover?.preview?.url
        description = localizations
            .firstOrNull { it.lang.equals("RU", ignoreCase = true) }
            ?.description
            ?.let(::extractTiptapText)
            ?.ifBlank { null }
            ?: localizations.firstOrNull()?.description?.let(::extractTiptapText)
        status = when (this@toSManga.status) {
            "ONGOING" -> SManga.Status.ONGOING
            "FINISHED" -> SManga.Status.COMPLETED
            "HIATUS" -> SManga.Status.ON_HIATUS
            "CANCELLED" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
        genres = labels.mapNotNull { label ->
            label.titles.pickPreferred(label.slug).ifBlank { null }
        }
    }

    private suspend fun fetchAllChapters(detail: MangaDetailDto): List<SChapter> {
        val branch = detail.branches.firstOrNull { it.primaryBranch }
            ?: detail.branches.firstOrNull { it.lang.equals("RU", ignoreCase = true) }
            ?: detail.branches.firstOrNull()
            ?: return emptyList()

        // Карта teamId -> teamName из primaryTeamActivities и teamActivities
        val teamNames = buildMap {
            (branch.primaryTeamActivities + branch.teamActivities).forEach { act ->
                act.team?.let { put(it.id, it.name) }
            }
        }

        val result = mutableListOf<SChapter>()
        var cursor: String? = null

        do {
            val variables = buildJsonObject {
                put("after", cursor?.let(::JsonPrimitive) ?: JsonNull)
                put("branchId", branch.id)
                put("number", JsonNull)
                put(
                    "orderBy",
                    buildJsonObject {
                        put("direction", "DESC")
                        put("field", "NUMBER")
                    },
                )
            }
            val data = graphqlCall<FetchChaptersData>("fetchMangaChapters", Hashes.FETCH_MANGA_CHAPTERS, variables)
            val conn = data.mangaChapters

            conn.edges.forEach { edge ->
                val ch = edge.node
                result += SChapter.create().apply {
                    url = ch.slug
                    chapterNumber = ch.number.toFloatOrNull() ?: -1f
                    name = buildString {
                        if (!ch.volume.isNullOrBlank()) {
                            append("Том ${ch.volume} ")
                        }
                        append("Глава ${ch.number}")
                        if (!ch.name.isNullOrBlank()) {
                            append(" — ${ch.name}")
                        }
                    }
                    dateUpload = parseIsoDate(ch.createdAt)
                    scanlators = ch.teamIds.mapNotNull { teamNames[it] }
                }
            }

            cursor = if (conn.pageInfo.hasNextPage) conn.pageInfo.endCursor else null
        } while (cursor != null)

        return result
    }

    private fun parseIsoDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            LocalDateTime.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .toInstant(ZoneOffset.UTC)
                .toEpochMilli()
        }.getOrDefault(0L)
    }

    // ── Pages ────────────────────────────────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val variables = buildJsonObject {
            put("cdnQuality", "auto")
            put("slug", chapter.url)
        }
        val data = graphqlCall<FetchChapterData>("fetchMangaChapter", Hashes.FETCH_MANGA_CHAPTER, variables)
        val pages = data.mangaChapter?.pages.orEmpty()

        return pages
            .sortedBy { it.number }
            .mapIndexed { index, page ->
                val imgUrl = page.image?.original?.url
                    ?: page.image?.compress?.url
                    ?: throw IllegalStateException("Missing image URL on page ${page.number}")
                Page(index, imageUrl = imgUrl)
            }
    }

    // ── Filters ──────────────────────────────────────────────────────────────

    override suspend fun fetchFilterData(): JsonElement {
        val data = graphqlCall<FetchFiltersData>("fetchMangaFilters", Hashes.FETCH_FILTERS)
        return buildJsonArray {
            data.allLabels
                .map { label -> label.slug to label.titles.pickPreferred(label.slug) }
                .filter { (slug, name) -> slug.isNotBlank() && name.isNotBlank() }
                .distinctBy { it.first }
                .sortedBy { it.second.lowercase() }
                .forEach { (slug, name) ->
                    add(
                        buildJsonObject {
                            put("slug", slug)
                            put("name", name)
                        },
                    )
                }
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val labels = (data as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val slug = (obj["slug"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            TriOption(name, slug)
        }.orEmpty()

        return FilterList(
            buildList {
                add(SortFilter())
                add(TypeFilter())
                add(StatusFilter())
                add(TranslationStatusFilter())
                add(RatingFilter())
                if (labels.isNotEmpty()) {
                    add(LabelFilter(labels))
                }
            },
        )
    }

    private class SortFilter : Filter.Sort(
        "Сортировка",
        arrayOf("Популярность", "Последняя глава"),
        Selection(index = 0, ascending = false),
    ) {
        fun selectedField(): String = when (state?.index) {
            1 -> "LAST_CHAPTER_AT"
            else -> "POPULARITY_SCORE"
        }
    }

    private class TriOption(name: String, val value: String) : Filter.TriState(name)

    private class TypeFilter : Filter.Group<TriOption>(
        "Тип",
        listOf(
            TriOption("Манга", "MANGA"),
            TriOption("Манхва", "MANHWA"),
            TriOption("Маньхуа", "MANHUA"),
            TriOption("Комикс", "COMIC"),
        ),
    )

    private class StatusFilter : Filter.Group<TriOption>(
        "Статус",
        listOf(
            TriOption("Онгоинг", "ONGOING"),
            TriOption("Завершён", "FINISHED"),
            TriOption("Приостановлен", "HIATUS"),
            TriOption("Отменён", "CANCELLED"),
        ),
    )

    private class TranslationStatusFilter : Filter.Group<TriOption>(
        "Статус перевода",
        listOf(
            TriOption("В процессе", "IN_PROGRESS"),
            TriOption("Завершён", "FINISHED"),
            TriOption("Заморожен", "FROZEN"),
            TriOption("Заброшен", "ABANDONED"),
        ),
    )

    private class RatingFilter : Filter.Group<TriOption>(
        "Рейтинг",
        listOf(
            TriOption("Общий", "GENERAL"),
            TriOption("13+", "SENSITIVE"),
            TriOption("16+", "QUESTIONABLE"),
            TriOption("18+", "EXPLICIT"),
        ),
    )

    private class LabelFilter(options: List<TriOption>) : Filter.Group<TriOption>(
        "Жанры и теги",
        options,
    )
}
