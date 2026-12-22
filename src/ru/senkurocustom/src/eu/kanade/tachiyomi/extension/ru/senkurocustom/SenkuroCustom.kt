package eu.kanade.tachiyomi.extension.ru.senkurocustom

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.graphQLBody
import keiyoushi.utils.parseAs
import keiyoushi.utils.parseGraphQLAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParseZonedDateTime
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
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.Response
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class SenkuroCustom : KeiSource() {

    private val apiUrl: String
        get() = "https://api.${baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')}/graphql"

    override val supportsFilterFetching = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(3)

    // Хэши Persisted Queries, снятые с senkuro.com
    private object Hashes {
        const val FETCH_MANGAS = "125525d81baea4e40cb92b0824444673215ca2c248b054b5f89668bfd0452898"
        const val FETCH_MANGA = "c075450ba28ec5a5696cc79f409d9f354083ca6d202873506f3cd6469f71200b"
        const val FETCH_MANGA_CHAPTERS = "50a5b49edd0bd215f4ac45cbe6e3e6b4f20b8bcaf0e0c9fea39697dbe919906b"
        const val FETCH_MANGA_CHAPTER = "8e166106650d3659d21e7aadc15e7e59e5def36f1793a9b15287c73a1e27aa50"
        const val SEARCH = "43cdedb6f6d2c0bba04815c4e6822558c37f655976cb6bc722361f71905bf5fd"
        const val FETCH_FILTERS = "1e4fb028e6a80b23b4f6840159e2b9cbfb8b19da4341ebc064d4e74bf8daa9a3"
    }

    private val dateFormat = DateTimeFormatter.ISO_DATE_TIME.withZone(ZoneOffset.UTC)

    // Кэш курсоров для пагинации каталога (key -> (page -> cursor))
    private val cursorCache = ConcurrentHashMap<String, ConcurrentHashMap<Int, String?>>()

    // Кэш slug -> id, чтобы fallback срабатывал без лишних поисковых запросов
    private val slugToIdCache = ConcurrentHashMap<String, String>()

    // Обычные браузерные заголовки (БЕЗ App-Id / App-Version, чтобы не включать задержку глав)
    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        add("Origin", baseUrl)
    }

    // Специальные заголовки — ТОЛЬКО для fallback-запросов mangaTachiyomi*
    private fun tachiHeaders(): Headers = headers.newBuilder()
        .removeAll("Origin")
        .removeAll("Referer")
        .set("User-Agent", "Tachiyomi (+https://github.com/keiyoushi/extensions-source)")
        .set("Content-Type", "application/json")
        .set("App-Id", "4026531840100")
        .set("App-Version", "060626")
        .build()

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

    private suspend fun tachiGraphQL(body: RequestBody): Response =
        client.post(apiUrl, tachiHeaders(), Fetch.XHR, body)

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
        val includeFormats = mutableListOf<String>()
        val excludeFormats = mutableListOf<String>()
        val includeStatus = mutableListOf<String>()
        val excludeStatus = mutableListOf<String>()
        val includeTranslation = mutableListOf<String>()
        val excludeTranslation = mutableListOf<String>()
        val includeRating = mutableListOf<String>()
        val excludeRating = mutableListOf<String>()
        val includeLabels = mutableListOf<String>()
        val excludeLabels = mutableListOf<String>()

        fun collect(group: Filter.Group<out Filter.TriState>, inc: MutableList<String>, exc: MutableList<String>) {
            group.state.forEach { opt ->
                val value = when (opt) {
                    is TriOption -> opt.value
                    is LabelTriOption -> opt.slug
                    else -> return@forEach
                }
                when (opt.state) {
                    Filter.TriState.STATE_INCLUDE -> inc += value
                    Filter.TriState.STATE_EXCLUDE -> exc += value
                    else -> Unit
                }
            }
        }

        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> {
                    orderField = filter.selectedField()
                    orderDirection = if (filter.state?.ascending == true) "ASC" else "DESC"
                }
                is TypeFilter -> collect(filter, includeTypes, excludeTypes)
                is FormatFilter -> collect(filter, includeFormats, excludeFormats)
                is StatusFilter -> collect(filter, includeStatus, excludeStatus)
                is TranslationStatusFilter -> collect(filter, includeTranslation, excludeTranslation)
                is RatingFilter -> collect(filter, includeRating, excludeRating)
                is LabelGroupFilter -> collect(filter, includeLabels, excludeLabels)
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
            formats = includeFormats to excludeFormats,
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
            .onEach { node ->
                if (node.id.isNotBlank()) slugToIdCache[node.slug] = node.id
            }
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
        formats: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        statuses: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        translationStatuses: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        ratings: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        labels: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
    ): MangasPage {
        val cacheKey = listOf(orderField, orderDirection, types, formats, statuses, translationStatuses, ratings, labels).joinToString("|")
        val pageMap = cursorCache.getOrPut(cacheKey) { ConcurrentHashMap() }
        if (page == 1) {
            pageMap.clear()
        }
        val afterCursor = if (page == 1) null else pageMap[page]

        val variables = buildJsonObject {
            put("after", afterCursor?.let(::JsonPrimitive) ?: JsonNull)
            put("bookmarkCollections", filterBlock())
            put("chapters", JsonObject(emptyMap()))
            put("format", filterBlock(formats.first, formats.second))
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
            if (node.id.isNotBlank()) slugToIdCache[node.slug] = node.id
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

    // ── Details / Chapters (Web first + automatic fallback) ──────────────────

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val mangaIndex = segments.indexOf("manga")
        val slug = segments.getOrNull(mangaIndex + 1) ?: return null

        fetchMangaDetail(slug)?.let { return it.toSManga() }

        val mangaId = resolveMangaId(slug) ?: return null
        return fetchTachiMangaDetail(mangaId)?.toSManga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val detail = fetchMangaDetail(manga.url)
        if (detail != null) {
            if (detail.id.isNotBlank()) slugToIdCache[detail.slug] = detail.id
            val updatedManga = if (fetchDetails) detail.toSManga() else manga
            val updatedChapters = if (fetchChapters) fetchAllChapters(detail) else chapters
            return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
        }

        // Fallback для тайтлов, скрытых на вебе (например, the-devil-butler)
        val mangaId = resolveMangaId(manga.url)
            ?: throw IllegalStateException("Manga not found: ${manga.url}")

        val updatedManga = if (fetchDetails) {
            fetchTachiMangaDetail(mangaId)?.toSManga()
                ?: throw IllegalStateException("Manga not found: ${manga.url}")
        } else {
            manga
        }
        val updatedChapters = if (fetchChapters) fetchTachiChapters(mangaId) else chapters

        return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
    }

    private suspend fun fetchMangaDetail(slug: String): MangaDetailDto? {
        val variables = buildJsonObject { put("slug", slug) }
        return graphqlCall<FetchMangaData>("fetchManga", Hashes.FETCH_MANGA, variables).manga
    }

    private suspend fun resolveMangaId(slug: String): String? {
        slugToIdCache[slug]?.let { return it }

        val queryText = slug.replace('-', ' ').trim()

        val webSearch = runCatching {
            graphqlCall<SearchData>(
                "search",
                Hashes.SEARCH,
                buildJsonObject {
                    put("query", queryText)
                    put("type", "MANGA")
                },
            )
        }.getOrNull()

        webSearch?.search?.edges?.forEach { edge ->
            val node = edge.node
            if (node.id.isNotBlank()) slugToIdCache[node.slug] = node.id
        }
        slugToIdCache[slug]?.let { return it }

        val tachiSearch = runCatching {
            tachiGraphQL(
                graphQLBody(
                    operationName = "searchTachiyomiManga",
                    query = TACHI_SEARCH_QUERY,
                    variables = TachiSearchVariables(query = queryText, offset = 0),
                ),
            ).parseGraphQLAs<TachiSearchResponseDto>()
        }.getOrNull()

        tachiSearch?.mangaTachiyomiSearch?.mangas?.forEach { m ->
            slugToIdCache[m.slug] = m.id
        }
        return slugToIdCache[slug]
    }

    private suspend fun fetchTachiMangaDetail(mangaId: String): TachiMangaDto? = tachiGraphQL(
        graphQLBody(
            operationName = "fetchTachiyomiManga",
            query = TACHI_DETAILS_QUERY,
            variables = TachiMangaVariables(mangaId = mangaId),
        ),
    ).parseGraphQLAs<TachiMangaInfoResponseDto>().mangaTachiyomiInfo

    private suspend fun fetchTachiChapters(mangaId: String): List<SChapter> {
        val data = tachiGraphQL(
            graphQLBody(
                operationName = "fetchTachiyomiChapters",
                query = TACHI_CHAPTERS_QUERY,
                variables = TachiChaptersVariables(mangaId = mangaId),
            ),
        ).parseGraphQLAs<TachiChaptersResponseDto>().mangaTachiyomiChapters

        val teamsMap = data.teams.associateBy { it.id }

        return data.chapters.map { ch ->
            SChapter.create().apply {
                url = "$TACHI_CHAPTER_PREFIX$mangaId,,${ch.id},,${ch.slug}"
                chapterNumber = ch.number.toFloatOrNull() ?: -1f
                name = buildChapterName(ch.volume, ch.number, ch.name)
                dateUpload = dateFormat.tryParseZonedDateTime(ch.updatedAt ?: ch.createdAt)
                scanlators = ch.teamIds.mapNotNull { teamsMap[it]?.name }
            }
        }
    }

    private fun MangaDetailDto.toSManga(): SManga = SManga.create().apply {
        url = slug
        title = titles.pickPreferred(originalName?.content)
        thumbnailUrl = cover?.original?.url ?: cover?.main?.url ?: cover?.preview?.url
        author = mainStaff
            .filter { staff -> staff.roles.any { it == "STORY" || it == "STORY_AND_ART" || it == "ORIGINAL_CREATOR" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        artist = mainStaff
            .filter { staff -> staff.roles.any { it == "ART" || it == "STORY_AND_ART" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        description = localizations
            .firstOrNull { it.lang.equals("RU", ignoreCase = true) }
            ?.description
            ?.let(::extractTiptapText)
            ?.ifBlank { null }
            ?: localizations.firstOrNull()?.description?.let(::extractTiptapText)
        status = parseStatus(this@toSManga.status)
        genres = buildGenres(type, this@toSManga.rating, formats, labels)
    }

    private fun TachiMangaDto.toSManga(): SManga = SManga.create().apply {
        url = slug
        title = titles.pickPreferred(originalName?.content)
        thumbnailUrl = cover?.original?.url
        author = mainStaff
            .filter { staff -> staff.roles.any { it == "STORY" || it == "STORY_AND_ART" || it == "ORIGINAL_CREATOR" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        artist = mainStaff
            .filter { staff -> staff.roles.any { it == "ART" || it == "STORY_AND_ART" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        description = buildString {
            val altNames = alternativeNames.joinToString(" / ") { it.content }
            if (altNames.isNotEmpty()) {
                append("Альтернативные названия:\n", altNames, "\n\n")
            }
            val desc = localizations.firstOrNull { it.lang.equals("RU", ignoreCase = true) }?.description
                ?: localizations.firstOrNull()?.description
            append(desc.orEmpty())
        }.trim().ifBlank { null }
        status = parseStatus(this@toSManga.status)
        genres = buildGenres(type, this@toSManga.rating, formats, labels)
    }

    private fun parseStatus(raw: String?): SManga.Status = when (raw) {
        "FINISHED" -> SManga.Status.COMPLETED
        "ONGOING", "ANNOUNCE" -> SManga.Status.ONGOING
        "HIATUS" -> SManga.Status.ON_HIATUS
        "CANCELLED" -> SManga.Status.CANCELLED
        else -> SManga.Status.UNKNOWN
    }

    private fun buildGenres(
        type: String?,
        rating: String?,
        formats: List<String>,
        labels: List<LabelDto>,
    ): List<String> = buildList {
        getTypeDisplayName(type)?.let(::add)
        getAgeDisplayName(rating)?.let(::add)
        formats.mapNotNull(::getFormatDisplayName).forEach(::add)
        labels.mapNotNull { label ->
            label.titles.pickPreferred(label.slug)
                .trim()
                .replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(Locale.getDefault()) else ch.toString() }
                .ifBlank { null }
        }.forEach(::add)
    }

    private suspend fun fetchAllChapters(detail: MangaDetailDto): List<SChapter> {
        val branch = detail.branches.firstOrNull { it.primaryBranch }
            ?: detail.branches.firstOrNull { it.lang.equals("RU", ignoreCase = true) }
            ?: detail.branches.firstOrNull()
            ?: return emptyList()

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
                    name = buildChapterName(ch.volume, ch.number, ch.name)
                    dateUpload = dateFormat.tryParseZonedDateTime(ch.createdAt)
                    scanlators = ch.teamIds.mapNotNull { teamNames[it] }
                }
            }

            cursor = if (conn.pageInfo.hasNextPage) conn.pageInfo.endCursor else null
        } while (cursor != null)

        return result
    }

    private fun buildChapterName(volume: String?, number: String, title: String?): String = buildString {
        if (!volume.isNullOrBlank()) {
            append("Том $volume ")
        }
        append("Глава $number")
        if (!title.isNullOrBlank()) {
            append(" — $title")
        }
    }

    // ── Pages ────────────────────────────────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        if (chapter.url.startsWith(TACHI_CHAPTER_PREFIX)) {
            val parts = chapter.url.removePrefix(TACHI_CHAPTER_PREFIX).split(",,")
            val mangaId = parts.getOrNull(0) ?: ""
            val chapterId = parts.getOrNull(1) ?: ""
            val pagesDto = tachiGraphQL(
                graphQLBody(
                    operationName = "fetchTachiyomiChapterPages",
                    query = TACHI_PAGES_QUERY,
                    variables = TachiChapterPagesVariables(mangaId = mangaId, chapterId = chapterId),
                ),
            ).parseGraphQLAs<TachiChapterPagesResponseDto>().mangaTachiyomiChapterPages.pages

            return pagesDto.mapIndexed { index, page ->
                Page(index, imageUrl = page.url)
            }
        }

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
                .map { label ->
                    val name = label.titles.pickPreferred(label.slug)
                        .trim()
                        .replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(Locale.getDefault()) else ch.toString() }
                    Triple(label.slug, name, label.rootId.orEmpty())
                }
                .filter { (slug, name, _) -> slug.isNotBlank() && name.isNotBlank() }
                .distinctBy { it.first }
                .sortedBy { it.second.lowercase() }
                .forEach { (slug, name, rootId) ->
                    add(
                        buildJsonObject {
                            put("slug", slug)
                            put("name", name)
                            put("rootId", rootId)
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
            val rootId = (obj["rootId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            LabelTriOption(name, slug, rootId)
        }.orEmpty()

        return FilterList(
            buildList {
                add(SortFilter())
                add(TypeFilter())
                add(FormatFilter())
                add(StatusFilter())
                add(TranslationStatusFilter())
                add(RatingFilter())

                if (labels.isNotEmpty()) {
                    val themes = labels.filter { it.rootId == ROOT_THEMES }
                    val setting = labels.filter { it.rootId == ROOT_SETTING }
                    val elements = labels.filter { it.rootId == ROOT_ELEMENTS }
                    val traits = labels.filter { it.rootId == ROOT_TRAITS }
                    val demo = labels.filter { it.rootId == ROOT_DEMOGRAPHY }
                    val knownRoots = setOf(ROOT_THEMES, ROOT_SETTING, ROOT_ELEMENTS, ROOT_TRAITS, ROOT_DEMOGRAPHY)
                    val other = labels.filter { it.rootId !in knownRoots }

                    if (themes.isNotEmpty()) add(LabelGroupFilter("Темы", themes))
                    if (setting.isNotEmpty()) add(LabelGroupFilter("Сеттинг", setting))
                    if (elements.isNotEmpty()) add(LabelGroupFilter("Элементы", elements))
                    if (traits.isNotEmpty()) add(LabelGroupFilter("Черты", traits))
                    if (demo.isNotEmpty()) add(LabelGroupFilter("Демография", demo))
                    if (other.isNotEmpty()) add(LabelGroupFilter("Жанры и теги", other))
                }
            },
        )
    }

    private class SortFilter : Filter.Sort(
        "Сортировка",
        arrayOf("По популярности", "Последняя глава"),
        Selection(index = 0, ascending = false),
    ) {
        fun selectedField(): String = when (state?.index) {
            1 -> "LAST_CHAPTER_AT"
            else -> "POPULARITY_SCORE"
        }
    }

    private class TriOption(name: String, val value: String) : Filter.TriState(name)
    private class LabelTriOption(name: String, val slug: String, val rootId: String) : Filter.TriState(name)
    private class LabelGroupFilter(name: String, options: List<LabelTriOption>) : Filter.Group<LabelTriOption>(name, options)

    private class TypeFilter : Filter.Group<TriOption>(
        "Тип",
        listOf(
            TriOption("Манга", "MANGA"),
            TriOption("Манхва", "MANHWA"),
            TriOption("Маньхуа", "MANHUA"),
            TriOption("Комикс", "COMICS"),
            TriOption("OEL Манга", "OEL_MANGA"),
            TriOption("РуМанга", "RU_MANGA"),
        ),
    )

    private class FormatFilter : Filter.Group<TriOption>(
        "Формат",
        listOf(
            TriOption("Сборник", "DIGEST"),
            TriOption("Додзинси", "DOUJINSHI"),
            TriOption("В цвете", "IN_COLOR"),
            TriOption("Сингл", "SINGLE"),
            TriOption("Веб", "WEB"),
            TriOption("Вебтун", "WEBTOON"),
            TriOption("Ёнкома", "YONKOMA"),
            TriOption("Short", "SHORT"),
        ),
    )

    private class StatusFilter : Filter.Group<TriOption>(
        "Статус",
        listOf(
            TriOption("Анонс", "ANNOUNCE"),
            TriOption("Онгоинг", "ONGOING"),
            TriOption("Выпущено", "FINISHED"),
            TriOption("Приостановлено", "HIATUS"),
            TriOption("Отменено", "CANCELLED"),
        ),
    )

    private class TranslationStatusFilter : Filter.Group<TriOption>(
        "Статус перевода",
        listOf(
            TriOption("Переводится", "IN_PROGRESS"),
            TriOption("Завершён", "FINISHED"),
            TriOption("Заморожен", "FROZEN"),
            TriOption("Заброшен", "ABANDONED"),
        ),
    )

    private class RatingFilter : Filter.Group<TriOption>(
        "Возрастное ограничение",
        listOf(
            TriOption("0+", "GENERAL"),
            TriOption("12+", "SENSITIVE"),
            TriOption("16+", "QUESTIONABLE"),
            TriOption("18+", "EXPLICIT"),
        ),
    )

    companion object {
        private const val TACHI_CHAPTER_PREFIX = "tachi::"
        private const val ROOT_THEMES = "TEFCRUw6NQ"
        private const val ROOT_SETTING = "TEFCRUw6NA"
        private const val ROOT_ELEMENTS = "TEFCRUw6Ng"
        private const val ROOT_TRAITS = "TEFCRUw6Mw"
        private const val ROOT_DEMOGRAPHY = "TEFCRUw6Nw"
    }
}
