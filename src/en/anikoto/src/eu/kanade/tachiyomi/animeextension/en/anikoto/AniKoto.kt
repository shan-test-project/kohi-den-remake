package eu.kanade.tachiyomi.animeextension.en.anikoto

import android.app.Application
import android.util.Log
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.injectLazy

class AniKoto : ParsedAnimeHttpSource(), ConfigurableAnimeSource {

    override val name = "AniKoto"
    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN_KEY, "https://anikototv.to")!!

    override val lang = "en"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val refererHeaders = headers.newBuilder().add("Referer", "$baseUrl/").build()

    // ============================== Popular ==============================
    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/most-viewed?page=$page", refererHeaders)
    override fun popularAnimeSelector(): String = "div.ani.items > div.item, .item"
    override fun popularAnimeFromElement(element: Element): SAnime = SAnime.create().apply {
        val link = element.selectFirst("a.name, a[href*=/watch/]")!!
        setUrlWithoutDomain(link.attr("href").substringBefore("?"))
        title = link.text().trim()
        thumbnail_url = element.selectFirst("img")?.attr("data-src") ?: element.selectFirst("img")?.attr("src")
    }
    override fun popularAnimeNextPageSelector(): String = "nav ul.pagination li.active \~ li"

    // ============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/latest-updated?page=$page", refererHeaders)
    override fun latestUpdatesSelector() = popularAnimeSelector()
    override fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)
    override fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    // ============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        GET("$baseUrl/filter?keyword=$query&page=$page", refererHeaders)

    override fun searchAnimeSelector() = popularAnimeSelector()
    override fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)
    override fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.title, h2.title, .title.d-title")?.text()?.trim() ?: ""
        thumbnail_url = document.selectFirst("div.poster img")?.attr("src")
        genre = document.select("div:contains(Genres) a").joinToString(", ") { it.text().trim() }
        author = document.select("div:contains(Studios) a").joinToString(", ") { it.text().trim() }
        status = parseStatus(document.text())
        description = document.selectFirst(".synopsis .content, .synopsis")?.text()?.trim()
    }

    private fun parseStatus(text: String): Int = when {
        text.contains("Currently Airing", ignoreCase = true) -> SAnime.ONGOING
        text.contains("Finished Airing", ignoreCase = true) -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    override fun episodeListRequest(anime: SAnime): Request = GET(baseUrl + anime.url, refererHeaders)

    override fun episodeListSelector(): String = "div.episodes ul li a, a[href*=/ep-]"

    override fun episodeFromElement(element: Element): SEpisode = SEpisode.create().apply {
        val num = element.attr("data-num") ?: Regex("""ep-?(\d+)""").find(element.attr("href") ?: "")?.groupValues?.get(1) ?: "1"
        name = "Episode $num"
        episode_number = num.toFloatOrNull() ?: 1f
        url = element.attr("abs:href")
    }

    // ============================ Video Links =============================
    override fun videoListRequest(episode: SEpisode): Request = GET(episode.url, refererHeaders)

    override fun videoListParse(response: Response): List<Video> {
        val doc = response.asJsoup()
        val videos = mutableListOf<Video>()

        // Extract servers (VidPlay, Vidstream, etc.)
        doc.select(".servers div.type li, .servers li[data-link-id]").forEach { server ->
            val name = server.text().trim()
            val link = server.attr("data-link-id")?.ifBlank { server.attr("href") } ?: ""
            if (link.isNotBlank()) {
                videos.add(Video(link, name, link))
            }
        }

        // Iframes / embeds
        doc.select("iframe[src*=/embed/], iframe[src*=/player/]").forEach { iframe ->
            val src = iframe.attr("abs:src")
            if (src.isNotBlank()) {
                videos.add(Video(src, "Embed Player", src))
            }
        }

        return videos
    }

    override fun videoUrlParse(document: Document): String = throw UnsupportedOperationException()

    // ============================= Preferences ============================
    companion object {
        private const val PREF_DOMAIN_KEY = "preferred_domain"
        private const val PREF_DOMAIN_DEFAULT = "https://anikototv.to"
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_DOMAIN_KEY
            title = "Preferred Domain"
            entries = arrayOf("anikototv.to")
            entryValues = arrayOf("https://anikototv.to")
            setDefaultValue(PREF_DOMAIN_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)
    }
}
