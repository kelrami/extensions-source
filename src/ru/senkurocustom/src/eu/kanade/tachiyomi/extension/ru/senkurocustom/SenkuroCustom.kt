package eu.kanade.tachiyomi.extension.ru.senkurocustom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.graphQLBody
import keiyoushi.utils.parseGraphQLAs
import keiyoushi.utils.tryParseZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
abstract class SenkuroCustom :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    private enum class Backend(
        val domainName: String,
        val appId: String,
    ) {
        SENKURO(
            domainName = "senkuro",
            appId = "4026531840100",
        ),
        SENKOGNITO(
            domainName = "senkognito",
            appId = "5033164800100",
        ),
        ;

        fun siteUrl(tld: String): String = "https://$domainName.$tld"
        fun apiUrl(tld: String): String = "https://api.$domainName.$tld/graphql"
    }

    private val domainTld: String
        get() = preferences.getString(PREF_DOMAIN, DOMAIN_COM) ?: DOMAIN_COM

    private val defaultMode: String
        get() = preferences.getString(PREF_DEFAULT_MODE, MODE_SENKURO) ?: MODE_SENKURO

    private val includeSenkognitoInSearch: Boolean
        get() = preferences.getBoolean(PREF_SEARCH_INCLUDE_SKG, false)

    private val pageQuality: String
        get() = preferences.getString(PREF_PAGE_QUALITY, PAGE_ORIGINAL) ?: PAGE_ORIGINAL

    private val coverQuality: String
        get() = preferences.getString(PREF_COVER_QUALITY, COVER_ORIGINAL) ?: COVER_ORIGINAL

    private fun defaultModeBackends(): List<Backend> = when (defaultMode) {
        MODE_ALL -> listOf(Backend.SENKURO, Backend.SENKOGNITO)
        MODE_SENKOGNITO -> listOf(Backend.SENKOGNITO)
        else -> listOf(Backend.SENKURO)
    }

    override val supportsFilterFetching = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(3)

    // ── Settings Screen ──────────────────────────────────────────────────────

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_DEFAULT_MODE
            title = "Режим по умолчанию"
            entries = arrayOf("Только Senkuro", "Все (Senkuro + Senkognito)", "Только Senkognito (18+)")
            entryValues = arrayOf(MODE_SENKURO, MODE_ALL, MODE_SENKOGNITO)
            summary = "%s"
            setDefaultValue(MODE_SENKURO)
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SEARCH_INCLUDE_SKG
            title = "Включать Senkognito в текстовый поиск"
            summary = "Если фильтр «Сайт» оставлен по умолчанию, поиск по тексту всё равно будет искать и на Senkognito (18+)"
            setDefaultValue(false)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_PAGE_QUALITY
            title = "Качество страниц"
            entries = arrayOf("Оригинал (JPEG, mirai.senkuro.org)", "Сжатые (WebP, shiro.senkuro.org)")
            entryValues = arrayOf(PAGE_ORIGINAL, PAGE_COMPRESS)
            summary = "%s"
            setDefaultValue(PAGE_ORIGINAL)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_COVER_QUALITY
            title = "Качество обложек"
            entries = arrayOf("Оригинал (700×1000)", "Среднее (483×690)", "Превью (175×250)")
            entryValues = arrayOf(COVER_ORIGINAL, COVER_MAIN, COVER_PREVIEW)
            summary = "%s"
            setDefaultValue(COVER_ORIGINAL)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_DOMAIN
            title = "Домен (зеркало)"
            entries = arrayOf(".com (senkuro.com / senkognito.com)", ".me (senkuro.me / senkognito.me)")
            entryValues = arrayOf(DOMAIN_COM, DOMAIN_ME)
            summary = "%s"
            setDefaultValue(DOMAIN_COM)
        }.let(screen::addPreference)
    }

    private val dateFormat = DateTimeFormatter.ISO_DATE_TIME.withZone(ZoneOffset.UTC)

    // Кэш курсоров для пагинации каталога (tld|backend|key -> (page -> cursor))
    private val cursorCache = ConcurrentHashMap<String, ConcurrentHashMap<Int, String?>>()

    // Оперативный кэш backend|slug -> mangaId для быстрого fallback
    private val slugToIdCache = ConcurrentHashMap<String, String>()

    // Оперативный кэш teamId -> teamName (дублируется в SharedPreferences)
    private val teamNameCache = ConcurrentHashMap<String, String>()

    // ── Persistent Cache Helpers ─────────────────────────────────────────────

    private fun getCachedBranchId(backend: Backend, slug: String): String? =
        preferences.getString("$PREF_BRANCH_PREFIX${backend.name}|$slug", null)

    private fun removeCachedBranchId(backend: Backend, slug: String) {
        preferences.edit().remove("$PREF_BRANCH_PREFIX${backend.name}|$slug").apply()
    }

    private fun getCachedTachiId(backend: Backend, slug: String): String? =
        preferences.getString("$PREF_TACHI_ID_PREFIX${backend.name}|$slug", null)

    private fun saveCachedTachiId(backend: Backend, slug: String, mangaId: String) {
        val key = "$PREF_TACHI_ID_PREFIX${backend.name}|$slug"
        if (preferences.getString(key, null) != mangaId) {
            preferences.edit().putString(key, mangaId).apply()
        }
    }

    private fun removeCachedTachiId(backend: Backend, slug: String) {
        preferences.edit().remove("$PREF_TACHI_ID_PREFIX${backend.name}|$slug").apply()
    }

    private fun getCachedTeamName(teamId: String): String? =
        teamNameCache[teamId] ?: preferences.getString("$PREF_TEAM_PREFIX$teamId", null)?.also {
            teamNameCache[teamId] = it
        }

    private fun saveBranchAndTeams(
        backend: Backend,
        slug: String,
        branchId: String,
        teams: Map<String, String>,
    ) {
        val branchKey = "$PREF_BRANCH_PREFIX${backend.name}|$slug"
        val needBranchWrite = preferences.getString(branchKey, null) != branchId
        val changedTeams = teams.filter { (id, name) ->
            teamNameCache[id] != name && preferences.getString("$PREF_TEAM_PREFIX$id", null) != name
        }
        if (!needBranchWrite && changedTeams.isEmpty()) return

        preferences.edit().apply {
            if (needBranchWrite) putString(branchKey, branchId)
            changedTeams.forEach { (id, name) ->
                teamNameCache[id] = name
                putString("$PREF_TEAM_PREFIX$id", name)
            }
            apply()
        }
    }

    // ── HTTP / GraphQL Helpers ───────────────────────────────────────────────

    // Обычные браузерные заголовки (для Senkuro БЕЗ App-Id, чтобы не было задержки глав;
    // для Senkognito добавляем App-Id, чтобы веб-API отдавал 18+ / EXPLICIT тайтлы)
    private fun webHeaders(backend: Backend, tld: String): Headers = headers.newBuilder()
        .set("Origin", backend.siteUrl(tld))
        .set("Referer", "${backend.siteUrl(tld)}/")
        .apply {
            if (backend == Backend.SENKOGNITO) {
                set("App-Id", backend.appId)
            }
        }
        .build()

    // Специальные заголовки — ТОЛЬКО для поиска и fallback-запросов mangaTachiyomi*
    private fun tachiHeaders(backend: Backend): Headers = headers.newBuilder()
        .removeAll("Origin")
        .removeAll("Referer")
        .set("User-Agent", "Tachiyomi (+https://github.com/keiyoushi/extensions-source)")
        .set("Content-Type", "application/json")
        .set("App-Id", backend.appId)
        .set("App-Version", "060626")
        .build()

    private suspend fun webGraphQL(backend: Backend, body: RequestBody): Response {
        val tld = domainTld
        return client.post(backend.apiUrl(tld), webHeaders(backend, tld), Fetch.XHR, body)
    }

    private suspend fun tachiGraphQL(backend: Backend, body: RequestBody): Response =
        client.post(backend.apiUrl(domainTld), tachiHeaders(backend), Fetch.XHR, body)

    private suspend fun <T> safeCall(block: suspend () -> T): Pair<T?, Throwable?> = try {
        block() to null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null to e
    }

    // ── Image & URL Helpers ──────────────────────────────────────────────────

    private fun ImageDto?.pickCover(): String? = when (coverQuality) {
        COVER_MAIN -> this?.main?.url ?: this?.original?.url ?: this?.preview?.url
        COVER_PREVIEW -> this?.preview?.url ?: this?.main?.url ?: this?.original?.url
        else -> this?.original?.url ?: this?.main?.url ?: this?.preview?.url
    }

    private fun ImageDto?.pickPage(): String? = when (pageQuality) {
        PAGE_COMPRESS -> this?.compress?.url ?: this?.original?.url
        else -> this?.original?.url ?: this?.compress?.url
    }

    private fun encodeMangaUrl(backend: Backend, slug: String): String = when (backend) {
        Backend.SENKURO -> slug
        Backend.SENKOGNITO -> "$SKG_PREFIX$slug"
    }

    private fun decodeMangaUrl(raw: String): Pair<Backend, String> =
        if (raw.startsWith(SKG_PREFIX)) {
            Backend.SENKOGNITO to raw.removePrefix(SKG_PREFIX)
        } else {
            Backend.SENKURO to raw
        }

    private fun encodeWebChapterUrl(backend: Backend, chapterSlug: String): String = when (backend) {
        Backend.SENKURO -> chapterSlug
        Backend.SENKOGNITO -> "$SKG_PREFIX$chapterSlug"
    }

    private fun encodeTachiChapterUrl(
        backend: Backend,
        mangaId: String,
        chapterId: String,
        chapterSlug: String,
    ): String {
        val prefix = when (backend) {
            Backend.SENKURO -> TACHI_SENKURO_PREFIX
            Backend.SENKOGNITO -> TACHI_SKG_PREFIX
        }
        return "$prefix$mangaId,,$chapterId,,$chapterSlug"
    }

    // ── Catalog / Search ─────────────────────────────────────────────────────

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        fetchCatalogMulti(
            backends = defaultModeBackends(),
            page = page,
            orderField = "POPULARITY_SCORE",
            orderDirection = "DESC",
        )

    override suspend fun getLatestMangaList(page: Int): MangasPage =
        fetchCatalogMulti(
            backends = defaultModeBackends(),
            page = page,
            orderField = "LAST_CHAPTER_AT",
            orderDirection = "DESC",
        )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        var explicitBackends: List<Backend>? = null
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
                is BackendFilter -> explicitBackends = filter.selectedBackendsOrNull()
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
            val searchBackends = explicitBackends ?: if (includeSenkognitoInSearch) {
                listOf(Backend.SENKURO, Backend.SENKOGNITO)
            } else {
                defaultModeBackends()
            }
            return fetchBySearchQueryMulti(
                backends = searchBackends,
                page = page,
                query = cleanQuery,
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

        return fetchCatalogMulti(
            backends = explicitBackends ?: defaultModeBackends(),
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

    private suspend fun fetchBySearchQueryMulti(
        backends: List<Backend>,
        page: Int,
        query: String,
        orderField: String,
        orderDirection: String,
        types: Pair<List<String>, List<String>>,
        formats: Pair<List<String>, List<String>>,
        statuses: Pair<List<String>, List<String>>,
        translationStatuses: Pair<List<String>, List<String>>,
        ratings: Pair<List<String>, List<String>>,
        labels: Pair<List<String>, List<String>>,
    ): MangasPage = coroutineScope {
        val deferred = backends.map { backend ->
            async {
                safeCall {
                    fetchBySearchQuery(
                        backend = backend,
                        page = page,
                        query = query,
                        orderField = orderField,
                        orderDirection = orderDirection,
                        types = types,
                        formats = formats,
                        statuses = statuses,
                        translationStatuses = translationStatuses,
                        ratings = ratings,
                        labels = labels,
                    )
                }
            }
        }
        val results = deferred.map { it.await() }
        val pages = results.mapNotNull { it.first }
        if (pages.isEmpty()) {
            results.firstNotNullOfOrNull { it.second }?.let { throw it }
            return@coroutineScope MangasPage(emptyList(), hasNextPage = false)
        }

        val merged = mergeAndDeduplicate(pages.map { it.mangas })
        val hasNext = pages.any { it.hasNextPage }
        MangasPage(merged, hasNext)
    }

    private suspend fun fetchBySearchQuery(
        backend: Backend,
        page: Int,
        query: String,
        orderField: String,
        orderDirection: String,
        types: Pair<List<String>, List<String>>,
        formats: Pair<List<String>, List<String>>,
        statuses: Pair<List<String>, List<String>>,
        translationStatuses: Pair<List<String>, List<String>>,
        ratings: Pair<List<String>, List<String>>,
        labels: Pair<List<String>, List<String>>,
    ): MangasPage {
        val offset = (page - 1) * TACHI_OFFSET_COUNT
        val tachiOrderField = when (orderField) {
            "SCORE" -> "SCORE"
            else -> "POPULARITY_SCORE"
        }

        val variables = TachiSearchVariables(
            query = query,
            type = ExcludeIncludeDto(types.first, types.second).takeIf { it.isNotEmpty() },
            status = ExcludeIncludeDto(statuses.first, statuses.second).takeIf { it.isNotEmpty() },
            rating = ExcludeIncludeDto(ratings.first, ratings.second).takeIf { it.isNotEmpty() },
            format = ExcludeIncludeDto(formats.first, formats.second).takeIf { it.isNotEmpty() },
            translationStatus = ExcludeIncludeDto(translationStatuses.first, translationStatuses.second).takeIf { it.isNotEmpty() },
            label = ExcludeIncludeDto(labels.first, labels.second).takeIf { it.isNotEmpty() },
            orderBy = OrderByDto(direction = orderDirection, field = tachiOrderField),
            offset = offset,
        )

        val data = tachiGraphQL(
            backend,
            graphQLBody(
                operationName = "searchTachiyomiManga",
                query = TACHI_SEARCH_QUERY,
                variables = variables,
            ),
        ).parseGraphQLAs<TachiSearchResponseDto>()

        val mangas = data.mangaTachiyomiSearch.mangas.map { m ->
            if (m.id.isNotBlank()) slugToIdCache["${backend.name}|${m.slug}"] = m.id
            SManga.create().apply {
                url = encodeMangaUrl(backend, m.slug)
                title = m.titles.pickPreferred(m.originalName?.content)
                thumbnailUrl = m.cover.pickCover()
            }
        }

        return MangasPage(mangas, hasNextPage = mangas.size >= TACHI_OFFSET_COUNT)
    }

    private suspend fun fetchCatalogMulti(
        backends: List<Backend>,
        page: Int,
        orderField: String,
        orderDirection: String,
        types: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        formats: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        statuses: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        translationStatuses: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        ratings: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        labels: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
    ): MangasPage = coroutineScope {
        val deferred = backends.map { backend ->
            async {
                safeCall {
                    fetchCatalog(
                        backend = backend,
                        page = page,
                        orderField = orderField,
                        orderDirection = orderDirection,
                        types = types,
                        formats = formats,
                        statuses = statuses,
                        translationStatuses = translationStatuses,
                        ratings = ratings,
                        labels = labels,
                    )
                }
            }
        }
        val results = deferred.map { it.await() }
        val pages = results.mapNotNull { it.first }
        if (pages.isEmpty()) {
            results.firstNotNullOfOrNull { it.second }?.let { throw it }
            return@coroutineScope MangasPage(emptyList(), hasNextPage = false)
        }

        val merged = mergeAndDeduplicate(pages.map { it.mangas })
        val hasNext = pages.any { it.hasNextPage }
        MangasPage(merged, hasNext)
    }

    private suspend fun fetchCatalog(
        backend: Backend,
        page: Int,
        orderField: String,
        orderDirection: String,
        types: Pair<List<String>, List<String>>,
        formats: Pair<List<String>, List<String>>,
        statuses: Pair<List<String>, List<String>>,
        translationStatuses: Pair<List<String>, List<String>>,
        ratings: Pair<List<String>, List<String>>,
        labels: Pair<List<String>, List<String>>,
    ): MangasPage {
        val cacheKey = listOf(domainTld, backend.name, orderField, orderDirection, types, formats, statuses, translationStatuses, ratings, labels).joinToString("|")
        val pageMap = cursorCache.getOrPut(cacheKey) { ConcurrentHashMap() }
        if (page == 1) {
            pageMap.clear()
        }
        val afterCursor = if (page == 1) null else pageMap[page]
        // Этот сайт уже закончился на предыдущей странице — не запрашиваем 1-ю повторно
        if (page > 1 && afterCursor == null) {
            return MangasPage(emptyList(), hasNextPage = false)
        }

        val variables = WebMangasVariables(
            first = WEB_PAGE_SIZE,
            after = afterCursor,
            orderField = orderField,
            orderDirection = orderDirection,
            type = ExcludeIncludeDto(types.first, types.second).takeIf { it.isNotEmpty() },
            format = ExcludeIncludeDto(formats.first, formats.second).takeIf { it.isNotEmpty() },
            status = ExcludeIncludeDto(statuses.first, statuses.second).takeIf { it.isNotEmpty() },
            rating = ExcludeIncludeDto(ratings.first, ratings.second).takeIf { it.isNotEmpty() },
            label = ExcludeIncludeDto(labels.first, labels.second).takeIf { it.isNotEmpty() },
            translitionStatus = ExcludeIncludeDto(translationStatuses.first, translationStatuses.second).takeIf { it.isNotEmpty() },
        )

        val data = webGraphQL(
            backend,
            graphQLBody(
                operationName = "fetchMangas",
                query = WEB_MANGAS_QUERY,
                variables = variables,
            ),
        ).parseGraphQLAs<FetchMangasData>()

        val connection = data.mangas
        if (connection.pageInfo.hasNextPage && connection.pageInfo.endCursor != null) {
            pageMap[page + 1] = connection.pageInfo.endCursor
        }

        val mangas = connection.edges.map { edge ->
            val node = edge.node
            if (node.id.isNotBlank()) slugToIdCache["${backend.name}|${node.slug}"] = node.id
            SManga.create().apply {
                url = encodeMangaUrl(backend, node.slug)
                title = node.titles.pickPreferred(node.originalName?.content)
                thumbnailUrl = node.cover.pickCover()
            }
        }
        return MangasPage(mangas, connection.pageInfo.hasNextPage)
    }

    private fun mergeAndDeduplicate(lists: List<List<SManga>>): List<SManga> {
        val seenSlugs = mutableSetOf<String>()
        val result = mutableListOf<SManga>()
        val maxSize = lists.maxOfOrNull { it.size } ?: 0

        for (i in 0 until maxSize) {
            for (list in lists) {
                val item = list.getOrNull(i) ?: continue
                val (_, slug) = decodeMangaUrl(item.url)
                if (seenSlugs.add(slug)) {
                    result += item
                }
            }
        }
        return result
    }

    // ── Details / Chapters (Web first + cache + automatic fallback) ──────────

    override fun getMangaUrl(manga: SManga): String {
        val (backend, slug) = decodeMangaUrl(manga.url)
        return "${backend.siteUrl(domainTld)}/manga/$slug"
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val mangaIndex = segments.indexOf("manga")
        val slug = segments.getOrNull(mangaIndex + 1) ?: return null
        val preferred = if (url.host.contains("senkognito", ignoreCase = true)) {
            Backend.SENKOGNITO
        } else {
            Backend.SENKURO
        }
        val order = listOf(preferred) + Backend.entries.filter { it != preferred }

        for (backend in order) {
            val (detail, _) = safeCall { fetchMangaDetail(backend, slug) }
            if (detail != null) return detail.toSManga(backend)
        }
        for (backend in order) {
            val mangaId = resolveMangaId(backend, slug) ?: continue
            val (detail, _) = safeCall { fetchTachiMangaDetail(backend, mangaId) }
            if (detail != null) return detail.toSManga(backend)
        }
        return null
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) {
            return SMangaUpdate(manga = manga, chapters = chapters)
        }

        val (primaryBackend, slug) = decodeMangaUrl(manga.url)

        // Быстрый путь для массового обновления библиотеки (1 запрос вместо 2)
        if (!fetchDetails && fetchChapters) {
            val cachedBranch = getCachedBranchId(primaryBackend, slug)
            if (cachedBranch != null) {
                val (chs, _) = safeCall { fetchChaptersByBranch(primaryBackend, cachedBranch) }
                if (!chs.isNullOrEmpty()) {
                    return SMangaUpdate(manga = manga, chapters = chs)
                }
                removeCachedBranchId(primaryBackend, slug)
            }

            val cachedTachiId = getCachedTachiId(primaryBackend, slug)
            if (cachedTachiId != null) {
                val (chs, _) = safeCall { fetchTachiChapters(primaryBackend, cachedTachiId) }
                if (!chs.isNullOrEmpty()) {
                    return SMangaUpdate(manga = manga, chapters = chs)
                }
                removeCachedTachiId(primaryBackend, slug)
            }
        }

        val order = listOf(primaryBackend) + Backend.entries.filter { it != primaryBackend }
        var lastError: Throwable? = null

        // 1. Сначала веб-API без задержки глав
        for (backend in order) {
            val (detail, err) = safeCall { fetchMangaDetail(backend, slug) }
            if (err != null) lastError = err
            if (detail != null) {
                if (detail.id.isNotBlank()) slugToIdCache["${backend.name}|${detail.slug}"] = detail.id
                val updatedManga = if (fetchDetails) detail.toSManga(backend) else manga
                val updatedChapters = if (fetchChapters) {
                    fetchAllChapters(backend, detail)
                } else {
                    cachePrimaryBranchAndTeams(backend, detail)
                    chapters
                }
                return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
            }
        }

        // 2. Fallback на mangaTachiyomi* для скрытых на вебе тайтлов (например, the-devil-butler)
        for (backend in order) {
            val mangaId = resolveMangaId(backend, slug) ?: continue
            val (tachiDetail, err) = safeCall {
                if (fetchDetails) fetchTachiMangaDetail(backend, mangaId) else null
            }
            if (err != null) lastError = err
            if (fetchDetails && tachiDetail == null) continue

            val updatedManga = if (fetchDetails) tachiDetail!!.toSManga(backend) else manga
            val updatedChapters = if (fetchChapters) {
                val (chs, chErr) = safeCall { fetchTachiChapters(backend, mangaId) }
                if (chErr != null) {
                    lastError = chErr
                    continue
                }
                chs.orEmpty()
            } else {
                chapters
            }
            saveCachedTachiId(backend, slug, mangaId)
            return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
        }

        throw lastError ?: IllegalStateException("Manga not found: $slug")
    }

    private suspend fun fetchMangaDetail(backend: Backend, slug: String): MangaDetailDto? = webGraphQL(
        backend,
        graphQLBody(
            operationName = "fetchManga",
            query = WEB_MANGA_QUERY,
            variables = WebMangaVariables(slug = slug),
        ),
    ).parseGraphQLAs<FetchMangaData>().manga

    private suspend fun resolveMangaId(backend: Backend, slug: String): String? {
        val cacheKey = "${backend.name}|$slug"
        slugToIdCache[cacheKey]?.let { return it }
        getCachedTachiId(backend, slug)?.let {
            slugToIdCache[cacheKey] = it
            return it
        }

        val queryText = slug.replace('-', ' ').trim()

        val (tachiSearch, _) = safeCall {
            tachiGraphQL(
                backend,
                graphQLBody(
                    operationName = "searchTachiyomiManga",
                    query = TACHI_SEARCH_QUERY,
                    variables = TachiSearchVariables(query = queryText, offset = 0),
                ),
            ).parseGraphQLAs<TachiSearchResponseDto>()
        }

        tachiSearch?.mangaTachiyomiSearch?.mangas?.forEach { m ->
            slugToIdCache["${backend.name}|${m.slug}"] = m.id
        }
        return slugToIdCache[cacheKey]
    }

    private suspend fun fetchTachiMangaDetail(backend: Backend, mangaId: String): TachiMangaDto? = tachiGraphQL(
        backend,
        graphQLBody(
            operationName = "fetchTachiyomiManga",
            query = TACHI_DETAILS_QUERY,
            variables = TachiMangaVariables(mangaId = mangaId),
        ),
    ).parseGraphQLAs<TachiMangaInfoResponseDto>().mangaTachiyomiInfo

    private suspend fun fetchTachiChapters(backend: Backend, mangaId: String): List<SChapter> {
        val data = tachiGraphQL(
            backend,
            graphQLBody(
                operationName = "fetchTachiyomiChapters",
                query = TACHI_CHAPTERS_QUERY,
                variables = TachiChaptersVariables(mangaId = mangaId),
            ),
        ).parseGraphQLAs<TachiChaptersResponseDto>().mangaTachiyomiChapters

        val teamsMap = data.teams.associateBy { it.id }

        return data.chapters.map { ch ->
            SChapter.create().apply {
                url = encodeTachiChapterUrl(backend, mangaId, ch.id, ch.slug)
                chapterNumber = ch.number.toFloatOrNull() ?: -1f
                name = buildChapterName(ch.volume, ch.number, ch.name)
                dateUpload = dateFormat.tryParseZonedDateTime(ch.updatedAt ?: ch.createdAt)
                scanlators = ch.teamIds.mapNotNull { teamsMap[it]?.name }
            }
        }
    }

    private fun formatCount(count: Int): String =
        count.toString()
            .reversed()
            .chunked(3)
            .joinToString(" ")
            .reversed()

    private fun formatAlternativeNames(
        originalName: I18nTitle?,
        alternativeNames: List<I18nTitle>,
        mainTitle: String,
    ): String {
        val list = buildList {
            originalName?.content?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            alternativeNames.forEach { t ->
                t.content.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
            .distinct()
            .filterNot { it.equals(mainTitle, ignoreCase = true) }
        return list.joinToString(" / ")
    }

    private fun MangaDetailDto.toSManga(backend: Backend): SManga = SManga.create().apply {
        val mainTitle = titles.pickPreferred(originalName?.content)
        url = encodeMangaUrl(backend, slug)
        title = mainTitle
        thumbnailUrl = cover.pickCover()
        author = mainStaff
            .filter { staff -> staff.roles.any { it == "STORY" || it == "STORY_AND_ART" || it == "ORIGINAL_CREATOR" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        artist = mainStaff
            .filter { staff -> staff.roles.any { it == "ART" || it == "STORY_AND_ART" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        description = buildString {
            val metaParts = buildList {
                val s = this@toSManga.score
                if (s != null && s > 0.0) {
                    val scoreStr = String.format(Locale.US, "%.2f", s)
                    val votes = scoreDistributions.sumOf { it.count }
                    if (votes > 0) {
                        add("★ $scoreStr (${formatCount(votes)} оц.)")
                    } else {
                        add("★ $scoreStr")
                    }
                }
                val year = releasedOn?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) }
                if (year != null) {
                    add("$year г.")
                }
            }
            if (metaParts.isNotEmpty()) {
                append(metaParts.joinToString(" • "), "\n\n")
            }
            val altNames = formatAlternativeNames(originalName, alternativeNames, mainTitle)
            if (altNames.isNotEmpty()) {
                append("Альтернативные названия:\n", altNames, "\n\n")
            }
            val desc = localizations
                .firstOrNull { it.lang.equals("RU", ignoreCase = true) }
                ?.description
                ?.let(::extractTiptapText)
                ?.ifBlank { null }
                ?: localizations.firstOrNull()?.description?.let(::extractTiptapText)
            append(desc.orEmpty())
        }.trim().ifBlank { null }
        status = parseStatus(this@toSManga.status)
        genres = buildGenres(type, this@toSManga.rating, formats, labels)
    }

    private fun TachiMangaDto.toSManga(backend: Backend): SManga = SManga.create().apply {
        val mainTitle = titles.pickPreferred(originalName?.content)
        url = encodeMangaUrl(backend, slug)
        title = mainTitle
        thumbnailUrl = cover.pickCover()
        author = mainStaff
            .filter { staff -> staff.roles.any { it == "STORY" || it == "STORY_AND_ART" || it == "ORIGINAL_CREATOR" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        artist = mainStaff
            .filter { staff -> staff.roles.any { it == "ART" || it == "STORY_AND_ART" } }
            .joinToString { it.person.name }
            .ifBlank { null }
        description = buildString {
            val altNames = formatAlternativeNames(originalName, alternativeNames, mainTitle)
            if (altNames.isNotEmpty()) {
                append("Альтернативные названия:\n", altNames, "\n\n")
            }
            val desc = localizations.firstOrNull { it.lang.equals("RU", ignoreCase = true) }?.description
                ?: localizations.firstOrNull()?.description
            append(desc.orEmpty())
            append("\n\n—\nИсточник: запасной API (возможна задержка глав)")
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

    private fun pickPrimaryBranch(detail: MangaDetailDto): BranchDto? =
        detail.branches.firstOrNull { it.primaryBranch }
            ?: detail.branches.firstOrNull { it.lang.equals("RU", ignoreCase = true) }
            ?: detail.branches.firstOrNull()

    private fun cachePrimaryBranchAndTeams(backend: Backend, detail: MangaDetailDto): BranchDto? {
        val branch = pickPrimaryBranch(detail) ?: return null
        val freshTeams = buildMap {
            (branch.primaryTeamActivities + branch.teamActivities).forEach { act ->
                act.team?.let { put(it.id, it.name) }
            }
        }
        saveBranchAndTeams(backend, detail.slug, branch.id, freshTeams)
        return branch
    }

    private suspend fun fetchAllChapters(backend: Backend, detail: MangaDetailDto): List<SChapter> {
        val branch = cachePrimaryBranchAndTeams(backend, detail) ?: return emptyList()
        return fetchChaptersByBranch(backend, branch.id)
    }

    private suspend fun fetchChaptersByBranch(backend: Backend, branchId: String): List<SChapter> {
        val result = mutableListOf<SChapter>()
        var cursor: String? = null

        do {
            val variables = WebChaptersVariables(
                branchId = branchId,
                after = cursor,
                orderBy = OrderByDto(direction = "DESC", field = "NUMBER"),
            )
            val data = webGraphQL(
                backend,
                graphQLBody(
                    operationName = "fetchMangaChapters",
                    query = WEB_CHAPTERS_QUERY,
                    variables = variables,
                ),
            ).parseGraphQLAs<FetchChaptersData>()

            val conn = data.mangaChapters
            conn.edges.forEach { edge ->
                val ch = edge.node
                result += SChapter.create().apply {
                    url = encodeWebChapterUrl(backend, ch.slug)
                    chapterNumber = ch.number.toFloatOrNull() ?: -1f
                    name = buildChapterName(ch.volume, ch.number, ch.name)
                    dateUpload = dateFormat.tryParseZonedDateTime(ch.createdAt)
                    scanlators = ch.teamIds.mapNotNull(::getCachedTeamName)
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
        val raw = chapter.url
        return when {
            raw.startsWith(TACHI_SKG_PREFIX) -> fetchTachiPages(Backend.SENKOGNITO, raw.removePrefix(TACHI_SKG_PREFIX))
            raw.startsWith(TACHI_SENKURO_PREFIX) -> fetchTachiPages(Backend.SENKURO, raw.removePrefix(TACHI_SENKURO_PREFIX))
            raw.startsWith(SKG_PREFIX) -> fetchWebPages(Backend.SENKOGNITO, raw.removePrefix(SKG_PREFIX))
            else -> fetchWebPages(Backend.SENKURO, raw)
        }
    }

    private suspend fun fetchTachiPages(backend: Backend, encoded: String): List<Page> {
        val parts = encoded.split(",,")
        val mangaId = parts.getOrNull(0) ?: ""
        val chapterId = parts.getOrNull(1) ?: ""
        val pagesDto = tachiGraphQL(
            backend,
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

    private suspend fun fetchWebPages(backend: Backend, chapterSlug: String): List<Page> {
        val data = webGraphQL(
            backend,
            graphQLBody(
                operationName = "fetchMangaChapter",
                query = WEB_CHAPTER_QUERY,
                variables = WebChapterVariables(slug = chapterSlug),
            ),
        ).parseGraphQLAs<FetchChapterData>()

        val pages = data.mangaChapter?.pages.orEmpty()

        return pages
            .sortedBy { it.number }
            .mapIndexed { index, page ->
                val imgUrl = page.image.pickPage()
                    ?: throw IllegalStateException("Missing image URL on page ${page.number}")
                Page(index, imageUrl = imgUrl)
            }
    }

    // ── Filters ──────────────────────────────────────────────────────────────

    override suspend fun fetchFilterData(): JsonElement = coroutineScope {
        val deferred = Backend.entries.map { backend ->
            async {
                safeCall {
                    webGraphQL(
                        backend,
                        graphQLBody(
                            operationName = "fetchMangaFilters",
                            query = WEB_FILTERS_QUERY,
                            variables = EmptyVariables,
                        ),
                    ).parseGraphQLAs<FetchFiltersData>()
                }
            }
        }
        val allLabels = deferred.flatMap { it.await().first?.allLabels.orEmpty() }

        buildJsonArray {
            allLabels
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
                add(BackendFilter())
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

    private class BackendFilter : Filter.Select<String>(
        "Сайт",
        arrayOf("По умолчанию (из настроек)", "Только Senkuro", "Все (Senkuro + Senkognito)", "Только Senkognito (18+)"),
    ) {
        fun selectedBackendsOrNull(): List<Backend>? = when (state) {
            1 -> listOf(Backend.SENKURO)
            2 -> listOf(Backend.SENKURO, Backend.SENKOGNITO)
            3 -> listOf(Backend.SENKOGNITO)
            else -> null
        }
    }

    private class SortFilter : Filter.Sort(
        "Сортировка",
        arrayOf("По популярности", "Последняя глава", "По рейтингу"),
        Selection(index = 0, ascending = false),
    ) {
        fun selectedField(): String = when (state?.index) {
            1 -> "LAST_CHAPTER_AT"
            2 -> "SCORE"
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
        private const val SKG_PREFIX = "skg::"
        private const val TACHI_SENKURO_PREFIX = "tachi::"
        private const val TACHI_SKG_PREFIX = "tachiskg::"
        private const val WEB_PAGE_SIZE = 20
        private const val TACHI_OFFSET_COUNT = 10

        private const val ROOT_THEMES = "TEFCRUw6NQ"
        private const val ROOT_SETTING = "TEFCRUw6NA"
        private const val ROOT_ELEMENTS = "TEFCRUw6Ng"
        private const val ROOT_TRAITS = "TEFCRUw6Mw"
        private const val ROOT_DEMOGRAPHY = "TEFCRUw6Nw"

        private const val PREF_BRANCH_PREFIX = "branch|"
        private const val PREF_TACHI_ID_PREFIX = "tachi_id|"
        private const val PREF_TEAM_PREFIX = "team|"

        private const val PREF_DEFAULT_MODE = "pref_default_mode"
        private const val MODE_SENKURO = "senkuro"
        private const val MODE_ALL = "all"
        private const val MODE_SENKOGNITO = "senkognito"

        private const val PREF_SEARCH_INCLUDE_SKG = "pref_search_include_skg"

        private const val PREF_PAGE_QUALITY = "pref_page_quality"
        private const val PAGE_ORIGINAL = "original"
        private const val PAGE_COMPRESS = "compress"

        private const val PREF_COVER_QUALITY = "pref_cover_quality"
        private const val COVER_ORIGINAL = "original"
        private const val COVER_MAIN = "main"
        private const val COVER_PREVIEW = "preview"

        private const val PREF_DOMAIN = "pref_domain"
        private const val DOMAIN_COM = "com"
        private const val DOMAIN_ME = "me"
    }
}
