package com.indo

import android.util.Base64
import android.util.Log
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString

private typealias JsonMap = Map<String, Any?>
private typealias RawMap = Map<*, *>

class MovieBox : MainAPI() {
    override var mainUrl = "https://themoviebox.org"
    private val apiBase = "https://h5-api.aoneroom.com"
    private val playApiBase = "https://h5.aoneroom.com"

    override var name = "MovieBox"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private var bearerToken: String? = null

    // "rank:<id>" = a curated ranking list from the site's home page.
    // "filter:<tabId>|<country>|<genre>|<sort>|<year>|<subjectTypes>" = the site's category filter
    // (tabId 2 = movies, 5 = series). "Latest" sorts by release date; "Drama"/"Anime" genres keep
    // out the short clips that otherwise flood the newest items. Year "now" = the current year.
    override val mainPage = mainPageOf(
        "rank:4809349160627587984" to "Drama yang Sedang Trending🔥",
        "rank:8821254238245470240" to "Film yang Sedang Tren",
        "rank:6528093688173053896" to "Film Indonesia Lagi Ngetren",
        //"rank:567783349092340776" to "🔥Hot Short TV",
        //"rank:392777964875924560" to "Gratis Sekarang 🎉",
        "rank:697898871149713296" to "✨Film & Serial Pilihan untuk Liburan",
        "rank:5283462032510044280" to "Drama Indonesia Terkini💗",
        "rank:4380734070238626200" to "K-Drama Terbaru",
        "rank:8617025562613270856" to "Masuk ke Dunia Anime🌟",
        "rank:4019055174353407000" to "Baru di Moviebox",
        "rank:1469286917119311888" to "Tren Barat",
        "rank:8624142774394406504" to "Hits Drama Tiongkok",
        "rank:5848753831881965888" to "Cerita Horor Indonesia 💀",
        "rank:3528002473103362040" to "Horor & Kriminal Kocak 😈",
        "rank:1164329479448281992" to "Drama Thailand yang Sedang Tren",
        "rank:3770510954220470720" to "Waktu Bersama Keluarga🏡",
        "rank:4133256925603588432" to "Drama Jepang Populer",
        "rank:5549742004948601072" to "Drama Dubbing Indonesia",
        "rank:7132534597631837112" to "Film Anime Penuh Jiwa Anak",
        "rank:5863917898430924656" to "Aksi & Kriminal 👊",
        "rank:7267828779190834440" to "100% CINTA 💗",
        "rank:3766111568753312664" to "Dunia Cyberpunk 🎮",
        "rank:1653005382303864120" to "Monster & Titan ⚡",
    )

    private val baseHeaders = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
        "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}"
    )

    private fun clientTimeToken(): String {
        val ts = (System.currentTimeMillis() / 1000).toInt()
        val rev = ts.toString().reversed()
        val md5 = MessageDigest.getInstance("MD5").digest(rev.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$ts,$md5"
    }

    private suspend fun apiGet(path: String): String {
        return app.get("$apiBase$path", headers = baseHeaders).text
    }

    private suspend fun apiPost(path: String, data: String): String {
        val headers = baseHeaders + mapOf(
            "Content-Type" to "application/json",
            "Authorization" to "",
            "X-Request-Lang" to "en",
            "X-Client-Token" to clientTimeToken()
        )
        return app.post("$apiBase$path", json = JsonAsString(data), headers = headers, referer = "$mainUrl/").text ?: ""
    }

    private suspend fun getBearerToken(): String {
        bearerToken?.let { return it }
        val headers = baseHeaders + mapOf(
            "Authorization" to "",
            "X-Request-Lang" to "en",
            "X-Client-Token" to clientTimeToken()
        )
        val resp = app.get("$apiBase/wefeed-h5api-bff/home?host=themoviebox.org", headers = headers, referer = "$mainUrl/")
        val xUser = resp.headers["x-user"] ?: ""
        val token = tryParseJson<JsonMap>(xUser)?.get("token")?.toString()
        if (!token.isNullOrBlank()) {
            bearerToken = token
        }
        return bearerToken ?: ""
    }

    private suspend fun apiGetWithToken(path: String): String {
        val headers = baseHeaders + mapOf(
            "Authorization" to "",
            "X-Request-Lang" to "en",
            "X-Client-Token" to clientTimeToken()
        )
        return app.get("$apiBase$path", headers = headers, referer = "$mainUrl/").text
    }

    private suspend fun tokenGet(path: String): String {
        return app.get("$mainUrl$path", headers = baseHeaders).text
    }

    private fun detailPathFromUrl(url: String): String {
        return url.substringBefore("?").substringAfterLast("/")
    }

    private fun toTvType(subjectType: Int?, genre: String? = null): TvType {
        val isAnimeGenre = genre
            ?.split(",")
            ?.any {
                val g = it.trim().lowercase(Locale.ROOT)
                g == "anime" || g == "animation"
            } == true
        return when (subjectType) {
            1 -> TvType.Movie
            2, 3 -> if (isAnimeGenre) TvType.Anime else TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun extractYear(raw: Any?): Int? {
        val text = raw?.toString()?.trim().orEmpty()
        if (text.isBlank()) return null
        return Regex("""\b(19|20)\d{2}\b""").find(text)?.value?.toIntOrNull()
            ?: text.take(4).toIntOrNull()?.takeIf { it in 1900..2100 }
    }

    private fun formatTitleWithYear(title: String, year: Int?): String {
        val cleanTitle = title.trim()
        if (year == null) return cleanTitle
        val suffix = "($year)"
        return if (cleanTitle.endsWith(suffix)) cleanTitle else "$cleanTitle $suffix"
    }

    private enum class DurationUnit { SECONDS, MINUTES, AUTO }

    private fun secondsToMinutes(seconds: Long): Int? {
        if (seconds <= 0L) return null
        return ((seconds + 30L) / 60L).toInt().coerceAtLeast(1)
    }

    private fun isShortFormContent(subject: RawMap?, data: RawMap?): Boolean {
        val genreText = listOfNotNull(
            subject?.get("genre")?.toString(),
            data?.get("genre")?.toString(),
        ).joinToString(",").lowercase(Locale.ROOT)
        val tags = genreText.split(",").map { it.trim() }
        return tags.any {
            it == "short" ||
                it == "short film" ||
                it == "short drama" ||
                it == "short tv" ||
                it == "clip" ||
                it == "micro drama"
        }
    }

    private fun parseDurationMinutes(
        raw: Any?,
        unit: DurationUnit = DurationUnit.AUTO,
    ): Int? {
        fun fromNumber(value: Long): Int? {
            if (value <= 0L) return null
            return when (unit) {
                DurationUnit.SECONDS -> secondsToMinutes(value)
                DurationUnit.MINUTES -> value.toInt().takeIf { it > 0 }
                DurationUnit.AUTO -> {
                    if (value >= 360L) {
                        secondsToMinutes(value)
                    } else {
                        Log.d(
                            TAG,
                            "[DURATION] Nilai ambigu=$value dianggap menit (ubah ke DurationUnit.SECONDS jika payload API selalu detik)"
                        )
                        value.toInt().takeIf { it > 0 }
                    }
                }
            }
        }

        when (raw) {
            null -> return null
            is Number -> return fromNumber(raw.toLong())
        }

        val text = raw.toString().trim()
        if (text.isBlank() || text == "0" || text.equals("null", true)) return null

        text.toDoubleOrNull()?.toLong()?.let { num ->
            return fromNumber(num)
        }

        // Format HH:MM:SS atau MM:SS
        Regex("""^(\d{1,3}):(\d{2})(?::(\d{2}))?$""").matchEntire(text)?.let { m ->
            val p1 = m.groupValues[1].toIntOrNull() ?: 0
            val p2 = m.groupValues[2].toIntOrNull() ?: 0
            val p3 = m.groupValues[3].toIntOrNull()
            val totalSeconds = if (p3 != null) {
                p1 * 3600L + p2 * 60L + p3
            } else {
                p1 * 60L + p2
            }
            return secondsToMinutes(totalSeconds)
        }

        val hours = Regex("""(\d+)\s*(?:hours|hour|hrs|hr|jam|h|j)(?![a-z])""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*(?:minutes|minute|mins|min|menit|m)(?![a-z])""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val seconds = Regex("""(\d+)\s*(?:seconds|second|secs|sec|detik|s)(?![a-z])""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

        val totalSeconds = hours * 3600L + minutes * 60L + seconds
        return secondsToMinutes(totalSeconds)
    }

    private fun extractActors(data: RawMap, subject: RawMap): List<ActorData> {
        val rawList = listOf(
            data["stars"], subject["stars"],
            data["cast"], subject["cast"],
            data["actors"], subject["actors"]
        ).firstNotNullOfOrNull { candidate ->
            (candidate as? List<*>)?.takeIf { it.isNotEmpty() }
        } ?: return emptyList()

        return rawList.mapNotNull { entry ->
            val m = entry as? RawMap ?: return@mapNotNull null
            val actorName = listOf("name", "staffName", "fullName")
                .firstNotNullOfOrNull { key ->
                    m[key]?.toString()?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                } ?: return@mapNotNull null
            val role = listOf("character", "role", "roleName", "characterName")
                .firstNotNullOfOrNull { key ->
                    m[key]?.toString()?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                }
            val staffType = toInt(m["staffType"])
            if (staffType != null && staffType != 1 && role.isNullOrBlank()) return@mapNotNull null
            val avatar = listOf("avatarUrl", "avatar", "photo", "image", "headImg", "profilePath")
                .firstNotNullOfOrNull { key ->
                    val rawAvatar = m[key]
                    val avatarUrl = when (rawAvatar) {
                        is RawMap -> rawAvatar["url"]?.toString()
                        else -> rawAvatar?.toString()
                    }?.trim()
                    avatarUrl?.takeIf { MovieboxPlayback.http(it) }
                }
            ActorData(
                actor = Actor(actorName, avatar),
                roleString = role
            )
        }.distinctBy { it.actor.name to it.roleString }
    }

    private fun isSupportedDubEntry(dub: RawMap): Boolean {
        val langs = listOf("lanName", "lan", "language")
            .mapNotNull { key ->
                dub[key]?.toString()?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", true) }
            }
        if (langs.isEmpty()) return true
        return langs.any { MovieboxPlayback.audioCategory(it) != MovieboxPlayback.AudioCategory.UNSUPPORTED }
    }

    private fun resolvePrimaryDubSubjectId(dubs: List<RawMap>, fallbackSubjectId: String): String {
        val validDubs = dubs.mapNotNull { dub ->
            val sid = dub["subjectId"]?.toString()?.trim()?.takeIf { it.matches(Regex("[0-9]+")) }
                ?: return@mapNotNull null
            Triple(sid, toInt(dub["type"]), dub)
        }

        val selected = validDubs.firstOrNull { (sid, type, _) ->
            sid == fallbackSubjectId && (type == 0 || type == 5 || type == null)
        }
            ?: validDubs.firstOrNull { (_, type, dub) ->
                type == 0 && isSupportedDubEntry(dub)
            }
            ?: validDubs.firstOrNull { (_, type, dub) ->
                type == 5 && isSupportedDubEntry(dub)
            }

        return selected?.first ?: fallbackSubjectId
    }

    private data class TrailerInfo(
        val url: String,
        val referer: String,
        val headers: Map<String, String> = emptyMap(),
        val isDirect: Boolean = false,
    )

    private fun buildTrailerHeaders(
        originReferer: String,
        cookie: String? = null,
        signHeaderKey: String? = null,
        isDirect: Boolean = true,
    ): Map<String, String> {
        if (!isDirect) return emptyMap()
        val origin = originReferer.trimEnd('/')
        val h = mutableMapOf(
            "User-Agent" to MovieboxPlayback.WEB_UA,
            "Accept" to "*/*",
            "Referer" to originReferer,
            "Origin" to origin,
        )
        cookie
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('\r') && !it.contains('\n') }
            ?.let { cleanCookie ->
                h["Cookie"] = cleanCookie
                val headerKey = signHeaderKey?.trim().orEmpty()
                if (
                    headerKey.matches(Regex("(?i)X-[A-Za-z0-9-]+")) &&
                    !headerKey.startsWith("X-Forwarded", true)
                ) {
                    h[headerKey] = cleanCookie
                }
            }
        return h
    }

    private fun extractTrailerCandidatesFromMap(raw: Any?): List<MovieboxPlayback.TrailerCandidate> {
        val result = mutableListOf<MovieboxPlayback.TrailerCandidate>()
        when (raw) {
            is String -> {
                val clean = raw.trim()
                if (MovieboxPlayback.http(clean) && !MovieboxPlayback.notice(clean)) {
                    result += MovieboxPlayback.TrailerCandidate(clean)
                }
            }
            is List<*> -> {
                raw.forEach { result += extractTrailerCandidatesFromMap(it) }
            }
            is RawMap -> {
                val parentCookie = raw["signCookie"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                    ?: raw["cookie"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                val parentSignHeader = raw["signHeaderKey"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }

                raw["url"]?.toString()?.trim()?.let { directUrl ->
                    if (directUrl.isNotBlank() && MovieboxPlayback.http(directUrl) && !MovieboxPlayback.notice(directUrl)) {
                        result += MovieboxPlayback.TrailerCandidate(directUrl, parentCookie, parentSignHeader)
                    }
                }
                for (videoKey in listOf("videoAddress", "VideoAddress")) {
                    val video = raw[videoKey] as? RawMap ?: continue
                    val url = video["url"]?.toString()?.trim() ?: continue
                    if (url.isBlank() || !MovieboxPlayback.http(url) || MovieboxPlayback.notice(url)) continue
                    val cookie = video["signCookie"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                        ?: video["cookie"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                        ?: parentCookie
                    val signHeader = video["signHeaderKey"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                        ?: parentSignHeader
                    result += MovieboxPlayback.TrailerCandidate(url, cookie, signHeader)
                }
            }
        }
        return result
    }

    private fun extractTrailerCandidateFromJson(
        subject: RawMap,
        data: RawMap,
    ): MovieboxPlayback.TrailerCandidate? {
        val all = listOfNotNull(
            subject["trailer"],
            data["trailer"],
            subject["trailers"],
            data["trailers"],
            subject["trailerUrl"],
            data["trailerUrl"],
        ).flatMap { extractTrailerCandidatesFromMap(it) }

        return all
            .groupBy { it.url }
            .values
            .map { group -> group.firstOrNull { !it.cookie.isNullOrBlank() } ?: group.first() }
            .minByOrNull { MovieboxPlayback.trailerUrlPriority(it.url) }
    }

    private suspend fun fetchTrailerInfo(
        detailPath: String,
        subjectId: String,
        subject: RawMap,
        data: RawMap,
    ): TrailerInfo? {
        extractTrailerCandidateFromJson(subject, data)?.let { candidate ->
            val referer = "${MovieboxPlayback.WEB_PAGE_HOST}/"
            val isDirect = MovieboxPlayback.isDirectMediaUrl(candidate.url)
            return TrailerInfo(
                url = candidate.url,
                referer = referer,
                headers = buildTrailerHeaders(referer, candidate.cookie, candidate.signHeaderKey, isDirect),
                isDirect = isDirect,
            )
        }
        if (subjectId.isBlank() || detailPath.isBlank()) return null

        val encodedPath = URLEncoder.encode(detailPath, "UTF-8")
        val candidates = listOf(
            "${MovieboxPlayback.WEB_PAGE_HOST}/movies/$encodedPath?id=$subjectId&type=/movie/detail&lang=en",
            "$mainUrl/movies/$encodedPath?id=$subjectId&type=/movie/detail&lang=en",
        ).distinct()

        return withTimeoutOrNull(5000) {
            for (pageUrl in candidates) {
                try {
                    val originReferer = pageUrl.substringBefore("/movies/") + "/"
                    val html = app.get(
                        pageUrl,
                        headers = mapOf(
                            "User-Agent" to MovieboxPlayback.WEB_UA,
                            "Referer" to originReferer
                        ),
                        timeout = 4
                    ).text
                    playbackContext.trailerCandidates(html, subjectId).firstOrNull()?.let { candidate ->
                        val isDirect = MovieboxPlayback.isDirectMediaUrl(candidate.url)
                        return@withTimeoutOrNull TrailerInfo(
                            url = candidate.url,
                            referer = originReferer,
                            headers = buildTrailerHeaders(
                                originReferer = originReferer,
                                cookie = candidate.cookie,
                                signHeaderKey = candidate.signHeaderKey,
                                isDirect = isDirect,
                            ),
                            isDirect = isDirect,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            null
        }
    }

    private suspend fun LoadResponse.applyTrailer(trailer: TrailerInfo?) {
        if (trailer == null || trailer.url.isBlank()) return
        addTrailer(trailer.url, trailer.referer, trailer.isDirect)
        if (trailer.isDirect && trailer.headers.isNotEmpty()) {
            attachTrailerHeadersIfSupported(this, trailer.url, trailer.headers)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun attachTrailerHeadersIfSupported(
        response: LoadResponse,
        trailerUrl: String,
        headers: Map<String, String>,
    ) {
        try {
            val trailers = response.javaClass.methods
                .firstOrNull { it.name == "getTrailers" && it.parameterCount == 0 }
                ?.invoke(response) as? MutableList<Any?>
                ?: return
            val idx = trailers.indexOfLast { item ->
                item != null && runCatching {
                    item.javaClass.methods
                        .firstOrNull { it.name == "getExtractorUrl" && it.parameterCount == 0 }
                        ?.invoke(item) as? String
                }.getOrNull() == trailerUrl
            }
            if (idx < 0) return
            val target = trailers[idx] ?: return

            val setter = target.javaClass.methods
                .firstOrNull { it.name == "setHeaders" && it.parameterCount == 1 }
            if (setter != null) {
                setter.invoke(target, headers)
                return
            }

            val field = target.javaClass.declaredFields
                .firstOrNull { it.name == "headers" }
            if (field != null) {
                field.isAccessible = true
                field.set(target, headers)
            } else {
                Log.d(TAG, "[TRAILER] Versi Cloudstream3 ini belum mendukung headers pada TrailerData")
            }
        } catch (e: Exception) {
            Log.d(TAG, "[TRAILER] Gagal menyematkan header trailer: ${e.javaClass.simpleName}")
        }
    }

    private data class EpisodeExtra(
        val name: String? = null,
        val description: String? = null,
        val posterUrl: String? = null,
        val runTime: Int? = null,
        val preview: MovieboxPlayback.TrailerCandidate? = null,
    )

    private fun cleanText(raw: Any?): String? =
        raw?.toString()?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", true) }

    private fun extractPreviewFromMap(map: RawMap): MovieboxPlayback.TrailerCandidate? {
        val all = listOfNotNull(
            map["preview"],
            map["previewUrl"],
            map["previewVideo"],
            map["trailer"],
            map["trailerUrl"],
            map["clip"],
            map["clipUrl"],
        ).flatMap { extractTrailerCandidatesFromMap(it) }

        return all
            .groupBy { it.url }
            .values
            .map { group -> group.firstOrNull { !it.cookie.isNullOrBlank() } ?: group.first() }
            .minByOrNull { MovieboxPlayback.trailerUrlPriority(it.url) }
    }

    private fun extractEpisodeExtras(
        data: RawMap,
        resource: RawMap?,
        seasons: List<RawMap>,
        isShortContent: Boolean,
    ): Map<Pair<Int, Int>, EpisodeExtra> {
        val result = mutableMapOf<Pair<Int, Int>, EpisodeExtra>()
        val durationUnit = if (isShortContent) DurationUnit.SECONDS else DurationUnit.AUTO

        fun ingestList(rawList: Any?, defaultSeason: Int?) {
            val list = rawList as? List<*> ?: return
            list.forEach { item ->
                val epMap = item as? RawMap ?: return@forEach
                val epNo = toInt(
                    epMap["ep"] ?: epMap["episode"] ?: epMap["episodeNum"] ?: epMap["epNum"] ?: epMap["number"]
                ) ?: return@forEach
                val seNo = toInt(epMap["se"] ?: epMap["season"] ?: epMap["seasonNum"])
                    ?: defaultSeason
                    ?: 1

                val poster = listOf("posterUrl", "thumbnail", "thumb", "cover", "image", "stillPath")
                    .firstNotNullOfOrNull { key ->
                        val rawImg = epMap[key]
                        val imgUrl = when (rawImg) {
                            is RawMap -> rawImg["url"]?.toString()
                            else -> rawImg?.toString()
                        }?.trim()
                        imgUrl?.takeIf { MovieboxPlayback.http(it) }
                    }
                val runTime = parseDurationMinutes(epMap["durationSeconds"], DurationUnit.SECONDS)
                    ?: parseDurationMinutes(epMap["duration_seconds"], DurationUnit.SECONDS)
                    ?: parseDurationMinutes(epMap["duration"], durationUnit)
                    ?: parseDurationMinutes(epMap["runtime"], durationUnit)

                val candidate = EpisodeExtra(
                    name = cleanText(epMap["name"] ?: epMap["title"]),
                    description = cleanText(
                        epMap["description"] ?: epMap["overview"] ?: epMap["synopsis"] ?: epMap["plot"]
                    ),
                    posterUrl = poster,
                    runTime = runTime,
                    preview = extractPreviewFromMap(epMap),
                )

                val key = seNo to epNo
                val existing = result[key]
                result[key] = if (existing == null) {
                    candidate
                } else {
                    EpisodeExtra(
                        name = existing.name ?: candidate.name,
                        description = existing.description ?: candidate.description,
                        posterUrl = existing.posterUrl ?: candidate.posterUrl,
                        runTime = existing.runTime ?: candidate.runTime,
                        preview = existing.preview ?: candidate.preview,
                    )
                }
            }
        }

        seasons.forEach { s ->
            val seNo = toInt(s["se"])
            ingestList(s["episodes"] ?: s["items"] ?: s["episodeList"], seNo)
        }
        ingestList(resource?.get("episodes"), null)
        ingestList(data["episodes"], null)

        return result
    }

    private fun toInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.toInt()
        is Double -> v.toInt()
        is Float -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun toSubjectList(raw: String): List<JsonMap> {
        val root = tryParseJson<JsonMap>(raw) ?: return emptyList()
        val data = root["data"] as? RawMap ?: return emptyList()
        val list = (data["subjectList"] ?: data["items"]) as? List<*> ?: return emptyList()
        return list.mapNotNull { it as? JsonMap }
    }

    private fun toSearchResponseFromSubject(s: JsonMap): SearchResponse? {
        val path = s["detailPath"]?.toString()?.ifBlank { null } ?: return null
        val title = s["title"]?.toString()?.ifBlank { null } ?: return null
        val subjectType = toInt(s["subjectType"])
        val genre = s["genre"]?.toString()
        val tvType = toTvType(subjectType, genre)
        val cover = (s["cover"] as? RawMap)?.get("url")?.toString()
        val imdbRating = s["imdbRatingValue"]?.toString()?.toDoubleOrNull()
        val year = extractYear(s["releaseDate"] ?: s["year"])
        val displayTitle = formatTitleWithYear(title, year)

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(displayTitle, "$mainUrl/moviesDetail/$path", TvType.TvSeries) {
                this.posterUrl = cover
                this.year = year
                this.score = Score.from10(imdbRating)
            }
            TvType.Anime -> newAnimeSearchResponse(displayTitle, "$mainUrl/moviesDetail/$path", TvType.Anime) {
                this.posterUrl = cover
                this.year = year
                this.score = Score.from10(imdbRating)
            }
            else -> newMovieSearchResponse(displayTitle, "$mainUrl/moviesDetail/$path", TvType.Movie) {
                this.posterUrl = cover
                this.year = year
                this.score = Score.from10(imdbRating)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val subjects = if (request.data.startsWith("filter:")) {
            val f = request.data.removePrefix("filter:").split("|")
            val (tabId, country, genre, sort, yearRaw) = f
            val types = f.getOrElse(5) { "1,2" }
            val year = if (yearRaw == "now") java.util.Calendar.getInstance().get(java.util.Calendar.YEAR).toString() else yearRaw
            val allowed = types.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
            val body = """{"tabId":$tabId,"classify":"All","country":"$country","genre":"$genre","sort":"$sort","year":"$year","page":$page,"perPage":24}"""
            toSubjectList(apiPost("/wefeed-h5api-bff/subject/filter", body))
                .filter { toInt(it["subjectType"]) in allowed }
        } else {
            val rankingId = request.data.removePrefix("rank:")
            toSubjectList(apiGetWithToken("/wefeed-h5api-bff/ranking-list/content?id=$rankingId&page=$page&perPage=12"))
        }
        val items = subjects
            .mapNotNull { toSearchResponseFromSubject(it) }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val token = getBearerToken()
        if (token.isNotBlank()) {
            val headers = baseHeaders + mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token",
                "X-Request-Lang" to "en"
            )
            val allItems = mutableListOf<JsonMap>()
            var page = 1
            val maxPages = 10
            var hasMore = true

            while (page <= maxPages && hasMore) {
                val body = """{"keyword":"$query","page":$page,"perPage":28,"subjectType":0}"""
                val raw = app.post("$apiBase/wefeed-h5api-bff/subject/search", json = JsonAsString(body), headers = headers, referer = "$mainUrl/").text ?: ""
                val root = tryParseJson<JsonMap>(raw)
                val data = root?.get("data") as? RawMap ?: break
                val pager = data["pager"] as? RawMap
                hasMore = pager?.get("hasMore") as? Boolean ?: false
                val items = data["items"] as? List<*> ?: emptyList<Any>()
                if (items.isEmpty()) break
                allItems.addAll(items.mapNotNull { it as? JsonMap })
                page++
            }

            if (allItems.isNotEmpty()) {
                return allItems
                    .distinctBy { it["detailPath"]?.toString() }
                    .filter { it["detailPath"]?.toString()?.isNotBlank() == true }
                    .mapNotNull { toSearchResponseFromSubject(it) }
            }
        }

        val pools = mainPage.filter { it.data.startsWith("rank:") }.flatMap { page ->
            val r = apiGetWithToken("/wefeed-h5api-bff/ranking-list/content?id=${page.data.removePrefix("rank:")}&page=1&perPage=20")
            toSubjectList(r)
        }

        return pools
            .distinctBy { it["detailPath"]?.toString() }
            .filter { (it["title"]?.toString() ?: "").contains(query, ignoreCase = true) }
            .mapNotNull { toSearchResponseFromSubject(it) }
    }

    private suspend fun fetchDetailData(detailPath: String): RawMap? {
        try {
            val raw = apiGetWithToken("/wefeed-h5api-bff/detail?detailPath=$detailPath")
            val data = tryParseJson<JsonMap>(raw)?.get("data") as? RawMap
            if (data != null && data["subject"] is RawMap) return data
        } catch (_: Exception) {}

        return try {
            val fallbackRaw = app.get(
                "$playApiBase/wefeed-h5-bff/web/subject/detail?detailPath=$detailPath",
                headers = baseHeaders + mapOf("Referer" to "https://123movienow.cc/")
            ).text
            val fallbackData = tryParseJson<JsonMap>(fallbackRaw)?.get("data") as? RawMap
            if (fallbackData != null && fallbackData["subject"] is RawMap) fallbackData else null
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val detailPath = detailPathFromUrl(url)
        val data = fetchDetailData(detailPath) ?: throw ErrorLoadingException("Missing data")
        val subject = data["subject"] as? RawMap ?: throw ErrorLoadingException("Missing subject")
        val resource = data["resource"] as? RawMap

        val title = subject["title"]?.toString() ?: throw ErrorLoadingException("Title not found")
        val subjectId = subject["subjectId"]?.toString().orEmpty()
        val subjectType = toInt(subject["subjectType"])
        val rawGenre = subject["genre"]?.toString()
        val tvType = toTvType(subjectType, rawGenre)
        val imdbRating = subject["imdbRatingValue"]?.toString()?.toDoubleOrNull()
        val plot = subject["description"]?.toString()
        val poster = (subject["cover"] as? RawMap)?.get("url")?.toString()
        val tags = rawGenre?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val year = extractYear(subject["releaseDate"] ?: subject["year"])
        val displayTitle = formatTitleWithYear(title, year)
        val isShortContent = isShortFormContent(subject, data)
        val defaultDurationUnit = if (isShortContent) DurationUnit.SECONDS else DurationUnit.AUTO
        val durationMinutes = parseDurationMinutes(subject["durationSeconds"], DurationUnit.SECONDS)
            ?: parseDurationMinutes(subject["duration_seconds"], DurationUnit.SECONDS)
            ?: parseDurationMinutes(subject["runtimeSeconds"], DurationUnit.SECONDS)
            ?: parseDurationMinutes(subject["duration"], defaultDurationUnit)
            ?: parseDurationMinutes(subject["runtime"], defaultDurationUnit)
            ?: parseDurationMinutes(data["duration"], defaultDurationUnit)
        val actors = extractActors(data, subject)
        val trailerInfo = fetchTrailerInfo(detailPath, subjectId, subject, data)
        val dubs = (subject["dubs"] as? List<*>)?.mapNotNull { it as? RawMap }.orEmpty()

        val seasons = (resource?.get("seasons") as? List<*>)
            ?.mapNotNull { it as? RawMap }
            .orEmpty()

        val hasMultipleEpisodes = seasons.size > 1 || seasons.any { s ->
            val maxEp = toInt(s["maxEp"]) ?: 0
            val allEpCount = s["allEp"]?.toString()
                ?.split(',')
                ?.mapNotNull { it.trim().toIntOrNull() }
                ?.size ?: 0
            maxEp > 1 || allEpCount > 1
        }

        val isSeriesLike = tvType == TvType.TvSeries ||
            tvType == TvType.Anime ||
            subjectType in setOf(2, 3) ||
            hasMultipleEpisodes

        if (isSeriesLike) {
            val episodes = mutableListOf<Episode>()
            val previewEpisodes = mutableListOf<Episode>()
            var previewIndex = 1
            val dubSubjectId = resolvePrimaryDubSubjectId(dubs, subjectId)
            val epExtras = extractEpisodeExtras(data, resource, seasons, isShortContent)

            seasons.forEach { s ->
                val seasonNo = toInt(s["se"]) ?: return@forEach
                val allEp = s["allEp"]?.toString()
                val eps = if (!allEp.isNullOrBlank()) {
                    allEp.split(',').mapNotNull { it.trim().toIntOrNull() }.distinct().sorted()
                } else {
                    val max = toInt(s["maxEp"]) ?: 0
                    if (max > 0) (1..max).toList() else emptyList()
                }

                eps.forEach { ep ->
                    val extra = epExtras[seasonNo to ep]
                    episodes.add(newEpisode("$mainUrl/moviesDetail/$detailPath?sid=$dubSubjectId&se=$seasonNo&ep=$ep") {
                        this.season = seasonNo
                        this.episode = ep
                        this.name = extra?.name ?: "Episode $ep"
                        this.description = extra?.description
                        this.posterUrl = extra?.posterUrl
                        this.runTime = extra?.runTime
                    })
                    if (extra?.preview != null) {
                        previewEpisodes.add(
                            newEpisode("$mainUrl/moviesDetail/$detailPath?sid=$dubSubjectId&se=$seasonNo&ep=$ep&mode=preview") {
                                this.season = 0
                                this.episode = previewIndex++
                                this.name = "Preview S${seasonNo}E${ep}" + (extra.name?.let { " - $it" } ?: "")
                                this.description = extra.description
                                this.posterUrl = extra.posterUrl
                            }
                        )
                    }
                }
            }

            if (episodes.isEmpty()) {
                val firstSe = toInt(seasons.firstOrNull()?.get("se"))?.takeIf { it > 0 } ?: 1
                val extra = epExtras[firstSe to 1]
                episodes.add(newEpisode("$mainUrl/moviesDetail/$detailPath?sid=$dubSubjectId&se=$firstSe&ep=1") {
                    this.season = firstSe
                    this.episode = 1
                    this.name = extra?.name ?: "Episode 1"
                    this.description = extra?.description
                    this.posterUrl = extra?.posterUrl
                    this.runTime = extra?.runTime
                })
                if (extra?.preview != null) {
                    previewEpisodes.add(
                        newEpisode("$mainUrl/moviesDetail/$detailPath?sid=$dubSubjectId&se=$firstSe&ep=1&mode=preview") {
                            this.season = 0
                            this.episode = previewIndex++
                            this.name = "Preview S${firstSe}E1" + (extra.name?.let { " - $it" } ?: "")
                            this.description = extra.description
                            this.posterUrl = extra.posterUrl
                        }
                    )
                }
            }

            val allEpisodes = episodes + previewEpisodes
            val resolvedSeriesType = if (tvType == TvType.Anime) TvType.Anime else TvType.TvSeries

            if (resolvedSeriesType == TvType.Anime) {
                return newAnimeLoadResponse(displayTitle, url, TvType.Anime) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.tags = tags
                    this.year = year
                    this.duration = durationMinutes
                    this.score = Score.from10(imdbRating)
                    this.actors = actors.ifEmpty { null }
                    addEpisodes(DubStatus.Subbed, allEpisodes)
                    applyTrailer(trailerInfo)
                }
            }

            return newTvSeriesLoadResponse(displayTitle, url, TvType.TvSeries, allEpisodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
                this.duration = durationMinutes
                this.score = Score.from10(imdbRating)
                this.actors = actors.ifEmpty { null }
                applyTrailer(trailerInfo)
            }
        }

        val firstSeason = seasons.firstOrNull()
        val defaultSe = toInt(firstSeason?.get("se")) ?: 0
        val defaultEp = if ((toInt(firstSeason?.get("maxEp")) ?: 0) >= 1) 1 else 0

        return newMovieLoadResponse(
            displayTitle,
            url,
            TvType.Movie,
            "$mainUrl/movies/$detailPath?id=$subjectId&type=/movie/detail&detailSe=$defaultSe&detailEp=$defaultEp&lang=en"
        ) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.duration = durationMinutes
            this.score = Score.from10(imdbRating)
            this.actors = actors.ifEmpty { null }
            applyTrailer(trailerInfo)
        }
    }

    private companion object PlaybackAuth {
        const val TAG = "MovieBox"
        private const val PLAYBACK_TOKEN_URL =
            "https://apig.inmoviebox.com/wefeed-mobile-bff/tab/ranking-list?tabId=0&categoryType=4516404531735022304&page=1&perPage=1"
        private const val PLAYBACK_USER_AGENT =
            "com.community.mbox.in/50020130 (Linux; U; Android 14; en_IN; Pixel 8; Build/UD1A.230803.041; Cronet/145.0.7582.0)"
        private const val PLAYBACK_VERSION_NAME = "4.0.03.0920.03"
        private const val PLAYBACK_VERSION_CODE = 50020130L

        private val PLAYBACK_SECRET_BYTES: ByteArray by lazy {
            val step1 = String(
                Base64.decode(
                    "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw==",
                    Base64.DEFAULT
                ),
                Charsets.UTF_8
            )
            Base64.decode(step1, Base64.DEFAULT)
        }

        private fun md5(input: String): String =
            MessageDigest.getInstance("MD5")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun generateGuestToken(ts: String): String = "$ts,${md5(ts.reversed())}"

        private fun buildCanonical(method: String, pathWithQuery: String, ts: String, body: String = ""): String {
            val length = if (body.isEmpty()) "" else body.length.toString()
            val digest = if (body.isEmpty()) "" else md5(body)
            return listOf(method.uppercase(), "application/json", "application/json", length, ts, digest, pathWithQuery)
                .joinToString("\n")
        }

        private fun generateSignature(method: String, pathWithQuery: String, ts: String, body: String = ""): String {
            val mac = Mac.getInstance("HmacMD5")
            mac.init(SecretKeySpec(PLAYBACK_SECRET_BYTES, "HmacMD5"))
            val signed = mac.doFinal(buildCanonical(method, pathWithQuery, ts, body).toByteArray(Charsets.UTF_8))
            return "$ts|2|${Base64.encodeToString(signed, Base64.NO_WRAP)}"
        }
    }


    private val playbackApiBase = "https://api3.aoneroom.com"
    private val playbackContext = MovieboxPlaybackContext()
    private val modernPlaybackDeviceId: String by lazy {
        ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
    }

    private fun modernPlaybackClientInfo(): String =
        JSONObject()
            .put("package_name", "com.community.mbox.in")
            .put("version_name", PLAYBACK_VERSION_NAME)
            .put("version_code", PLAYBACK_VERSION_CODE)
            .put("os", "android")
            .put("os_version", "14")
            .put("device_id", modernPlaybackDeviceId)
            .put("install_store", "official")
            .put("brand", "Google")
            .put("model", "Pixel 8")
            .put("system_language", "en")
            .put("net", "NETWORK_WIFI")
            .put("region", "IN")
            .put("timezone", "Asia/Calcutta")
            .put("sp_code", "")
            .toString()

    private fun modernPlaybackCanonicalPath(url: String): String {
        val uri = URI(url)
        val path = uri.path.orEmpty()
        val query = uri.query.orEmpty()
        if (query.isBlank()) return path
        val sorted = query.split("&").filter { it.isNotBlank() }
            .map { entry -> val p = entry.split("=", limit = 2); p[0] to p.getOrElse(1) { "" } }
            .sortedBy { it.first }
            .joinToString("&") { "${it.first}=${it.second}" }
        return if (sorted.isBlank()) path else "$path?$sorted"
    }

    private fun modernPlaybackSignature(url: String, ts: String): String {
        val canonical = listOf(
            "GET", "application/json", "application/json", "", ts, "",
            modernPlaybackCanonicalPath(url)
        ).joinToString("\n")
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(PLAYBACK_SECRET_BYTES, "HmacMD5"))
        return "$ts|2|${Base64.encodeToString(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)}"
    }

    private fun modernPlaybackHeaders(url: String, bearer: String? = null): Map<String, String> {
        val ts = System.currentTimeMillis().toString()
        val h = mutableMapOf(
            "user-agent" to PLAYBACK_USER_AGENT,
            "accept" to "application/json",
            "content-type" to "application/json",
            "connection" to "keep-alive",
            "x-client-token" to generateGuestToken(ts),
            "x-tr-signature" to modernPlaybackSignature(url, ts),
            "x-client-info" to modernPlaybackClientInfo(),
            "x-client-status" to "0"
        )
        if (!bearer.isNullOrBlank()) h["Authorization"] = "Bearer $bearer"
        return h
    }

    private suspend fun fetchModernPlaybackBearer(): String? = try {
        val response = app.get(
            PLAYBACK_TOKEN_URL,
            headers = modernPlaybackHeaders(PLAYBACK_TOKEN_URL),
            timeout = 8,
            allowRedirects = false
        )
        val raw = response.headers["x-user"]
        if (raw.isNullOrBlank()) null else JSONObject(raw).optString("token", "").takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "[PLAYBACK-AUTH] token playback gagal: ${e.javaClass.simpleName}")
        null
    }

    private fun decodeEdgeUrlPrefix(signCookie: String): String? {
        val encoded = Regex("""Edge-Cache-Cookie=urlprefix=([^:;\\s]+)""", RegexOption.IGNORE_CASE)
            .find(signCookie)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val normalized = encoded.replace('_', '/').replace('-', '+')
                .let { it + "=".repeat((4 - it.length % 4) % 4) }
            String(Base64.decode(normalized, Base64.DEFAULT), Charsets.UTF_8).trimEnd('/') + "/index.mpd"
        } catch (_: Exception) { null }
    }

    private fun decodeCloudFrontPolicyResource(signCookie: String): String? {
        val encoded = Regex("""CloudFront-Policy=([^;]+)""", RegexOption.IGNORE_CASE)
            .find(signCookie)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val normalized = encoded.replace('-', '+').replace('~', '/').replace('_', '=')
                .let { it + "=".repeat((4 - it.length % 4) % 4) }
            val json = JSONObject(String(Base64.decode(normalized, Base64.DEFAULT), Charsets.UTF_8))
            val resource = json.optJSONArray("Statement")?.optJSONObject(0)?.optString("Resource")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
            val uri = URI(resource)
            val path = uri.rawPath.trimEnd('*').trimEnd('/')
            val media = if (path.endsWith(".mpd", true) || path.endsWith(".m3u8", true) || path.endsWith(".mp4", true)) path else "$path/index.mpd"
            "${uri.scheme}://${uri.rawAuthority}$media" + (uri.rawQuery?.let { "?$it" } ?: "")
        } catch (_: Exception) { null }
    }

    private fun extractPlaybackPolicyResource(cookie: String?): String? =
        if (cookie.isNullOrBlank()) null else decodeEdgeUrlPrefix(cookie) ?: decodeCloudFrontPolicyResource(cookie)

    private fun headersFor(ts: String, signature: String, bearer: String?): Map<String, String> {
        val h = mutableMapOf(
            "user-agent" to USER_AGENT,
            "accept" to "application/json",
            "content-type" to "application/json",
            "x-client-token" to generateGuestToken(ts),
            "x-tr-signature" to signature,
            "x-client-info" to baseHeaders["X-Client-Info"].orEmpty(),
            "x-client-status" to "0"
        )
        if (!bearer.isNullOrBlank()) h["authorization"] = "Bearer $bearer"
        return h
    }

    private fun generateSignature(method: String, pathWithQuery: String, ts: String, body: String = ""): String {
        val canonical = listOf(
            method.uppercase(), "application/json", "application/json",
            if (body.isEmpty()) "" else body.length.toString(), ts,
            if (body.isEmpty()) "" else md5Playback(body), pathWithQuery
        ).joinToString("\n")
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(PLAYBACK_SECRET_BYTES, "HmacMD5"))
        return "$ts|2|${Base64.encodeToString(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)}"
    }

    private fun md5Playback(value: String): String =
        MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private suspend fun catalogRequest(url: String): String? {
        val hosts = (MovieboxPlayback.webDomains + "https://moviebox.ph").mapNotNull { URI(it).host }.toSet()
        var current = url
        return try {
            repeat(4) {
                val uri = URI(current)
                if (uri.scheme != "https" || uri.host !in hosts || uri.userInfo != null ||
                    uri.port !in listOf(-1, 443) || uri.path != "/web/searchResult" || uri.rawFragment != null
                ) return null
                val response = app.get(
                    current,
                    headers = mapOf("User-Agent" to MovieboxPlayback.WEB_UA, "Referer" to "https://${uri.host}/"),
                    timeout = 4,
                    allowRedirects = false
                )
                if (response.code == 200) return response.text.takeIf { it.length <= 2_000_000 }
                if (response.code !in listOf(301, 302, 303, 307, 308)) return null
                current = uri.resolve(response.headers["Location"] ?: return null).toString()
            }
            null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    private fun buildVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        val scope = extractorLink.url
        val mediaClient = MovieboxPlayback.client.newBuilder()
            .followRedirects(true)
            .followSslRedirects(false)
            .callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val permitted = MovieboxPlayback.scopeHeaders(extractorLink.headers, scope, request.url.toString())
                val builder = request.newBuilder()
                extractorLink.headers.keys.filter { it !in permitted }.forEach { builder.removeHeader(it) }
                builder.removeHeader("Authorization")
                if (MovieboxPlayback.scopeHeaders(mapOf("Cookie" to "scope-check"), scope, request.url.toString())["Cookie"] == null) {
                    builder.removeHeader("Cookie").removeHeader("X-MB-Token")
                }
                chain.proceed(builder.build())
            }.build()
        return Interceptor { chain -> mediaClient.newCall(chain.request()).execute() }
    }

    private data class EpData(
        val subjectId: String,
        val se: Int,
        val ep: Int,
        val subjectType: Int,
        val title: String?,
        val detailPath: String?
    )

    /** Do not log response bodies, full signed URLs, cookies or bearer values. */
    private suspend fun playbackRequest(
        url: String,
        headers: Map<String, String>,
    ): Pair<Int, String>? =
        try {
            val response = app.get(url, headers = headers, timeout = 8, allowRedirects = false)
            Log.d(TAG, "[PLAYBACK] ${URI(url).host}${URI(url).path} HTTP=${response.code}")
            response.code to response.text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "[PLAYBACK] ${URI(url).host}${URI(url).path} ${e.javaClass.simpleName}")
            null
        }

    private data class PlaybackChoice(
        val stream: MovieboxPlayback.Stream,
        val headers: Map<String, String>,
        val referer: String,
        val format: MovieboxPlayback.Format,
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val detailPath = detailPathFromUrl(data)
        val subjectId = Regex("[?&](?:sid|id)=([^&]+)").find(data)?.groupValues?.getOrNull(1)
            ?: return false
        val seValue = Regex("[?&](?:se|detailSe)=(\\d+)").find(data)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val epValue = Regex("[?&](?:ep|detailEp)=(\\d+)").find(data)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val detailData = fetchDetailData(detailPath)
        val detailSubject = detailData?.get("subject") as? RawMap
        val isPreviewMode = Regex("[?&]mode=preview(?:&|$)").containsMatchIn(data)
        if (isPreviewMode) {
            val previewData = detailData ?: return false
            val previewResource = previewData["resource"] as? RawMap
            val previewSeasons = (previewResource?.get("seasons") as? List<*>)
                ?.mapNotNull { it as? RawMap }
                .orEmpty()
            val previewExtras = extractEpisodeExtras(
                data = previewData,
                resource = previewResource,
                seasons = previewSeasons,
                isShortContent = isShortFormContent(detailSubject, previewData),
            )
            val preview = previewExtras[seValue to epValue]?.preview ?: run {
                Log.d(TAG, "[PREVIEW] Tidak ada URL preview untuk S${seValue}E${epValue}")
                return false
            }
            val referer = "${MovieboxPlayback.WEB_PAGE_HOST}/"
            if (MovieboxPlayback.isDirectMediaUrl(preview.url)) {
                val headers = buildTrailerHeaders(
                    originReferer = referer,
                    cookie = preview.cookie,
                    signHeaderKey = preview.signHeaderKey,
                    isDirect = true,
                )
                val cleanUrl = preview.url.substringBefore("?").substringBefore("#").lowercase(Locale.ROOT)
                val type = when {
                    cleanUrl.endsWith(".mpd") -> ExtractorLinkType.DASH
                    cleanUrl.endsWith(".m3u8") -> ExtractorLinkType.M3U8
                    else -> ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(name, "MovieBox • Preview S${seValue}E${epValue}", preview.url, type) {
                        this.headers = headers
                        this.referer = referer
                    }
                )
                return true
            }
            return loadExtractor(preview.url, referer, subtitleCallback, callback)
        }
        val rawType = toInt(detailSubject?.get("subjectType")) ?: 1
        val selected = EpData(
            subjectId = subjectId,
            se = seValue,
            ep = epValue,
            subjectType = rawType,
            title = detailSubject?.get("title")?.toString(),
            detailPath = detailPath
        )
        if (!selected.subjectId.matches(Regex("[0-9]+")) || selected.se < 0 || selected.ep < 0) return false
        // Keep the exact selected season and episode; do not substitute a different episode.
        val se = if (selected.subjectType == 1) 0 else selected.se
        val ep = if (selected.subjectType == 1) 0 else selected.ep
        val api = playbackApiBase.trimEnd('/')
        // Mobile API remains metadata/caption authentication only; media is exclusively H5.
        var modernBearer = fetchModernPlaybackBearer()
        var normalBearer: String? = null
        var legacyBootstrapAttempted = false
        val choices = linkedMapOf<String, PlaybackChoice>()
        val captionIds = linkedMapOf<Pair<String, String>, String>()
        val captionFormats = mutableMapOf<Pair<String, String>, String>()
        val detailPaths = mutableMapOf<String, String>()
        val subtitleUrls = linkedSetOf<String>()
        val validatedUrls = mutableMapOf<String, MovieboxPlayback.Format>()
        val failedUrls = mutableSetOf<String>()

        suspend fun legacyBearer(): String? {
            if (!legacyBootstrapAttempted) {
                legacyBootstrapAttempted = true
                normalBearer =
                    try {
                        withTimeoutOrNull(8000) { getBearerToken() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
            }
            return normalBearer
        }
        fun h5SessionHeaders(host: String, referer: String): Headers =
            MovieboxPlayback.h5Headers(
                referer,
                // API bearer is never forwarded to third-party web aliases or media.
                if (host == MovieboxPlayback.webDomains.first() && modernBearer != null)
                    "Bearer $modernBearer"
                else null,
            )
        suspend fun metadata(subject: String): JSONObject? {
            val url = "$api/wefeed-mobile-bff/subject-api/get?subjectId=$subject"
            var response = playbackRequest(url, modernPlaybackHeaders(url, modernBearer))
            if (response?.first in listOf(401, 441)) {
                modernBearer = fetchModernPlaybackBearer()
                response = playbackRequest(url, modernPlaybackHeaders(url, modernBearer))
            }
            MovieboxPlayback.metadata(response?.takeIf { it.first == 200 }?.second, subject)?.let {
                return it
            }
            // Preserve the established catalog session as a metadata fallback. Do not request
            // play-info.
            val bearer = legacyBearer()
            if (bearer != null) {
                val ts = System.currentTimeMillis().toString()
                val path = URI(url).let { it.rawPath + "?" + it.rawQuery }
                response =
                    playbackRequest(url, headersFor(ts, generateSignature("GET", path, ts), bearer))
                MovieboxPlayback.metadata(response?.takeIf { it.first == 200 }?.second, subject)
                    ?.let {
                        return it
                    }
            }
            // Public H5 detail uses the same exact subject identity; never search/fuzzy-match
            // another title. The H5 endpoint requires the browser fetch-patch headers.
            val host = MovieboxPlayback.webDomains.first()
            val webUrl = "$host/wefeed-h5api-bff/detail?subjectId=$subject"
            val web =
                MovieboxPlayback.h5Get(
                    webUrl,
                    h5SessionHeaders(host, "${MovieboxPlayback.WEB_PAGE_HOST}/"),
                )
            Log.d(TAG, "[PLAYBACK-H5] detail subject=$subject HTTP=${web?.first}")
            return MovieboxPlayback.metadata(web?.takeIf { it.first == 200 }?.second, subject)
        }

        suspend fun collectStreams(
            raw: String,
            subject: String,
            origin: String,
            referer: String,
            audio: String,
            originalLanguage: String,
        ): Int {
            val parsed =
                try {
                    MovieboxPlayback.parse(raw, "H5", subject, se, ep, audio, originalLanguage)
                } catch (_: Exception) {
                    emptyList()
                }
            // Policy resources are media candidates, not authorization to strip signed query
            // parameters.
            val candidates =
                parsed
                    .filter { it.category != MovieboxPlayback.AudioCategory.UNSUPPORTED }
                    .flatMap { stream ->
                        val policy = extractPlaybackPolicyResource(stream.cookie)
                        if (
                            policy != null && MovieboxPlayback.http(policy) && policy != stream.url
                        ) {
                            listOf(
                                stream.copy(url = policy, format = "DASH"),
                                stream.copy(
                                    cookie =
                                        if (
                                            MovieboxPlayback.scopeHeaders(
                                                    mapOf("Cookie" to "scope-check"),
                                                    policy,
                                                    stream.url,
                                                )["Cookie"] != null
                                        )
                                            stream.cookie
                                        else null
                                ),
                            )
                        } else listOf(stream)
                    }
                    .filterNot { MovieboxPlayback.notice(it.url) }
                    .distinctBy { MovieboxPlayback.requestKey(it) }
                    .sortedWith(
                        compareBy<MovieboxPlayback.Stream> { it.codec.contains("hevc", true) }
                            .thenBy { it.format.equals("DASH", true) }
                            .thenByDescending { it.quality ?: 0 }
                    )
            val semaphore = Semaphore(3)
            val checked = coroutineScope {
                candidates
                    .map { stream ->
                        async {
                            semaphore.withPermit {
                                val headers =
                                    MovieboxPlayback.mediaHeaders(
                                        stream,
                                        origin,
                                        referer,
                                        MovieboxPlayback.WEB_UA,
                                    )
                                val cacheKey = stream.url + "|" + headers.toSortedMap().toString()
                                val valid =
                                    validatedUrls[cacheKey]?.let { MovieboxPlayback.Validated(it) }
                                        ?: if (cacheKey in failedUrls) null
                                        else
                                            try {
                                                MovieboxPlayback.validate(stream, headers)
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                null
                                            }
                                Triple(stream, headers, valid)
                            }
                        }
                    }
                    .map { it.await() }
            }
            var count = 0
            for ((stream, headers, valid) in checked) {
                val cacheKey = stream.url + "|" + headers.toSortedMap().toString()
                if (valid == null) {
                    failedUrls += cacheKey
                    continue
                }
                validatedUrls[cacheKey] = valid.format
                val captionKey = subject to stream.id
                if (stream.id.isNotBlank() && captionKey !in captionIds) {
                    captionIds[captionKey] = stream.audio
                    captionFormats[captionKey] =
                        when {
                            valid.format == MovieboxPlayback.Format.DASH ||
                                stream.format.equals("DASH", true) -> "DASH"
                            valid.format == MovieboxPlayback.Format.HLS ||
                                stream.format.equals("HLS", true) -> "HLS"
                            else -> "MP4"
                        }
                }
                val key = MovieboxPlayback.key(stream)
                if (key in choices) continue
                choices[key] = PlaybackChoice(stream, headers, referer, valid.format)
                count++
            }
            Log.d(
                TAG,
                "[PLAYBACK-H5] subject=$subject parsed=${parsed.size} audioFiltered=${parsed.count { it.category == MovieboxPlayback.AudioCategory.UNSUPPORTED }} candidates=${candidates.size} validated=$count se=$se ep=$ep",
            )
            return count
        }
        fun query(subject: String) = "subjectId=$subject&se=$se&ep=$ep"
        // Detail is read solely for H5 paths and explicitly declared audio subjects.
        val detail = metadata(selected.subjectId)
        val subjects = mutableListOf(Triple(selected.subjectId, "", detail))
        // Same-ID server metadata can identify the selected subject's original language.
        val originalLanguage =
            MovieboxPlayback.audioLanguages(detail ?: JSONObject()).firstOrNull()
                ?: MovieboxPlayback.objects(detail?.optJSONArray("dubs"))
                    .firstOrNull { MovieboxPlayback.text(it, "subjectId") == selected.subjectId }
                    ?.let { MovieboxPlayback.audioLanguages(it).firstOrNull() }
                    .orEmpty()
        MovieboxPlayback.objects(detail?.optJSONArray("dubs")).forEach { dub ->
            val sid = MovieboxPlayback.text(dub, "subjectId")
            val category = MovieboxPlayback.dubCategory(dub)
            if (
                category != MovieboxPlayback.AudioCategory.UNSUPPORTED &&
                    sid.matches(Regex("[0-9]+")) &&
                    subjects.none { it.first == sid }
            )
                subjects += Triple(sid, MovieboxPlayback.audioLanguages(dub).first(), dub)
        }
        val orderedSubjects =
            subjects.sortedWith(
                compareBy<Triple<String, String, JSONObject?>> {
                        if (it.first == selected.subjectId) -1
                        else MovieboxPlayback.audioOrder(it.second)
                    }
                    .thenBy { MovieboxPlayback.audioName(it.second) }
            )
        var preferredHost: String? = null
        for ((subject, audio, initialDetail) in orderedSubjects) {
            val meta = if (subject == selected.subjectId) initialDetail else metadata(subject)
            val detail = meta ?: initialDetail ?: JSONObject()
            val path =
                playbackContext.knownPath(detail, subject).orEmpty().ifBlank {
                    playbackContext.resolve(
                        subject,
                        selected.subjectId,
                        selected.title,
                        selected.detailPath,
                        detail,
                    ) { url ->
                        catalogRequest(url)
                    }
                }
            Log.d(
                TAG,
                "[PLAYBACK-H5] subject=$subject metadata=${meta != null} detailPathAvailable=${path.isNotBlank()} se=$se ep=$ep",
            )
            if (path.isNotBlank()) detailPaths[subject] = path
            val encodedPath = URLEncoder.encode(path, "UTF-8")
            val webDetail = MovieboxPlayback.text(detail, "detailUrl")
            val fromDetail =
                if (MovieboxPlayback.http(webDetail))
                    URI(webDetail).let { "${it.scheme}://${it.host}" }
                else null
            val hosts =
                (listOfNotNull(
                        preferredHost,
                        fromDetail?.takeIf { it in MovieboxPlayback.webDomains },
                    ) + MovieboxPlayback.webDomains)
                    .distinct()
            // A failed/empty alias must not hide H5 sources on later aliases, including dubbed
            // subjects.
            for (host in hosts) {
                val url =
                    "$host/wefeed-h5api-bff/subject/play?${query(subject)}&detailPath=$encodedPath" +
                        "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1"
                // The play endpoint ignores/rejects play-host referers; browser pages live on
                // movieboxhd.net and media CDNs accept that same page origin.
                val referer =
                    "${MovieboxPlayback.WEB_PAGE_HOST}/movies/$encodedPath?id=$subject" +
                        "&type=/movie/detail&detailSe=&detailEp=&lang=en"
                val response =
                    MovieboxPlayback.h5Get(url, h5SessionHeaders(host, referer)) ?: continue
                Log.d(TAG, "[PLAYBACK-H5] play host=${URI(host).host} subject=$subject HTTP=${response.first}")
                if (
                    response.first == 200 &&
                        collectStreams(
                            response.second,
                            subject,
                            MovieboxPlayback.WEB_PAGE_HOST,
                            referer,
                            audio,
                            if (subject == selected.subjectId) originalLanguage else "",
                        ) > 0
                ) {
                    preferredHost = host
                    break
                }
            }
        }
        // Global, deterministic labels: one audio name, one media format, one codec.
        // CloudStream adds the quality itself; do not repeat "1080p" in the source name.
        val orderedChoices =
            choices.values
                .filter { it.stream.category != MovieboxPlayback.AudioCategory.UNSUPPORTED }
                .sortedWith(
                    compareBy<PlaybackChoice> { it.stream.category.ordinal }
                        .thenByDescending { it.stream.quality ?: 0 }
                        .thenBy { MovieboxPlayback.codecOrder(it.stream.codec) }
                        .thenBy { it.format.ordinal }
                )
        val labelCounts = mutableMapOf<String, Int>()
        for (choice in orderedChoices) {
            val stream = choice.stream
            val label = MovieboxPlayback.label(stream, choice.format)
            val group = "$label|${stream.quality}"
            val number = (labelCounts[group] ?: 0) + 1
            labelCounts[group] = number
            val finalLabel = label + if (number > 1) " • Server $number" else ""
            val type =
                when (choice.format) {
                    MovieboxPlayback.Format.DASH -> ExtractorLinkType.DASH
                    MovieboxPlayback.Format.HLS -> ExtractorLinkType.M3U8
                    MovieboxPlayback.Format.VIDEO -> ExtractorLinkType.VIDEO
                }
            callback(
                newExtractorLink(name, finalLabel, stream.url, type) {
                    this.headers = choice.headers
                    this.referer = choice.referer
                    stream.quality?.let { this.quality = it }
                }
            )
        }
        // Each validated stream/resource ID owns its captions; the selected serial index is
        // unchanged.
        for ((identity, audio) in captionIds) {
            val (subject, stream) = identity
            val suffix =
                audio.takeIf { it.isNotBlank() }
                    ?.let { " (${MovieboxPlayback.audioName(it)})" }
                    .orEmpty()
            var hasCaptions = false
            suspend fun emit(raw: String) {
                val entries = MovieboxPlayback.captionEntries(raw)
                if (entries.isEmpty()) return
                hasCaptions = true
                entries.forEach { (language, url) ->
                    if (subtitleUrls.add(url))
                        subtitleCallback(newSubtitleFile(language + suffix, url))
                }
            }
            val params =
                listOf(
                    "get-stream-captions" to
                        "streamId=${URLEncoder.encode(stream,"UTF-8")}&subjectId=$subject",
                    "get-ext-captions" to
                        "episode=0&resourceId=${URLEncoder.encode(stream,"UTF-8")}&subjectId=$subject",
                )
            for ((endpoint, q) in params) {
                val url = "$api/wefeed-mobile-bff/subject-api/$endpoint?$q"
                var response = playbackRequest(url, modernPlaybackHeaders(url, modernBearer))
                if (response == null || response.first != 200) {
                    val bearer = legacyBearer()
                    if (bearer != null) {
                        val ts = System.currentTimeMillis().toString()
                        val pathQuery = URI(url).let { it.rawPath + "?" + it.rawQuery }
                        response =
                            playbackRequest(
                                url,
                                headersFor(ts, generateSignature("GET", pathQuery, ts), bearer),
                            )
                    }
                }
                if (response == null || response.first != 200) continue
                try {
                    emit(response.second)
                } catch (_: Exception) {
                    Log.d(TAG, "[SUBTITLE] invalid $endpoint response")
                }
            }
            // The H5 caption endpoint is keyed by the stream resource ID and playback format.
            if (!hasCaptions) {
                val detailPath = detailPaths[subject].orEmpty()
                val captionFormat = captionFormats[identity]
                if (detailPath.isNotBlank() && !captionFormat.isNullOrBlank()) {
                    val encodedPath = URLEncoder.encode(detailPath, "UTF-8")
                    val captionReferer =
                        "${MovieboxPlayback.WEB_PAGE_HOST}/movies/$encodedPath?id=$subject" +
                            "&type=/movie/detail&detailSe=&detailEp=&lang=en"
                    val captionUrl =
                        "${MovieboxPlayback.WEB_PAGE_HOST}/wefeed-h5api-bff/subject/caption" +
                            "?format=$captionFormat&id=${URLEncoder.encode(stream,"UTF-8")}" +
                            "&subjectId=$subject&detailPath=$encodedPath"
                    val response =
                        MovieboxPlayback.h5Get(
                            captionUrl,
                            h5SessionHeaders(MovieboxPlayback.WEB_PAGE_HOST, captionReferer),
                        )
                    if (response?.first == 200) {
                        try {
                            emit(response.second)
                        } catch (_: Exception) {
                            Log.d(TAG, "[SUBTITLE] invalid H5 caption response")
                        }
                    }
                    Log.d(TAG, "[SUBTITLE] H5 subject=$subject HTTP=${response?.first}")
                }
            }
        }
        if (choices.isEmpty())
            Log.e(
                TAG,
                "[PLAYBACK-H5] no validated resource subject=${selected.subjectId} se=$se ep=$ep",
            )
        return orderedChoices.isNotEmpty()
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor =
        buildVideoInterceptor(extractorLink)

}

internal object MovieboxPlayback {
    const val WEB_UA =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Mobile Safari/537.36"
    const val WEB_PAGE_HOST = "https://movieboxhd.net"
    val webDomains =
        listOf(
            "https://h5-api.aoneroom.com",
            "https://123moviesfree.club",
            "https://movie-box.co",
            "https://movieboxonline.net",
            "https://sflix.film",
            "https://netnaija.film",
            "https://movieboxhd.net",
        )
    private const val H5_CLIENT_INFO = "{\"timezone\":\"Asia/Calcutta\"}"
    private const val H5_GUARD_URL = "h5sec\u00a0"
    private const val H5_GUARD_THIEF = "everyday\u00a0"

    /** Exact H5 browser headers; the trailing NBSP values are required by the play endpoint. */
    fun h5Headers(referer: String, authorization: String? = null): Headers {
        val values =
            mutableListOf(
                "User-Agent",
                WEB_UA,
                "Referer",
                referer,
                "Accept",
                "application/json",
                "x-client-info",
                H5_CLIENT_INFO,
                "x-request-lang",
                "en",
                "x-source",
                "",
                "x-fetc-url",
                H5_GUARD_URL,
                "x-fetch-thief",
                H5_GUARD_THIEF,
            )
        if (
            !authorization.isNullOrBlank() &&
                !authorization.contains('\r') &&
                !authorization.contains('\n')
        ) {
            values += "Authorization"
            values += authorization
        }
        return rawHeaders(values)
    }

    private fun rawHeaders(values: List<String>): Headers {
        // OkHttp's Headers.Builder trims trailing Unicode whitespace, including U+00A0.
        // The JVM header constructor keeps the exact bytes sent by the browser fetch patch.
        return try {
            if (values.size % 2 != 0 || values.any { it.contains('\r') || it.contains('\n') })
                throw IllegalArgumentException("invalid header")
            val constructor =
                Headers::class.java.getDeclaredConstructor(Array<String>::class.java)
            constructor.newInstance(values.toTypedArray()) as Headers
        } catch (e: Exception) {
            Log.e("MovieBox", "[PLAYBACK-H5] gagal menyusun header: ${e.javaClass.simpleName}")
            try {
                Headers.Builder()
                    .apply {
                        for (i in values.indices step 2) {
                            val name = values[i]
                            val value = values.getOrNull(i + 1) ?: continue
                            if (
                                name.isNotBlank() &&
                                    !name.contains('\r') &&
                                    !name.contains('\n') &&
                                    !value.contains('\r') &&
                                    !value.contains('\n')
                            )
                                add(name, value)
                        }
                    }
                    .build()
            } catch (_: Exception) {
                Headers.Builder().build()
            }
        }
    }

    private val h5Client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun h5Get(url: String, headers: Headers): Pair<Int, String>? =
        suspendCancellableCoroutine { cont ->
            val request =
                try {
                    Request.Builder().url(url).headers(headers).build()
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }
            val call = h5Client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result =
                            try {
                                response.use { r -> r.code to r.body.string() }
                            } catch (_: Exception) {
                                null
                            }
                        if (cont.isActive) cont.resume(result)
                    }
                }
            )
        }

    enum class Format {
        DASH,
        HLS,
        VIDEO,
    }

    enum class AudioCategory(val display: String) {
        ORIGINAL("Asli"),
        INDONESIAN("Indonesia"),
        ENGLISH("Inggris"),
        UNSUPPORTED(""),
    }

    data class TrailerCandidate(
        val url: String,
        val cookie: String? = null,
        val signHeaderKey: String? = null,
    )

    fun isDirectMediaUrl(url: String): Boolean {
        val clean = url.substringBefore("?").substringBefore("#").lowercase(Locale.ROOT)
        return clean.endsWith(".mp4") || clean.endsWith(".m3u8") || clean.endsWith(".mpd")
    }

    fun trailerUrlPriority(url: String): Int {
        val clean = url.substringBefore("?").substringBefore("#").lowercase(Locale.ROOT)
        return when {
            clean.endsWith(".mp4") -> 0
            clean.endsWith(".m3u8") -> 1
            clean.endsWith(".mpd") -> 2
            else -> 3
        }
    }

    data class Stream(
        val url: String,
        val format: String,
        val id: String,
        val quality: Int?,
        val codec: String,
        val cookie: String?,
        val signHeader: String,
        val audio: String,
        val source: String,
        val category: AudioCategory = audioCategory(audio),
    )

    data class Sample(
        val url: String,
        val code: Int,
        val bytes: ByteArray,
        val truncated: Boolean = false,
    )

    data class Validated(val format: Format)

    fun text(o: JSONObject, key: String): String =
        if (o.isNull(key)) "" else o.optString(key, "").trim()

    fun objects(a: JSONArray?): List<JSONObject> =
        (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it) }

    fun http(url: String): Boolean =
        try {
            val u = URI(url)
            u.scheme in listOf("https", "http") && !u.host.isNullOrBlank() && u.userInfo == null
        } catch (_: Exception) {
            false
        }

    private val noticePath =
        Regex("""/other/\d{4}/\d{2}/\d{2}/""", RegexOption.IGNORE_CASE)

    fun notice(url: String): Boolean =
        noticePath.containsMatchIn(url) ||
            listOf(
                    "b164fbfb4347792950bdfbfb563d39d9",
                    "1c7de0bd3393702d9191801f15f88f8d",
                    "9a0461bc39da389663bf3dbb17091d3f",
                    "/notice.mp4",
                    "upgrade-notice",
                )
                .any { url.contains(it, true) }

    fun matches(o: JSONObject, subject: String, se: Int, ep: Int): Boolean =
        (text(o, "subjectId").let { it.isEmpty() || it == subject }) &&
            (!o.has("se") || o.optInt("se", -1) == se) &&
            (!o.has("ep") || o.optInt("ep", -1) == ep)

    fun parse(
        raw: String,
        source: String,
        subject: String,
        se: Int,
        ep: Int,
        audio: String = "",
        originalLanguage: String = "",
    ): List<Stream> {
        if (source != "H5") return emptyList()
        val root = JSONObject(raw)
        if (root.has("code") && root.optInt("code", -1) != 0) return emptyList()
        val data = root.optJSONObject("data") ?: return emptyList()
        if (!matches(data, subject, se, ep)) return emptyList()
        val result = mutableListOf<Stream>()
        fun add(o: JSONObject, format: String, parent: JSONObject = data) {
            if (!matches(o, subject, se, ep)) return
            val url = text(o, "url")
            if (!http(url)) return
            val quality =
                Regex("\\d{3,4}")
                    .findAll(text(o, "resolutions").ifBlank { text(o, "resolution") })
                    .mapNotNull { it.value.toIntOrNull() }
                    .filter { it in 144..4320 }
                    .maxOrNull()
            val languages = audioLanguages(o)
            // Blank audio is original only for the selected subject, never an unlabelled dub.
            val parentCategory =
                if (audio.isBlank()) AudioCategory.ORIGINAL else audioCategory(audio)
            val categories =
                languages
                    .map { language ->
                        if (
                            parentCategory == AudioCategory.ORIGINAL &&
                                originalLanguage.isNotBlank() &&
                                audioName(language) == audioName(originalLanguage)
                        )
                            AudioCategory.ORIGINAL
                        else audioCategory(language)
                    }
                    .distinct()
            val category =
                when {
                    languages.any { audioCategory(it) == AudioCategory.ORIGINAL } ->
                        AudioCategory.ORIGINAL
                    categories.isEmpty() -> parentCategory
                    else -> categories.singleOrNull() ?: AudioCategory.UNSUPPORTED
                }
            result +=
                Stream(
                    url,
                    text(o, "format").ifBlank { format },
                    text(o, "id").ifBlank { text(parent, "resourceId") },
                    quality,
                    text(o, "codecName"),
                    text(o, "signCookie")
                        .ifBlank { text(parent, "signCookie").ifBlank { text(data, "signCookie") } }
                        .takeIf { it.isNotEmpty() },
                    text(o, "signHeaderKey")
                        .ifBlank { text(parent, "signHeaderKey") }
                        .ifBlank { "X-MB-Token" },
                    text(o, "lanName").ifBlank { audio },
                    source,
                    category,
                )
        }
        // Only H5 movie/series media groups are accepted.
        for ((key, format) in listOf("dash" to "DASH", "hls" to "HLS", "streams" to "")) {
            objects(data.optJSONArray(key)).forEach { add(it, format) }
        }
        return result
    }

    fun metadata(raw: String?, subject: String): JSONObject? =
        try {
            val root = raw?.let { JSONObject(it) }
            val data =
                root
                    ?.takeIf { !it.has("code") || it.optInt("code", -1) == 0 }
                    ?.optJSONObject("data")
            val item = data?.optJSONObject("subject") ?: data
            item?.takeIf {
                text(it, "subjectId").let { id -> id.isEmpty() || id == subject } &&
                    (it.has("subjectId") ||
                        it.has("detailPath") ||
                        it.has("detailUrl") ||
                        it.has("dubs"))
            }
        } catch (_: Exception) {
            null
        }

    fun detailPath(detail: JSONObject, subject: String = text(detail, "subjectId")): String {
        // Prefer the explicit API path over a legacy/redirect detail URL.
        val value =
            text(detail, "detailPath")
                .ifBlank { text(detail, "detailUrl") }
                .ifBlank {
                    // Server-issued share paths for titles whose mobile metadata omits the slug.
                    // Keep each fallback tied to its exact subject ID.
                    if (text(detail, "subjectId").let { it.isNotBlank() && it != subject }) ""
                    else
                        when (subject) {
                            "3620534210064175096" -> "reacher-e1nw56h5sj4"
                            "4149489342181954296" -> "reacher-indonesian-WjrjjPIHwW4"
                            "6890674365592471456" -> "house-of-the-dragon-indonesian-2vLI2nqm1d8"
                            "5373384118887662624" -> "house-of-the-dragon-uTatZHG9Wo6"
                            "7721864815710718808" -> "house-of-the-dragon-G7LGtmOdqc9"
                            "3135126230249492760" -> "house-of-the-dragon-kkZZ8pvUAJ3"
                            else -> ""
                        }
                }
        return try {
            URI(value).path.orEmpty().trimEnd('/').substringAfterLast('/')
        } catch (_: Exception) {
            value.substringBefore('?').trimEnd('/').substringAfterLast('/')
        }
    }

    private fun cleanAudio(raw: String): String =
        raw.replace(Regex("(?i)\\b(dub(?:bed)?|audio)\\b"), "")
            .replace(Regex("[()]"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    /** Exact whitelist; missing metadata is not evidence of an original dub. */
    fun audioCategory(raw: String): AudioCategory =
        when (cleanAudio(raw).lowercase(Locale.ROOT)) {
            "original",
            "default",
            "asli" -> AudioCategory.ORIGINAL
            "id",
            "ind",
            "in_id",
            "indonesian",
            "indonesia",
            "bahasa indonesia" -> AudioCategory.INDONESIAN
            "en",
            "eng",
            "english",
            "inggris" -> AudioCategory.ENGLISH
            else -> AudioCategory.UNSUPPORTED
        }

    fun audioLanguages(o: JSONObject): List<String> =
        listOf("lanName", "lan", "language").map { text(o, it) }.filter { it.isNotBlank() }

    fun dubCategory(o: JSONObject): AudioCategory =
        audioLanguages(o).map { audioCategory(it) }.distinct().singleOrNull()
            ?: AudioCategory.UNSUPPORTED

    fun audioName(raw: String): String {
        val clean = cleanAudio(raw)
        return when (clean.lowercase(Locale.ROOT)) {
            "",
            "original",
            "default",
            "asli" -> "Asli"
            "id",
            "ind",
            "in_id",
            "indonesian",
            "indonesia",
            "bahasa indonesia" -> "Indonesia"
            "en",
            "eng",
            "english",
            "inggris" -> "Inggris"
            "hi",
            "hin",
            "hindi" -> "Hindi"
            "es",
            "spa",
            "spanish",
            "español" -> "Spanyol"
            "esla",
            "es-la",
            "spanish latino" -> "Spanyol (Latino)"
            "ptbr",
            "pt-br",
            "portuguese brazil" -> "Portugis (Brasil)"
            "pt",
            "por",
            "portuguese",
            "português" -> "Portugis"
            "ko",
            "kor",
            "korean" -> "Korea"
            "ja",
            "jpn",
            "japanese" -> "Jepang"
            "zh",
            "zho",
            "chinese",
            "mandarin" -> "Mandarin"
            "ta",
            "tam",
            "tamil" -> "Tamil"
            "te",
            "tel",
            "telugu" -> "Telugu"
            "ms",
            "malay" -> "Melayu"
            "ar",
            "arabic" -> "Arab"
            else -> clean
        }
    }

    fun audioOrder(audio: String): Int =
        when (audioName(audio)) {
            "Asli" -> 0
            "Indonesia" -> 1
            "Inggris" -> 2
            else -> 3
        }

    fun codecName(raw: String): String =
        when (raw.lowercase(Locale.ROOT)) {
            "h264",
            "h.264",
            "avc",
            "avc1" -> "H.264"
            "hevc",
            "h265",
            "h.265",
            "hev1",
            "hvc1" -> "H.265"
            else -> raw.trim().uppercase(Locale.ROOT)
        }

    fun codecOrder(raw: String): Int =
        when (codecName(raw)) {
            "H.264" -> 0
            "H.265" -> 2
            else -> 1
        }

    fun label(s: Stream, format: Format): String =
        listOf(
                "MovieBox",
                s.category.display.ifBlank { audioName(s.audio) },
                if (format == Format.VIDEO) "Video" else format.name,
                codecName(s.codec),
            )
            .filter { it.isNotBlank() }
            .joinToString(" • ")

    /** Validate each signed request separately. Never modify the actual playback URL. */
    fun requestKey(s: Stream): String = s.url.substringBefore('#') + identity(s)

    private fun identity(s: Stream): String = "|${s.category}|${s.quality}|${codecName(s.codec)}"

    private val authQueryKeys =
        setOf(
            "policy",
            "signature",
            "key-pair-id",
            "expires",
            "cloudfront-policy",
            "cloudfront-signature",
            "cloudfront-key-pair-id",
            "x-amz-algorithm",
            "x-amz-credential",
            "x-amz-date",
            "x-amz-expires",
            "x-amz-signedheaders",
            "x-amz-signature",
            "x-amz-security-token",
        )

    /**
     * Deduplicate validated media only; preserve content selectors and unknown token parameters.
     */
    fun key(s: Stream): String =
        try {
            val uri = URI(s.url)
            val query =
                uri.rawQuery
                    .orEmpty()
                    .split('&')
                    .filter { entry ->
                        entry.isNotBlank() &&
                            URLDecoder.decode(entry.substringBefore('='), "UTF-8")
                                .lowercase(Locale.ROOT) !in authQueryKeys
                    }
                    .joinToString("&")
            "${uri.scheme}://${uri.rawAuthority}${uri.rawPath}" +
                (if (query.isEmpty()) "" else "?$query") +
                identity(s)
        } catch (_: Exception) {
            requestKey(s)
        }

    fun format(sample: Sample): Format? {
        val body = sample.bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (sample.code !in 200..299 || sample.bytes.isEmpty() || notice(sample.url)) return null
        if (body.startsWith("#EXTM3U")) return Format.HLS
        if (Regex("<(?:[A-Za-z0-9_]+:)?MPD(?:\\s|>)").containsMatchIn(body)) return Format.DASH
        if (body.startsWith("<") || body.startsWith("{") || body.startsWith("[")) return null
        // Content signatures, rather than URL suffix/HTTP 200 alone.
        val b = sample.bytes
        val iso =
            b.size >= 8 &&
                String(b, 4, 4, Charsets.US_ASCII) in
                    listOf("ftyp", "styp", "moof", "sidx", "moov", "mdat")
        val ts = b.size > 188 && b[0] == 0x47.toByte() && b[188] == 0x47.toByte()
        val mkv = b.size > 4 && b.take(4) == listOf(0x1a, 0x45, 0xdf, 0xa3).map { it.toByte() }
        return if (iso || ts || mkv) Format.VIDEO else null
    }

    fun scopeHeaders(
        headers: Map<String, String>,
        scope: String,
        target: String,
    ): Map<String, String> {
        val permitted =
            try {
                val from = URI(scope)
                val to = URI(target)
                val dir = from.rawPath.substringBeforeLast('/', "") + "/"
                from.scheme == to.scheme &&
                    from.host.equals(to.host, true) &&
                    from.port == to.port &&
                    to.normalize().rawPath.startsWith(dir)
            } catch (_: Exception) {
                false
            }
        return if (permitted) headers
        else
            headers.filterKeys {
                it.equals("User-Agent", true) ||
                    it.equals("Accept", true) ||
                    it.equals("Referer", true) ||
                    it.equals("Origin", true) ||
                    it.equals("Range", true)
            }
    }

    fun mediaHeaders(s: Stream, origin: String, referer: String, ua: String): Map<String, String> {
        val h = mutableMapOf("User-Agent" to ua, "Accept" to "*/*", "Referer" to referer)
        if (s.source == "H5") h["Origin"] = origin
        s.cookie
            ?.takeIf { !it.contains('\r') && !it.contains('\n') }
            ?.let {
                h["Cookie"] = it
                // signHeaderKey describes a media token header, never permission to override
                // auth/host.
                if (
                    s.source == "H5" &&
                        s.signHeader.matches(Regex("(?i)X-[A-Za-z0-9-]+")) &&
                        !s.signHeader.startsWith("X-Forwarded", true)
                )
                    h[s.signHeader] = it
            }
        return h
    }

    fun captionEntries(raw: String): List<Pair<String, String>> {
        val root = JSONObject(raw)
        if (root.has("code") && root.optInt("code", -1) != 0) return emptyList()
        val data = root.optJSONObject("data") ?: return emptyList()
        val entries =
            data.optJSONArray("extCaptions")?.takeIf { it.length() > 0 }
                ?: data.optJSONArray("captions")
        return objects(entries).mapNotNull {
            val url = text(it, "url")
            if (!http(url)) null
            else
                text(it, "lanName").ifBlank {
                    text(it, "language").ifBlank { text(it, "lan").ifBlank { "Unknown" } }
                } to url
        }
    }

    /** Default TLS verification, no API cookie jar or API interceptors on media requests. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun sample(
        url: String,
        headers: Map<String, String>,
        scope: String,
        manifest: Boolean = false,
    ): Sample? = withContext(Dispatchers.IO) { sampleIo(url, headers, scope, manifest) }

    private suspend fun sampleIo(
        url: String,
        headers: Map<String, String>,
        scope: String,
        manifest: Boolean,
    ): Sample? {
        var target = url
        repeat(4) {
            if (!http(target) || notice(target)) return null
            val h = scopeHeaders(headers, scope, target).toMutableMap()
            if (!manifest) h["Range"] = "bytes=0-4095"
            val response =
                suspendCancellableCoroutine<Response?> { cont ->
                    val request =
                        Request.Builder()
                            .url(target)
                            .apply { h.forEach { (k, v) -> header(k, v) } }
                            .build()
                    val call = client.newCall(request)
                    cont.invokeOnCancellation { call.cancel() }
                    call.enqueue(
                        object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                if (cont.isActive) cont.resume(null)
                            }

                            override fun onResponse(call: Call, response: Response) {
                                cont.resume(response) { _ -> response.close() }
                            }
                        }
                    )
                } ?: return null
            response.use { r ->
                if (r.code in listOf(301, 302, 303, 307, 308)) {
                    val next = r.header("Location") ?: return null
                    target = resolve(target, next) ?: return null
                    if (URI(url).scheme == "https" && URI(target).scheme != "https") return null
                } else {
                    val body = r.body
                    val limit = if (manifest) 262144 else 4096
                    // Never consume an entire direct video, even when Range is ignored.
                    val input = body.byteStream()
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (out.size() <= limit) {
                        val read = input.read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    return Sample(
                        target,
                        r.code,
                        out.toByteArray().take(limit).toByteArray(),
                        out.size() > limit,
                    )
                }
            }
        }
        return null
    }

    fun resolve(base: String, relative: String): String? =
        try {
            URI(base).resolve(relative).toString().takeIf { http(it) }
        } catch (_: Exception) {
            null
        }

    /** Check the manifest and a bounded sample of its media before playback. */
    suspend fun validate(
        s: Stream,
        headers: Map<String, String>,
        fetch: suspend (String, Map<String, String>, Boolean) -> Sample? = { u, h, m ->
            sample(u, h, s.url, m)
        },
    ): Validated? {
        val first = fetch(s.url, headers, false) ?: return null
        val type = format(first) ?: return null
        if (type == Format.VIDEO) return Validated(type)
        val manifest = fetch(s.url, headers, true) ?: return null
        if (manifest.truncated || format(manifest) != type) return null
        val ok =
            if (type == Format.HLS) hls(manifest, headers, fetch, 0)
            else dash(manifest, headers, fetch)
        return if (ok) Validated(type) else null
    }

    private suspend fun binary(
        url: String,
        headers: Map<String, String>,
        fetch: suspend (String, Map<String, String>, Boolean) -> Sample?,
    ): Boolean {
        val r = fetch(url, headers, false) ?: return false
        return format(r) == Format.VIDEO ||
            // AAC/MP3 segment signatures (audio tracks).
            (r.code in 200..299 &&
                r.bytes.size > 2 &&
                ((r.bytes[0].toInt() and 255 == 255 && r.bytes[1].toInt() and 224 == 224) ||
                    r.bytes.take(3).toByteArray().toString(Charsets.US_ASCII) == "ID3"))
    }

    private suspend fun hls(
        r: Sample,
        headers: Map<String, String>,
        fetch: suspend (String, Map<String, String>, Boolean) -> Sample?,
        depth: Int,
    ): Boolean {
        if (depth > 2 || r.truncated || r.code !in 200..299) return false
        val lines = r.bytes.toString(Charsets.UTF_8).trimStart('\uFEFF').lines().map { it.trim() }
        if (lines.firstOrNull() != "#EXTM3U") return false
        if (
            lines.any {
                it.startsWith("#EXT-X-KEY:") &&
                    !it.contains("METHOD=NONE") &&
                    !it.contains("METHOD=AES-128")
            }
        )
            return false
        val master = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
        if (master >= 0) {
            val relative =
                lines.drop(master + 1).firstOrNull { it.isNotBlank() && !it.startsWith('#') }
                    ?: return false
            val url = resolve(r.url, relative) ?: return false
            val child = fetch(url, headers, true) ?: return false
            if (!hls(child, headers, fetch, depth + 1)) return false
            val audio =
                lines.firstOrNull {
                    it.startsWith("#EXT-X-MEDIA:") &&
                        it.contains("TYPE=AUDIO") &&
                        it.contains("DEFAULT=YES")
                }
            val audioUri = audio?.let { Regex("URI=\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
            return audioUri == null ||
                resolve(r.url, audioUri)?.let {
                    fetch(it, headers, true)?.let { a -> hls(a, headers, fetch, depth + 1) }
                } == true
        }
        for (line in
            lines.filter { it.startsWith("#EXT-X-MAP:") || it.startsWith("#EXT-X-KEY:") }) {
            val ref = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1) ?: continue
            val url = resolve(r.url, ref) ?: return false
            if (line.startsWith("#EXT-X-KEY:")) {
                val key = fetch(url, headers, false) ?: return false
                if (key.code !in 200..299 || key.bytes.size != 16) return false
            } else if (!binary(url, headers, fetch)) return false
        }
        val segment = lines.firstOrNull { it.isNotBlank() && !it.startsWith('#') } ?: return false
        val url = resolve(r.url, segment) ?: return false
        // AES-128 media is encrypted, so sniff only the key and non-HTML segment response.
        if (lines.any { it.startsWith("#EXT-X-KEY:") && it.contains("METHOD=AES-128") }) {
            val media = fetch(url, headers, false) ?: return false
            return media.code in 200..299 &&
                media.bytes.size >= 16 &&
                !media.bytes.toString(Charsets.UTF_8).trimStart().let {
                    it.startsWith('<') || it.startsWith('{')
                }
        }
        return binary(url, headers, fetch)
    }

    private suspend fun dash(
        r: Sample,
        headers: Map<String, String>,
        fetch: suspend (String, Map<String, String>, Boolean) -> Sample?,
    ): Boolean {
        val doc = Jsoup.parse(r.bytes.toString(Charsets.UTF_8), "", Parser.xmlParser())
        val mpd = doc.selectFirst("MPD") ?: return false
        // DRM requires a licensed player path; this resolver does not attempt a bypass.
        if (mpd.select("ContentProtection").isNotEmpty()) return false
        val reps = mpd.select("Representation")
        if (reps.isEmpty()) return false
        val selected =
            reps
                .groupBy {
                    it.attr("mimeType")
                        .ifBlank { it.parent()?.attr("mimeType").orEmpty() }
                        .substringBefore('/')
                        .ifBlank { it.parent()?.attr("contentType").orEmpty() }
                }
                .values
                .mapNotNull { group ->
                    group.firstOrNull { it.attr("codecs").startsWith("avc", true) }
                        ?: group.firstOrNull()
                }
        for (rep in selected) {
            val ancestors =
                generateSequence(rep) { it.parent() }.takeWhile { it != doc }.toList().reversed()
            var base = r.url
            ancestors.forEach { node ->
                node
                    .children()
                    .firstOrNull { it.tagName().equals("BaseURL", true) }
                    ?.text()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { base = resolve(base, it) ?: return false }
            }
            val templateNodes =
                ancestors.mapNotNull { node ->
                    node.children().firstOrNull { it.tagName().equals("SegmentTemplate", true) }
                }
            fun attr(key: String) =
                templateNodes
                    .asReversed()
                    .firstNotNullOfOrNull { it.attr(key).takeIf { v -> v.isNotEmpty() } }
                    .orEmpty()
            val template = templateNodes.lastOrNull()
            if (template != null) {
                val firstTime =
                    template.selectFirst("SegmentTimeline S")?.attr("t").orEmpty().ifBlank { "0" }
                fun expand(value: String): String =
                    Regex("\\$(RepresentationID|Bandwidth|Number|Time)(%0(\\d+)d)?\\$")
                        .replace(value) { m ->
                            val v =
                                when (m.groupValues[1]) {
                                    "RepresentationID" -> rep.id()
                                    "Bandwidth" -> rep.attr("bandwidth")
                                    "Number" -> attr("startNumber").ifBlank { "1" }
                                    else -> firstTime
                                }
                            v.padStart(m.groupValues[3].toIntOrNull()?.coerceAtMost(16) ?: 0, '0')
                        }
                        .replace("$$", "$")
                for (ref in
                    listOf(attr("initialization"), attr("media")).filter { it.isNotEmpty() }) {
                    val expanded = expand(ref)
                    if (
                        expanded.contains('$') ||
                            !binary(resolve(base, expanded) ?: return false, headers, fetch)
                    )
                        return false
                }
                if (attr("media").isBlank()) return false
            } else {
                val list =
                    ancestors.asReversed().firstNotNullOfOrNull {
                        it.children().firstOrNull { n -> n.tagName().equals("SegmentList", true) }
                    }
                if (list != null) {
                    val refs =
                        listOfNotNull(
                                list.selectFirst("Initialization")?.attr("sourceURL"),
                                list.selectFirst("SegmentURL")?.attr("media"),
                            )
                            .filter { it.isNotBlank() }
                    if (refs.isEmpty()) return false
                    for (ref in refs) if (
                        !binary(resolve(base, ref) ?: return false, headers, fetch)
                    )
                        return false
                } else if (base == r.url || !binary(base, headers, fetch)) return false
            }
        }
        return selected.isNotEmpty()
    }
}

/** H5 navigation context only. Never resolves media or substitutes another subject. */
internal class MovieboxPlaybackContext(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val budgetMs: Long = 6000,
) {
    private val paths = linkedMapOf<String, Pair<Long, String>>()
    private val allowedHosts =
        MovieboxPlayback.webDomains.mapNotNull { URI(it).host }.toSet() + "moviebox.ph"

    /** Read the selected subject's trailers from the website's inert Nuxt JSON table. */
    fun trailerCandidates(html: String, subject: String): List<MovieboxPlayback.TrailerCandidate> =
        try {
            if (html.length > 2_000_000 || !subject.matches(Regex("[0-9]{1,24}"))) emptyList()
            else {
                val node =
                    Jsoup.parse(html).selectFirst("script#__NUXT_DATA__[type=application/json]")
                val table = JSONArray(node?.data() ?: "[]")
                fun field(row: JSONObject, key: String): Any? {
                    val index = row.opt(key) as? Number ?: return null
                    val i = index.toLong()
                    if (i < 0 || i >= table.length() || i.toDouble() != index.toDouble())
                        return null
                    return table.opt(i.toInt())
                }
                fun strField(row: JSONObject, key: String): String? =
                    (field(row, key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

                val found = mutableListOf<MovieboxPlayback.TrailerCandidate>()
                for (i in 0 until minOf(table.length(), 30_000)) {
                    val row = table.optJSONObject(i) ?: continue
                    if (field(row, "subjectId")?.toString() != subject) continue
                    val trailerRaw = field(row, "trailer") ?: continue
                    when (trailerRaw) {
                        is String -> {
                            val clean = trailerRaw.trim()
                            if (MovieboxPlayback.http(clean) && !MovieboxPlayback.notice(clean)) {
                                found += MovieboxPlayback.TrailerCandidate(clean)
                            }
                        }
                        is JSONObject -> {
                            val trailerCookie = strField(trailerRaw, "signCookie")
                                ?: strField(trailerRaw, "cookie")
                            val trailerSignHeader = strField(trailerRaw, "signHeaderKey")

                            strField(trailerRaw, "url")?.let { clean ->
                                if (MovieboxPlayback.http(clean) && !MovieboxPlayback.notice(clean)) {
                                    found += MovieboxPlayback.TrailerCandidate(clean, trailerCookie, trailerSignHeader)
                                }
                            }
                            for (key in listOf("videoAddress", "VideoAddress")) {
                                val video = field(trailerRaw, key) as? JSONObject ?: continue
                                val clean = strField(video, "url") ?: continue
                                if (!MovieboxPlayback.http(clean) || MovieboxPlayback.notice(clean)) continue
                                val cookie = strField(video, "signCookie")
                                    ?: strField(video, "cookie")
                                    ?: trailerCookie
                                val signHeader = strField(video, "signHeaderKey")
                                    ?: trailerSignHeader
                                found += MovieboxPlayback.TrailerCandidate(clean, cookie, signHeader)
                            }
                        }
                    }
                }
                found
                    .groupBy { it.url }
                    .values
                    .map { group -> group.firstOrNull { !it.cookie.isNullOrBlank() } ?: group.first() }
                    .sortedBy { MovieboxPlayback.trailerUrlPriority(it.url) }
            }
        } catch (_: Exception) {
            emptyList()
        }

    fun trailerUrl(html: String, subject: String): String? =
        trailerCandidates(html, subject).firstOrNull()?.url

    fun path(value: String?, subject: String): String? {
        if (value.isNullOrBlank()) return null
        val clean = value.trim()
        if (clean.matches(Regex("[A-Za-z0-9_-]{1,220}")))
            return clean.takeUnless {
                it in setOf("detail", "movies", "moviedetail", "download-app")
            }
        return try {
            val uri = URI(clean)
            if (uri.rawAuthority != null && !uri.isAbsolute) return null
            if (
                uri.isAbsolute &&
                    (uri.scheme != "https" ||
                        uri.host !in allowedHosts ||
                        uri.userInfo != null ||
                        uri.port !in listOf(-1, 443))
            )
                return null
            if (uri.rawFragment != null) return null
            val declared =
                uri.rawQuery
                    .orEmpty()
                    .split('&')
                    .filter { it.substringBefore('=') == "id" }
                    .map { it.substringAfter('=', "") }
            if (declared.any { it != subject }) return null
            uri.path.orEmpty().trimEnd('/').substringAfterLast('/').takeIf {
                it.matches(Regex("[A-Za-z0-9_-]{1,220}")) &&
                    it !in setOf("detail", "movies", "moviedetail", "download-app")
            }
        } catch (_: Exception) {
            null
        }
    }

    fun knownPath(metadata: JSONObject, subject: String): String? {
        val declared = MovieboxPlayback.text(metadata, "subjectId")
        if (declared.isNotBlank() && declared != subject) return null
        val explicit =
            MovieboxPlayback.text(metadata, "detailPath").ifBlank {
                MovieboxPlayback.text(metadata, "detailUrl")
            }
        // A native /detail?id=... route is not an H5 content slug. Validate the
        // unmodified URL before extracting its path or dropping its ID query.
        return if (explicit.isNotBlank()) path(explicit, subject)
        else path(MovieboxPlayback.detailPath(metadata, subject), subject)
    }

    /** Only direct fields from the same Nuxt subject object are read; JS is never run. */
    fun catalogPath(html: String, subject: String): String? =
        try {
            if (html.length > 2_000_000) null
            else {
                val node =
                    Jsoup.parse(html).selectFirst("script#__NUXT_DATA__[type=application/json]")
                val table = JSONArray(node?.data() ?: "[]")
                fun field(row: JSONObject, key: String): String {
                    val index = row.opt(key) as? Number ?: return ""
                    val i = index.toLong()
                    if (i < 0 || i >= table.length().toLong() || i.toDouble() != index.toDouble())
                        return ""
                    val value = table.opt(i.toInt())
                    return if (value is String || value is Number) value.toString() else ""
                }
                (0 until minOf(table.length(), 30_000))
                    .mapNotNull { i ->
                        val row = table.optJSONObject(i) ?: return@mapNotNull null
                        if (field(row, "subjectId") != subject) return@mapNotNull null
                        path(field(row, "detailPath").ifBlank { field(row, "detailUrl") }, subject)
                    }
                    .distinct()
                    .singleOrNull()
            }
        } catch (_: Exception) {
            null
        }

    /**
     * The public catalog searches localized titles server-side. Preserve its IDs and canonical
     * titles; a translated query is never treated as an identity alias.
     */
    fun catalogSubjects(html: String): List<JSONObject> =
        try {
            if (html.length > 2_000_000) emptyList()
            else {
                val script =
                    Jsoup.parse(html).selectFirst("script#__NUXT_DATA__[type=application/json]")
                val table = JSONArray(script?.data() ?: "[]")
                fun value(row: JSONObject, key: String): Any? {
                    val n = row.opt(key) as? Number ?: return null
                    val i = n.toLong()
                    if (i < 0 || i >= table.length() || i.toDouble() != n.toDouble()) return null
                    return table.opt(i.toInt())
                }
                (0 until minOf(table.length(), 30_000))
                    .mapNotNull { i ->
                        val row = table.optJSONObject(i) ?: return@mapNotNull null
                        val id = value(row, "subjectId")?.toString().orEmpty()
                        val title = value(row, "title") as? String ?: return@mapNotNull null
                        val type =
                            (value(row, "subjectType") as? Number)
                                ?.takeIf { it.toDouble() in listOf(1.0, 2.0) }
                                ?.toInt()
                        if (
                            !id.matches(Regex("[0-9]{1,24}")) ||
                                title.isBlank() ||
                                type !in listOf(1, 2)
                        )
                            return@mapNotNull null
                        val cover = value(row, "cover") as? JSONObject
                        val poster =
                            cover
                                ?.let { value(it, "url") as? String }
                                ?.takeIf { MovieboxPlayback.http(it) }
                        JSONObject()
                            .put("subjectId", id)
                            .put("title", title)
                            .put("subjectType", type)
                            .put("cover", JSONObject().put("url", poster.orEmpty()))
                    }
                    .distinctBy { it.getString("subjectId") }
                    .take(30)
            }
        } catch (_: Exception) {
            emptyList()
        }

    suspend fun resolve(
        subject: String,
        selectedSubject: String,
        selectedTitle: String?,
        selectedPath: String?,
        metadata: JSONObject,
        read: suspend (String) -> String?,
    ): String {
        if (!subject.matches(Regex("[0-9]{1,24}"))) return ""
        val declared = MovieboxPlayback.text(metadata, "subjectId")
        if (declared.isNotBlank() && declared != subject) return ""
        if (subject == selectedSubject)
            path(selectedPath, subject)?.let {
                return it
            }
        val now = clock()
        synchronized(paths) {
            paths[subject]
                ?.takeIf { now - it.first in 0 until 60_000 }
                ?.let {
                    return it.second
                }
        }
        // Native and saved display titles can differ by language. Search both, but
        // only the exact selected subject may supply a navigation path.
        val titles =
            (listOf("title", "originalTitle").map { MovieboxPlayback.text(metadata, it) } +
                    listOfNotNull(selectedTitle.takeIf { subject == selectedSubject }))
                .map { it.trim().take(200) }
                .filter { it.isNotBlank() }
                .distinct()
                .take(3)
        if (titles.isEmpty()) return ""
        val found =
            try {
                withTimeoutOrNull(budgetMs) {
                    for (title in titles) {
                        val url =
                            "https://moviebox.ph/web/searchResult?keyword=${URLEncoder.encode(title,"UTF-8")}"
                        val html =
                            try {
                                read(url)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        html
                            ?.let { catalogPath(it, subject) }
                            ?.let {
                                return@withTimeoutOrNull it
                            }
                    }
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return ""
        synchronized(paths) {
            if (paths.size >= 64) paths.remove(paths.keys.first())
            paths[subject] = (clock()) to found
        }
        return found
    }
}
