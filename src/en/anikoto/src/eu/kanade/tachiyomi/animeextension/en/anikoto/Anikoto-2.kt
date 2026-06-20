package eu.kanade.tachiyomi.animeextension.en.anikoto

import android.util.Log
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.ParsedAnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelFlatMapBlocking
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Anikoto (anikototv.to)
 *
 * NOTE ON CONFIDENCE LEVELS — read before wiring this into the repo build:
 *
 * Anikoto runs on what is structurally an identical theme/CMS to the AniWave clone
 * family (verified by diffing saved HTML against the AniWave extension source):
 * identical class names (div.ani.items, div.item, div.ani.poster, a.name.d-title,
 * div.bmeta, div.synopsis, the episode <li data-id data-num data-mal data-slug
 * data-timestamp data-sub data-dub data-ids> markup, #w-servers .servers .type
 * structure, /filter, /most-viewed, /latest-updated, /genre/<slug>, /status/<slug>
 * routes). Because of that, everything through episode listing below is high
 * confidence — it was checked directly against two real saved pages.
 *
 * The VIDEO EXTRACTION section is NOT verified against real network traffic and is
 * marked accordingly. The one hard fact we have is that the player iframe loads
 * from vidtube.site (https://vidtube.site/stream/<token>/sub?autostart=true), found
 * embedded in a saved MHTML episode page. The ajax endpoints feeding that token
 * in are inferred by analogy with the AniWave clone pattern, not confirmed for this
 * domain. Search "TODO(verify)" for every spot that needs a real network capture
 * (Chrome DevTools → Network → XHR/Fetch, while loading + playing an episode) to
 * confirm or correct.
 */
class Anikoto :
    ParsedAnimeHttpSource(),
    ConfigurableAnimeSource {

    override val name = "Anikoto"

    override val baseUrl: String
        get() = preferences.getString(PREF_CUSTOM_DOMAIN_KEY, null)?.takeIf { it.isNotBlank() }
            ?: PREF_DOMAIN_DEFAULT

    override val lang = "en"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val refererHeaders = headers.newBuilder()
        .add("Referer", "$baseUrl/")
        .build()

    private val useEnglish get() = preferences.getString(PREF_TITLE_LANG_KEY, PREF_TITLE_LANG_DEFAULT) == "English"

    // ============================== Popular ================================

    override fun popularAnimeRequest(page: Int): Request = GET(
        baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("most-viewed")
            addQueryParameter("page", page.toString())
        }.build(),
        refererHeaders,
    )

    override fun popularAnimeSelector(): String = "div.ani.items > div.item"

    override fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        element.selectFirst("div.info a.name")?.let { a ->
            setUrlWithoutDomain(EP_URL_SUFFIX_REGEX.replace(a.attr("href"), ""))
            title = getTitle(a)
        }
        thumbnail_url = element.selectFirst("div.ani.poster img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
    }

    // TODO(verify): no listing page with pagination was in the captured sample;
    // this Bootstrap-style selector matches the theme's CSS (.pagination exists
    // in the stylesheet) but the exact markup on /most-viewed wasn't confirmed.
    override fun popularAnimeNextPageSelector(): String = "ul.pagination > li.active ~ li"

    // =============================== Latest =================================

    override fun latestUpdatesRequest(page: Int): Request = GET(
        baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("latest-updated")
            addQueryParameter("page", page.toString())
        }.build(),
        refererHeaders,
    )

    override fun latestUpdatesSelector() = popularAnimeSelector()
    override fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)
    override fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    // =============================== Search ==================================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("filter")
            if (query.isNotBlank()) addQueryParameter("keyword", query)
            filters.forEach { filter ->
                when (filter) {
                    is GenreFilter -> filter.toUriPart().takeIf { it.isNotBlank() }
                        ?.let { addQueryParameter("genre[]", it) }
                    is StatusFilter -> filter.toUriPart().takeIf { it.isNotBlank() }
                        ?.let { addQueryParameter("status[]", it) }
                    else -> {}
                }
            }
            addQueryParameter("page", page.toString())
        }.build()
        return GET(url, refererHeaders)
    }

    override fun searchAnimeSelector() = popularAnimeSelector()
    override fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)
    override fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Genre/status filters are combined with text search"),
        GenreFilter(),
        StatusFilter(),
    )

    // =========================== Anime Details ===============================

    override fun animeDetailsParse(document: Document): SAnime {
        val titleElement = document.selectFirst("h1.title, h2.title")
        return SAnime.create().apply {
            setUrlWithoutDomain(EP_URL_SUFFIX_REGEX.replace(document.location(), ""))
            titleElement?.let { getTitle(it) }?.takeIf(String::isNotBlank)?.let { title = it }
            genre = document.select("div.bmeta div:contains(Genres) > span > a").joinToString(", ") { it.text().trim() }
            author = document.select("div.bmeta div:contains(Studios) > span > a").joinToString(", ") { it.text().trim() }
            status = parseStatus(document.select("div.bmeta div:contains(Status) > span").text())
            description = buildDescription(document, titleElement)
        }
    }

    private fun getTitle(element: Element): String {
        val enTitle = element.text().trim().takeIf(String::isNotBlank)
        val jpTitle = element.attr("data-jp").trim().takeIf(String::isNotBlank)
        return if (useEnglish) {
            enTitle ?: jpTitle ?: element.text().trim()
        } else {
            jpTitle ?: enTitle ?: element.text().trim()
        }
    }

    private fun buildDescription(document: Document, titleElement: Element?): String = buildString {
        document.selectFirst("div.synopsis div.shorting div.content")?.text()?.let {
            appendLine(it).appendLine()
        }

        val meta = document.select("div.bmeta div.meta > div").mapNotNull { div ->
            val label = div.ownText().trim().removeSuffix(":").trim()
            val value = div.select("span").text().trim()
            if (label.isNotBlank() && value.isNotBlank() && label !in listOf("Genres", "Status", "Studios", "Producers")) {
                "$label: $value"
            } else {
                null
            }
        }
        if (meta.isNotEmpty()) appendLine(meta.joinToString(" | ")).appendLine()

        val studios = document.select("div.bmeta div:contains(Studios) > span > a").joinToString(", ") { it.text().trim() }
        val producers = document.select("div.bmeta div:contains(Producers) > span > a").joinToString(", ") { it.text().trim() }
        when {
            studios.isNotBlank() && producers.isNotBlank() -> appendLine("Studio: $studios (Producers: $producers)").appendLine()
            studios.isNotBlank() -> appendLine("Studio: $studios").appendLine()
            producers.isNotBlank() -> appendLine("Producers: $producers").appendLine()
        }

        val enTitle = titleElement?.text()?.trim()
        val jpTitle = titleElement?.attr("data-jp")?.trim()
        val altNames = document.selectFirst("div.names.font-italic")?.text()
            ?.split(";")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() && it != jpTitle && it != enTitle }
            .orEmpty()
        if (altNames.isNotEmpty()) append("Other name(s): ${altNames.joinToString(", ")}")
    }.trim()

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("Currently Airing", true) -> SAnime.ONGOING
        statusString.contains("Completed", true) || statusString.contains("Finished", true) -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==================================
    // Unlike AniWave, the full episode list is rendered directly into the watch
    // page itself (confirmed: <div class="episodes name"><ul class="ep-range"
    // data-range="001-011"> containing every <li data-id data-num ...> up front),
    // so no separate ajax + encrypted-id call is needed here at all. We just parse
    // the page we already fetched for animeDetailsParse.

    override fun episodeListSelector() = "div.episodes.name ul.ep-range li > a"

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val animeUrl = EP_URL_SUFFIX_REGEX.replace(response.request.url.encodedPath, "")
        return document.select(episodeListSelector())
            .map { episodeFromElement(it, animeUrl) }
            .reversed()
    }

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    private fun episodeFromElement(element: Element, animeUrl: String): SEpisode {
        val epNum = element.attr("data-num")
        val ids = element.attr("data-ids")
        val sub = if (element.attr("data-sub").toIntOrNull() == 1) "Sub" else ""
        val dub = if (element.attr("data-dub").toIntOrNull() == 1) "Dub" else ""
        val malId = element.attr("data-mal")
        val timestamp = element.attr("data-timestamp")
        val customName = element.selectFirst("span.d-title")?.let { getTitle(it) }
            ?.takeIf { it.isNotBlank() && it != "Episode $epNum" }

        return SEpisode.create().apply {
            name = "Episode $epNum" + (customName?.let { ": $it" } ?: "")
            url = buildString {
                append(ids)
                append("&epurl=$animeUrl/ep-$epNum")
                if (malId.isNotBlank()) append("&mal=$malId")
            }
            episode_number = epNum.toFloatOrNull() ?: 0f
            date_upload = timestamp.toLongOrNull()?.times(1000L) ?: 0L
            scanlator = listOf(sub, dub).filter(String::isNotBlank).joinToString(", ")
        }
    }

    // ============================ Video Links ==================================
    // ⚠️ UNVERIFIED — see the class-level note at the top of this file. This is a
    // best-effort scaffold built by analogy with the AniWave clone pattern, not
    // confirmed against real Anikoto network traffic. Three things are unverified:
    //   1) GET /ajax/server/list?servers=<data-ids>  → list of servers per type
    //   2) GET /ajax/server?get=<serverId>            → embed URL for one server
    //   3) GET https://vidtube.site/stream/getSources?id=<id> → m3u8 sources
    // Only the vidtube.site iframe URL pattern itself was directly observed.

    override fun videoListRequest(episode: SEpisode): Request {
        val ids = episode.url.substringBefore("&")
        val epurl = episode.url.substringAfter("epurl=").substringBefore("&mal=")
        val listHeaders = headers.newBuilder().apply {
            add("Accept", "application/json, text/javascript, */*; q=0.01")
            add("Referer", "$baseUrl$epurl")
            add("X-Requested-With", "XMLHttpRequest")
        }.build()
        // TODO(verify): confirm this path/param name against real traffic
        return GET("$baseUrl/ajax/server/list?servers=$ids", listHeaders)
    }

    private data class VideoData(val type: String, val serverId: String, val serverName: String)

    override fun videoListParse(response: Response): List<Video> {
        val referer = response.request.header("Referer") ?: return emptyList()
        val epurl = try {
            referer.toHttpUrl().encodedPath
        } catch (_: Exception) {
            return emptyList()
        }

        val document = try {
            response.body.string().parseAs<ResultResponse>().toDocument()
        } catch (e: Exception) {
            Log.e("Anikoto", "Failed to parse server list: ${e.message}")
            return emptyList()
        }

        val serverData = document.select("div.servers > div.type").flatMap { elem ->
            val label = elem.selectFirst("label")?.text()?.trim()?.replaceFirstChar { it.uppercase() }
                ?: elem.attr("data-type").replaceFirstChar { it.uppercase() }
            elem.select("li").mapNotNull { li ->
                // TODO(verify): confirm the real attribute holding the server id
                val serverId = li.attr("data-link-id").ifBlank { li.attr("data-id") }
                if (serverId.isBlank()) return@mapNotNull null
                VideoData(label, serverId, li.text().trim())
            }
        }

        return serverData.parallelFlatMapBlocking { server -> extractVideo(server, epurl) }
    }

    private suspend fun extractVideo(server: VideoData, epUrl: String): List<Video> = try {
        val embedUrl = getEmbedLink(server.serverId, epUrl)
        extractFromVidTube(embedUrl, server)
    } catch (e: Exception) {
        Log.e("Anikoto", "Failed to extract from ${server.serverName}: ${e.message}")
        emptyList()
    }

    private suspend fun getEmbedLink(serverId: String, epUrl: String): String {
        val listHeaders = headers.newBuilder().apply {
            add("Accept", "application/json, text/javascript, */*; q=0.01")
            add("Referer", baseUrl + epUrl)
            add("X-Requested-With", "XMLHttpRequest")
        }.build()
        // TODO(verify): confirm this path/response shape against real traffic
        return client.newCall(GET("$baseUrl/ajax/server?get=$serverId", listHeaders)).awaitSuccess().use { response ->
            response.parseAs<ServerResponseDto>().result.url
        }
    }

    private suspend fun extractFromVidTube(embedUrl: String, server: VideoData): List<Video> {
        val host = embedUrl.toHttpUrl().host
        val pageHeaders = headers.newBuilder().add("Referer", "$baseUrl/").build()
        val pageBody = client.newCall(GET(embedUrl, pageHeaders)).awaitSuccess().use { it.body.string() }

        val dataId = Regex("""data-id="([^"]+)"""").find(pageBody)?.groupValues?.get(1)
            ?: throw Exception("Could not find data-id on $host embed page")

        val apiHeaders = headers.newBuilder().apply {
            add("Accept", "*/*")
            add("X-Requested-With", "XMLHttpRequest")
            add("Referer", embedUrl)
            add("Origin", "https://$host")
        }.build()

        // TODO(verify): confirm this path/response shape against real traffic
        val sourcesBody = client.newCall(GET("https://$host/stream/getSources?id=$dataId", apiHeaders))
            .awaitSuccess().use { it.body.string() }

        val data = sourcesBody.parseAs<SourceResponseDto>()
        val m3u8 = extractM3u8FromSources(data.sources) ?: throw Exception("No m3u8 found in getSources response")

        val typeSuffix = server.type.takeIf { it.isNotBlank() }?.let { " - $it" } ?: ""
        return playlistUtils.extractFromHls(
            m3u8,
            videoNameGen = { "VidTube$typeSuffix - $it" },
            referer = "https://$host/",
        )
    }

    private fun extractM3u8FromSources(sources: JsonElement?): String? = when (sources) {
        is JsonObject -> sources["file"]?.jsonPrimitive?.content
        is JsonPrimitive -> sources.content
        else -> null
    }

    override fun videoListSelector() = throw UnsupportedOperationException()
    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()
    override fun videoUrlParse(document: Document) = throw UnsupportedOperationException()

    override fun List<Video>.sort(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(compareByDescending { it.quality.contains(quality, true) })
    }

    // ============================ DTOs (unverified shapes) ======================

    @Serializable
    private data class ResultResponse(val result: JsonElement? = null) {
        fun toHtml(): String = when (val r = result) {
            is JsonObject -> r["html"]?.jsonPrimitive?.content.orEmpty()
            is JsonPrimitive -> r.content
            else -> ""
        }
        fun toDocument(): Document = Jsoup.parse(toHtml())
    }

    @Serializable
    private data class ServerResponseDto(val result: ServerResult)

    @Serializable
    private data class ServerResult(val url: String)

    @Serializable
    private data class SourceResponseDto(val sources: JsonElement? = null)

    // ================================ Filters ====================================

    private class GenreFilter : AnimeFilter.Select<String>("Genre", GENRE_NAMES) {
        fun toUriPart() = GENRE_VALUES[state]
    }

    private class StatusFilter : AnimeFilter.Select<String>("Status", STATUS_NAMES) {
        fun toUriPart() = STATUS_VALUES[state]
    }

    // ================================ Settings ====================================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_CUSTOM_DOMAIN_KEY
            title = "Custom Domain (Override)"
            summary = "Leave blank to use the default domain ($PREF_DOMAIN_DEFAULT). Requires app restart."
            setDefaultValue("")
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_TITLE_LANG_KEY
            title = "Preferred Title Language"
            entries = PREF_TITLE_LANG_LIST
            entryValues = PREF_TITLE_LANG_LIST
            setDefaultValue(PREF_TITLE_LANG_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)
    }

    companion object {
        private val EP_URL_SUFFIX_REGEX = Regex("""/ep-\d+$""")

        private const val PREF_CUSTOM_DOMAIN_KEY = "custom_domain"
        private const val PREF_DOMAIN_DEFAULT = "https://anikototv.to"

        private const val PREF_TITLE_LANG_KEY = "preferred_title_lang"
        private const val PREF_TITLE_LANG_DEFAULT = "English"
        private val PREF_TITLE_LANG_LIST = arrayOf("English", "Japanese")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080", "720", "480", "360")

        // Scraped directly from the site nav of a saved Anikoto page (high confidence)
        private val GENRE_VALUES = arrayOf(
            "", "action", "adventure", "cars", "comedy", "dementia", "demons", "drama",
            "ecchi", "fantasy", "game", "harem", "historical", "horror", "isekai", "josei",
            "kids", "magic", "mahou-shoujo", "martial-arts", "mecha", "military", "music",
            "mystery", "parody", "police", "psychological", "romance", "samurai", "school",
            "sci-fi", "seinen", "shoujo", "shoujo-ai", "shounen", "shounen-ai", "slice-of-life",
            "space", "sports", "super-power", "supernatural", "suspense", "thriller", "unknown", "vampire",
        )
        private val GENRE_NAMES = arrayOf("Any", *GENRE_VALUES.drop(1).map { slug ->
            slug.split("-").joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
        }.toTypedArray())

        private val STATUS_VALUES = arrayOf("", "currently-airing", "completed")
        private val STATUS_NAMES = arrayOf("Any", "Currently Airing", "Completed")
    }
}
