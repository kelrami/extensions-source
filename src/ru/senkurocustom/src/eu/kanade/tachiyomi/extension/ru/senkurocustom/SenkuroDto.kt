package eu.kanade.tachiyomi.extension.ru.senkurocustom

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ── Web GraphQL wrapper (Persisted Queries) ──────────────────────────────────

@Serializable
data class GraphQLRequest(
    val operationName: String,
    val variables: JsonObject? = null,
    val extensions: PersistedExtensions,
)

@Serializable
data class PersistedExtensions(
    val persistedQuery: PersistedQuery,
)

@Serializable
data class PersistedQuery(
    val sha256Hash: String,
    val version: Int,
)

@Serializable
data class GraphQLResponse<T>(
    val data: T? = null,
    val errors: List<GraphQLError>? = null,
)

@Serializable
data class GraphQLError(
    val message: String,
)

@Serializable
data class PageInfo(
    val hasNextPage: Boolean = false,
    val endCursor: String? = null,
)

@Serializable
data class Edge<T>(
    val node: T,
)

@Serializable
data class Connection<T>(
    val edges: List<Edge<T>> = emptyList(),
    val pageInfo: PageInfo = PageInfo(),
)

// ── Common DTOs ──────────────────────────────────────────────────────────────

@Serializable
data class I18nTitle(
    val lang: String = "",
    val content: String = "",
)

@Serializable
data class ImageSize(
    val url: String = "",
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
data class ImageDto(
    val original: ImageSize? = null,
    val main: ImageSize? = null,
    val preview: ImageSize? = null,
    val compress: ImageSize? = null,
)

@Serializable
data class LabelDto(
    val id: String = "",
    val rootId: String? = null,
    val slug: String = "",
    val titles: List<I18nTitle> = emptyList(),
)

@Serializable
data class MainStaffDto(
    val roles: List<String> = emptyList(),
    val person: PersonDto,
)

@Serializable
data class PersonDto(
    val name: String,
)

// ── fetchMangaFilters ────────────────────────────────────────────────────────

@Serializable
data class FetchFiltersData(
    val allLabels: List<LabelDto> = emptyList(),
)

// ── fetchMangas ──────────────────────────────────────────────────────────────

@Serializable
data class FetchMangasData(
    val mangas: Connection<MangaCardDto>,
)

@Serializable
data class MangaCardDto(
    val id: String = "",
    val slug: String,
    val originalName: I18nTitle? = null,
    val titles: List<I18nTitle> = emptyList(),
    val status: String? = null,
    val type: String? = null,
    val rating: String? = null,
    val cover: ImageDto? = null,
)

// ── search (originalName здесь строка!) ──────────────────────────────────────

@Serializable
data class SearchData(
    val search: Connection<SearchMangaDto>,
)

@Serializable
data class SearchMangaDto(
    val id: String = "",
    val slug: String,
    val originalName: String = "",
    val titles: List<I18nTitle> = emptyList(),
    val mangaType: String? = null,
    val mangaStatus: String? = null,
    val mangaRating: String? = null,
    val translitionStatus: String? = null,
    val score: Double? = null,
    val cover: ImageDto? = null,
)

// ── fetchManga ───────────────────────────────────────────────────────────────

@Serializable
data class FetchMangaData(
    val manga: MangaDetailDto? = null,
)

@Serializable
data class MangaDetailDto(
    val id: String = "",
    val slug: String,
    val originalName: I18nTitle? = null,
    val titles: List<I18nTitle> = emptyList(),
    val alternativeNames: List<I18nTitle> = emptyList(),
    val localizations: List<LocalizationDto> = emptyList(),
    val type: String? = null,
    val status: String? = null,
    val rating: String? = null,
    val formats: List<String> = emptyList(),
    val labels: List<LabelDto> = emptyList(),
    val branches: List<BranchDto> = emptyList(),
    val mainStaff: List<MainStaffDto> = emptyList(),
    val cover: ImageDto? = null,
)

@Serializable
data class LocalizationDto(
    val lang: String = "",
    val description: JsonArray? = null,
)

@Serializable
data class BranchDto(
    val id: String,
    val lang: String = "",
    val chapters: Int = 0,
    val primaryBranch: Boolean = false,
    val primaryTeamActivities: List<TeamActivityDto> = emptyList(),
    val teamActivities: List<TeamActivityDto> = emptyList(),
)

@Serializable
data class TeamActivityDto(
    val team: TeamDto? = null,
)

@Serializable
data class TeamDto(
    val id: String,
    val name: String,
)

// ── fetchMangaChapters ───────────────────────────────────────────────────────

@Serializable
data class FetchChaptersData(
    val mangaChapters: Connection<ChapterDto>,
)

@Serializable
data class ChapterDto(
    val id: String = "",
    val slug: String,
    val teamIds: List<String> = emptyList(),
    val name: String? = null,
    val number: String = "",
    val volume: String? = null,
    val createdAt: String? = null,
)

// ── fetchMangaChapter ────────────────────────────────────────────────────────

@Serializable
data class FetchChapterData(
    val mangaChapter: ChapterDetailDto? = null,
)

@Serializable
data class ChapterDetailDto(
    val id: String = "",
    val slug: String = "",
    val pages: List<ChapterPageDto> = emptyList(),
)

@Serializable
data class ChapterPageDto(
    val id: String = "",
    val number: Int = 0,
    val image: ImageDto? = null,
)

// ── Fallback & full search: mangaTachiyomi* DTOs & queries ───────────────────

@Serializable
data class TachiSearchResponseDto(
    val mangaTachiyomiSearch: TachiSearchesDto,
)

@Serializable
data class TachiSearchesDto(
    val mangas: List<TachiSearchMangaDto> = emptyList(),
)

@Serializable
data class TachiSearchMangaDto(
    val id: String,
    val slug: String,
    val originalName: I18nTitle? = null,
    val titles: List<I18nTitle> = emptyList(),
    val cover: ImageDto? = null,
)

@Serializable
data class TachiMangaInfoResponseDto(
    val mangaTachiyomiInfo: TachiMangaDto? = null,
)

@Serializable
data class TachiMangaDto(
    val id: String,
    val slug: String,
    val titles: List<I18nTitle> = emptyList(),
    val originalName: I18nTitle? = null,
    val alternativeNames: List<I18nTitle> = emptyList(),
    val localizations: List<TachiLocalizationDto> = emptyList(),
    val type: String? = null,
    val status: String? = null,
    val rating: String? = null,
    val formats: List<String> = emptyList(),
    val labels: List<LabelDto> = emptyList(),
    val mainStaff: List<MainStaffDto> = emptyList(),
    val cover: ImageDto? = null,
)

@Serializable
data class TachiLocalizationDto(
    val lang: String = "",
    val description: String? = null,
)

@Serializable
data class TachiChaptersResponseDto(
    val mangaTachiyomiChapters: TachiChaptersDto,
)

@Serializable
data class TachiChaptersDto(
    val chapters: List<TachiChapterDto> = emptyList(),
    val teams: List<TachiTeamDto> = emptyList(),
)

@Serializable
data class TachiChapterDto(
    val id: String,
    val branchId: String = "",
    val teamIds: List<String> = emptyList(),
    val slug: String,
    val name: String? = null,
    val number: String,
    val volume: String = "",
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class TachiTeamDto(
    val id: String,
    val name: String,
)

@Serializable
data class TachiChapterPagesResponseDto(
    val mangaTachiyomiChapterPages: TachiChapterPagesDto,
)

@Serializable
data class TachiChapterPagesDto(
    val pages: List<TachiChapterPageDto> = emptyList(),
)

@Serializable
data class TachiChapterPageDto(
    val url: String,
)

@Serializable
data class TachiExcludeInclude(
    val include: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
) {
    fun isNotEmpty(): Boolean = include.isNotEmpty() || exclude.isNotEmpty()
}

@Serializable
data class TachiOrderByDto(
    val direction: String,
    val field: String,
)

@Serializable
data class TachiSearchVariables(
    val query: String? = null,
    val type: TachiExcludeInclude? = null,
    val status: TachiExcludeInclude? = null,
    val rating: TachiExcludeInclude? = null,
    val format: TachiExcludeInclude? = null,
    val translationStatus: TachiExcludeInclude? = null,
    val label: TachiExcludeInclude? = null,
    val orderBy: TachiOrderByDto? = null,
    val offset: Int? = 0,
)

@Serializable
data class TachiMangaVariables(
    val mangaId: String,
)

@Serializable
data class TachiChaptersVariables(
    val mangaId: String,
)

@Serializable
data class TachiChapterPagesVariables(
    val mangaId: String,
    val chapterId: String,
)

val TACHI_SEARCH_QUERY = $$"""
query searchTachiyomiManga(
  $query: String,
  $type: MangaTachiyomiSearchTypeFilter,
  $status: MangaTachiyomiSearchStatusFilter,
  $rating: MangaTachiyomiSearchRatingFilter,
  $format: MangaTachiyomiSearchFormatFilter,
  $translationStatus: MangaTachiyomiSearchTranslationStatusFilter,
  $label: MangaTachiyomiSearchLabelFilter,
  $orderBy: MangaTachiyomiOrder,
  $offset: Int
) {
  mangaTachiyomiSearch(
    query: $query,
    type: $type,
    status: $status,
    rating: $rating,
    format: $format,
    translationStatus: $translationStatus,
    label: $label,
    orderBy: $orderBy,
    offset: $offset
  ) {
    mangas {
      id
      slug
      originalName { lang content }
      titles { lang content }
      cover {
        original { url }
      }
    }
  }
}
"""

val TACHI_DETAILS_QUERY = $$"""
query fetchTachiyomiManga($mangaId: ID!) {
  mangaTachiyomiInfo(mangaId: $mangaId) {
    id
    slug
    originalName { lang content }
    titles { lang content }
    alternativeNames { lang content }
    localizations { lang description }
    type
    rating
    status
    formats
    labels {
      id
      rootId
      slug
      titles { lang content }
    }
    cover {
      original { url }
    }
    mainStaff {
      roles
      person { name }
    }
  }
}
"""

val TACHI_CHAPTERS_QUERY = $$"""
query fetchTachiyomiChapters($mangaId: ID!) {
  mangaTachiyomiChapters(mangaId: $mangaId) {
    chapters {
      id
      slug
      branchId
      name
      teamIds
      number
      volume
      createdAt
      updatedAt
    }
    teams {
      id
      name
    }
  }
}
"""

val TACHI_PAGES_QUERY = $$"""
query fetchTachiyomiChapterPages($mangaId: ID!, $chapterId: ID!) {
  mangaTachiyomiChapterPages(mangaId: $mangaId, chapterId: $chapterId) {
    pages {
      url
    }
  }
}
"""

// ── Helpers ──────────────────────────────────────────────────────────────────

fun List<I18nTitle>.pickPreferred(fallback: String? = null): String {
    return firstOrNull { it.lang.equals("RU", ignoreCase = true) }?.content
        ?: firstOrNull { it.lang.equals("EN", ignoreCase = true) }?.content
        ?: firstOrNull()?.content
        ?: fallback
        ?: ""
}

fun getTypeDisplayName(slug: String?): String? = when (slug) {
    "MANGA" -> "Манга"
    "MANHWA" -> "Манхва"
    "MANHUA" -> "Маньхуа"
    "COMICS" -> "Комикс"
    "OEL_MANGA" -> "OEL Манга"
    "RU_MANGA" -> "РуМанга"
    else -> null
}

fun getAgeDisplayName(slug: String?): String? = when (slug) {
    "GENERAL" -> "0+"
    "SENSITIVE" -> "12+"
    "QUESTIONABLE" -> "16+"
    "EXPLICIT" -> "18+"
    else -> null
}

fun getFormatDisplayName(slug: String?): String? = when (slug) {
    "DIGEST" -> "Сборник"
    "DOUJINSHI" -> "Додзинси"
    "IN_COLOR" -> "В цвете"
    "SINGLE" -> "Сингл"
    "WEB" -> "Веб"
    "WEBTOON" -> "Вебтун"
    "YONKOMA" -> "Ёнкома"
    "SHORT" -> "Short"
    else -> null
}

fun extractTiptapText(element: JsonElement?): String {
    if (element == null) return ""
    val sb = StringBuilder()

    fun walk(node: JsonElement) {
        when (node) {
            is JsonArray -> node.forEach { walk(it) }
            is JsonObject -> {
                val type = (node["type"] as? JsonPrimitive)?.contentOrNull
                val text = (node["text"] as? JsonPrimitive)?.contentOrNull
                if (text != null) {
                    sb.append(text)
                }
                if (type == "hardBreak") {
                    sb.append('\n')
                }
                node["content"]?.let { walk(it) }
                if (type == "paragraph" || type == "heading" || type == "listItem") {
                    sb.append("\n\n")
                }
            }
            else -> Unit
        }
    }

    walk(element)
    return sb.toString().trim()
}
