// LinkImporter.kt

package com.mochyy.mochymusic.importer

import com.music.innertube.YouTube
import com.music.innertube.models.Artist
import com.music.innertube.utils.completed
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import android.util.Base64
import com.mochyy.mochymusic.canvas.SpotifyCanvasProvider
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

enum class LinkSource(val label: String, val example: String) {
    SPOTIFY("Spotify", "https://open.spotify.com/playlist/…"),
    APPLE_MUSIC("Apple Music", "https://music.apple.com/us/playlist/…"),
    DEEZER("Deezer", "https://www.deezer.com/playlist/…"),
    YOUTUBE("YouTube Music", "https://music.youtube.com/playlist?list=…"),
    SOUNDCLOUD("SoundCloud", "https://soundcloud.com/…/sets/…"),
}

class LinkImportException(message: String) : Exception(message)

/** reads a public playlist or album from a share link without logging in, private playlists aren't reachable so those go through tunemymusic */
object LinkImporter {

    internal val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client by lazy {
        HttpClient(OkHttp) {
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000
                requestTimeoutMillis = 30_000
                socketTimeoutMillis = 30_000
            }
            expectSuccess = false
        }
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val SPOTIFY_PATHFINDER_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val SPOTIFY_CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"
    private const val SPOTIFY_KNOWN_PLAYLIST_HASH = "21ea11a6ac75a5f3e01fd365d29c18e0a4a8b7dc09f89bbb5d73910190c6acaf"
    private const val SPOTIFY_FALLBACK_CLIENT_VERSION = "1.3.13.1057.g8fe4b2a43d9d"
    private const val SPOTIFY_MAX_PAGES = 200
    private const val SPOTIFY_HASH_TTL_MS = 12 * 3_600_000L

    private val SPOTIFY_SP_T_REGEX = Regex("sp_t=([^;]+)")
    private val SPOTIFY_APP_CONFIG_REGEX = Regex("<script id=\"appServerConfig\" type=\"text/plain\">([^<]+)</script>")
    private val SPOTIFY_WEB_PLAYER_JS_REGEX = Regex("https://open\\.spotifycdn\\.com/cdn/build/web-player/[A-Za-z0-9._~-]+\\.js")
    private val SPOTIFY_QUERY_HASH_REGEX = Regex("[\"'](fetchPlaylist(?:Contents)?)[\"']\\s*,\\s*[\"']query[\"']\\s*,\\s*[\"']([0-9a-f]{64})[\"']")

    @Volatile private var spotifyClientVersion: String? = null
    @Volatile private var spotifyDeviceId: String? = null
    @Volatile private var spotifyCachedClientToken: String? = null
    @Volatile private var spotifyClientTokenFor: String? = null
    @Volatile private var spotifyClientTokenExp: Long = 0L
    @Volatile private var spotifyPlaylistHashes: Map<String, String> = emptyMap()
    @Volatile private var spotifyHashesFetchedAt: Long = 0L

    private val SPOTIFY_REGEX = Regex("(?:open\\.spotify\\.com/(?:intl-[a-zA-Z-]+/)?(?:embed/)?|spotify:)(playlist|album)[/:]([A-Za-z0-9]{22})")
    private val APPLE_REGEX = Regex("music\\.apple\\.com/[a-z]{2}/(playlist|album)/(?:[^/?#]+/)?(pl\\.[A-Za-z0-9-]+|\\d+)")
    private val DEEZER_REGEX = Regex("deezer\\.com/(?:[a-z]{2}/)?(playlist|album)/(\\d+)")
    private val YT_LIST_REGEX = Regex("[?&]list=([A-Za-z0-9_-]+)")
    private val YT_BROWSE_REGEX = Regex("music\\.youtube\\.com/(?:browse|playlist)/((?:VL|MPREb_)?[A-Za-z0-9_-]+)")
    private val SHORT_LINK_HOSTS = listOf("spotify.link", "spotify.app.link", "deezer.page.link", "link.deezer.com", "on.soundcloud.com")

    /** works out which service a pasted link belongs to, or null if it isn't one we read */
    fun detect(link: String): LinkSource? {
        val text = link.trim()
        return when {
            text.contains("spotify") -> LinkSource.SPOTIFY
            text.contains("music.apple.com") -> LinkSource.APPLE_MUSIC
            text.contains("deezer") -> LinkSource.DEEZER
            text.contains("soundcloud.com") -> LinkSource.SOUNDCLOUD
            text.contains("youtube.com") || text.contains("youtu.be") -> LinkSource.YOUTUBE
            else -> null
        }
    }

    suspend fun fetch(link: String): ParsedImport {
        val text = extractUrl(link.trim()) ?: throw LinkImportException("That doesn't look like a link.")
        val resolved = if (SHORT_LINK_HOSTS.any { text.contains(it) }) resolveShortLink(text) else text
        return when (detect(resolved) ?: detect(text)) {
            LinkSource.SPOTIFY -> fetchSpotify(resolved)
            LinkSource.APPLE_MUSIC -> fetchApple(resolved)
            LinkSource.DEEZER -> fetchDeezer(resolved)
            LinkSource.YOUTUBE -> fetchYouTube(resolved)
            LinkSource.SOUNDCLOUD -> SoundCloudLink.fetch(resolved)
            null -> throw LinkImportException("Paste a Spotify, Apple Music, Deezer, YouTube Music or SoundCloud link.")
        }
    }

    /** share sheets often paste "check out this playlist! https://…" — take just the url */
    private fun extractUrl(text: String): String? {
        if (text.startsWith("spotify:")) return text
        return Regex("https?://\\S+").find(text)?.value?.trimEnd('.', ',', ')', '"', '\'')
    }

    /** short links redirect to the real page; some go through an html page that holds the real url */
    private suspend fun resolveShortLink(url: String): String {
        val response = get(url)
        val finalUrl = response.call.request.url.toString()
        if (listOf(SPOTIFY_REGEX, DEEZER_REGEX, YT_LIST_REGEX).any { it.containsMatchIn(finalUrl) }) return finalUrl
        val body = runCatching { response.bodyAsText() }.getOrDefault("")
        SPOTIFY_REGEX.find(body)?.let { return "https://open.spotify.com/${it.groupValues[1]}/${it.groupValues[2]}" }
        DEEZER_REGEX.find(body)?.let { return "https://www.deezer.com/${it.groupValues[1]}/${it.groupValues[2]}" }
        return finalUrl
    }

    internal suspend fun get(url: String): HttpResponse = try {
        client.get(url) {
            header("User-Agent", USER_AGENT)
            header("Accept-Language", "en-US,en;q=0.9")
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        throw LinkImportException("Couldn't reach the server — check your connection.")
    }

    internal suspend fun getOk(url: String, what: String): String {
        val response = get(url)
        when (response.status.value) {
            in 200..299 -> return response.bodyAsText()
            404 -> throw LinkImportException("$what wasn't found. Is it public?")
            429 -> throw LinkImportException("$what is rate-limiting us. Try again in a minute.")
            else -> throw LinkImportException("$what answered with an error (${response.status.value}).")
        }
    }

    // spotify: the embed player page carries the first 100 tracks plus an anonymous session token;
    // playlists at or over 100 tracks paginate through the web player's pathfinder GraphQL endpoint

    private suspend fun fetchSpotify(url: String): ParsedImport {
        val match = SPOTIFY_REGEX.find(url)
            ?: throw LinkImportException("Paste a Spotify playlist or album link.")
        val (type, id) = match.destructured
        val embedHtml = getOk("https://open.spotify.com/embed/$type/$id", "Spotify")
        var parsed = parseSpotifyEmbed(embedHtml, type)

        val fullPageResponse = optional {
            client.get("https://open.spotify.com/$type/$id") {
                header("User-Agent", DESKTOP_USER_AGENT)
                header("Accept-Language", "en-US,en;q=0.9")
            }
        }
        val fullPageHtml = fullPageResponse
            ?.takeIf { it.status.value in 200..299 }
            ?.let { optional { it.bodyAsText() } }
        val spT = fullPageResponse?.headers?.getAll("Set-Cookie")
            ?.firstNotNullOfOrNull { SPOTIFY_SP_T_REGEX.find(it)?.groupValues?.get(1) }
        if (spT != null) spotifyDeviceId = spT

        val embedTracks = parsed.playlists.values.firstOrNull().orEmpty()
        if (type == "playlist" && embedTracks.size >= SPOTIFY_EMBED_LIMIT) {
            val (embedToken, embedClientId) = extractSpotifyEmbedSession(embedHtml)
            val fullTracks = optional {
                fetchSpotifyPlaylistViaPathfinder(
                    playlistId = id,
                    embedToken = embedToken,
                    embedClientId = embedClientId,
                    fullPageHtml = fullPageHtml,
                    deviceId = spT,
                )
            }
            if (!fullTracks.isNullOrEmpty() && fullTracks.size >= embedTracks.size) {
                val playlistName = parsed.playlists.keys.first()
                parsed = parsed.copy(
                    playlists = mapOf(playlistName to fullTracks),
                    warnings = emptyList(),
                )
            }
        }

        val named = parsed.playlistOrigins.values.firstOrNull()?.author
        val profile = optional { spotifyProfile(type, id, fullPageHtml) }
        val author = profile?.copy(name = named?.name ?: profile.name) ?: named
        return parsed.from(PlaylistOrigin(remoteId = id, remoteUrl = "https://open.spotify.com/$type/$id", author = author))
    }

    /** the owner's page is only linked from the full playlist page (an album links its artist), and their picture sits on that page */
    private suspend fun spotifyProfile(type: String, id: String, preloadedPage: String? = null): PlaylistAuthor? {
        val page = preloadedPage ?: getOk("https://open.spotify.com/$type/$id", "Spotify")
        val profileUrl = metaContent(page, if (type == "album") "music:musician" else "music:creator") ?: return null
        val profile = getOk(profileUrl, "Spotify")
        val name = metaContent(profile, "og:title") ?: return null
        return PlaylistAuthor(name = name, avatarUrl = metaContent(profile, "og:image"), profileUrl = profileUrl)
    }

    private fun extractSpotifyEmbedSession(html: String): Pair<String?, String?> {
        val data = Regex("<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: return null to null
        val settings = runCatching { json.parseToJsonElement(data) }.getOrNull()
            ?.path("props", "pageProps", "state", "settings").obj() ?: return null to null
        val token = settings.path("session").obj()?.string("accessToken")
        val clientId = settings.string("clientId")
        return token to clientId
    }

    private fun extractSpotifyClientVersion(html: String?): String? {
        val raw = html?.let { SPOTIFY_APP_CONFIG_REGEX.find(it)?.groupValues?.get(1) } ?: return null
        return runCatching {
            val decoded = String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
            json.parseToJsonElement(decoded).obj()?.string("clientVersion")
        }.getOrNull()
    }

    private suspend fun spotifyPlaylistHashes(pageHtml: String?, forceRefresh: Boolean = false): Map<String, String> {
        val now = System.currentTimeMillis()
        val cached = spotifyPlaylistHashes
        if (!forceRefresh && cached.isNotEmpty() && now - spotifyHashesFetchedAt < SPOTIFY_HASH_TTL_MS) {
            return cached
        }
        val html = pageHtml ?: optional {
            client.get("https://open.spotify.com/") {
                header("User-Agent", DESKTOP_USER_AGENT)
            }.takeIf { it.status.value in 200..299 }?.bodyAsText()
        }
        val found = LinkedHashMap<String, String>()
        if (html != null) {
            val scripts = SPOTIFY_WEB_PLAYER_JS_REGEX.findAll(html).map { it.value }.distinct().take(6)
            for (scriptUrl in scripts) {
                val js = optional {
                    client.get(scriptUrl) {
                        header("User-Agent", DESKTOP_USER_AGENT)
                    }.takeIf { it.status.value in 200..299 }?.bodyAsText()
                } ?: continue
                SPOTIFY_QUERY_HASH_REGEX.findAll(js).forEach { m ->
                    found[m.groupValues[1]] = m.groupValues[2]
                }
                if ("fetchPlaylistContents" in found && "fetchPlaylist" in found) break
            }
        }
        if (found.isNotEmpty()) {
            spotifyPlaylistHashes = found
            spotifyHashesFetchedAt = now
            return found
        }
        return mapOf(
            "fetchPlaylistContents" to SPOTIFY_KNOWN_PLAYLIST_HASH,
            "fetchPlaylist" to SPOTIFY_KNOWN_PLAYLIST_HASH,
        )
    }

    private suspend fun spotifyClientToken(clientId: String, clientVersion: String, deviceId: String?): String? {
        val now = System.currentTimeMillis()
        val cached = spotifyCachedClientToken
        if (cached != null && spotifyClientTokenFor == clientId && now < spotifyClientTokenExp - 30_000L) {
            return cached
        }
        val payload = buildJsonObject {
            putJsonObject("client_data") {
                put("client_version", clientVersion)
                put("client_id", clientId)
                putJsonObject("js_sdk_data") {
                    put("device_brand", "unknown")
                    put("device_model", "unknown")
                    put("os", "windows")
                    put("os_version", "NT 10.0")
                    put("device_id", deviceId ?: spotifyDeviceId ?: UUID.randomUUID().toString())
                    put("device_type", "computer")
                }
            }
        }.toString()
        val response = client.post(SPOTIFY_CLIENT_TOKEN_URL) {
            header("Accept", "application/json")
            header("User-Agent", DESKTOP_USER_AGENT)
            setBody(TextContent(payload, ContentType.Application.Json))
        }
        if (response.status.value !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(response.bodyAsText()).obj() }.getOrNull() ?: return null
        val granted = root["granted_token"].obj() ?: return null
        val token = granted.string("token") ?: return null
        val ttlSec = granted.long("expires_after_seconds") ?: 3600L
        spotifyCachedClientToken = token
        spotifyClientTokenFor = clientId
        spotifyClientTokenExp = now + ttlSec * 1000L
        return token
    }

    private suspend fun fetchSpotifyPlaylistViaPathfinder(
        playlistId: String,
        embedToken: String?,
        embedClientId: String?,
        fullPageHtml: String?,
        deviceId: String?,
    ): List<ImportedTrack>? {
        val version = extractSpotifyClientVersion(fullPageHtml)?.also { spotifyClientVersion = it }
            ?: spotifyClientVersion
            ?: SPOTIFY_FALLBACK_CLIENT_VERSION

        val candidates = buildList {
            SpotifyCanvasProvider.currentAccessToken()?.let { (signedInToken, signedInClientId) ->
                add(signedInToken to (signedInClientId ?: embedClientId))
            }
            if (!embedToken.isNullOrBlank()) {
                add(embedToken to embedClientId)
            }
        }.distinctBy { it.first }
        if (candidates.isEmpty()) return null

        var hashes = spotifyPlaylistHashes(fullPageHtml, forceRefresh = false)
        var refreshedHashes = false
        val uri = "spotify:playlist:$playlistId"

        for ((token, clientId) in candidates) {
            val clientToken = clientId?.let { optional { spotifyClientToken(it, version, deviceId) } }
            for (operation in listOf("fetchPlaylistContents", "fetchPlaylist")) {
                val tracks = mutableListOf<ImportedTrack>()
                var previousItems: JsonArray? = null
                var offset = 0
                var pages = 0
                var completed = false

                while (pages++ < SPOTIFY_MAX_PAGES) {
                    val hash = hashes[operation] ?: SPOTIFY_KNOWN_PLAYLIST_HASH
                    val body = buildJsonObject {
                        putJsonObject("variables") {
                            put("uri", uri)
                            put("offset", offset)
                            put("limit", SPOTIFY_EMBED_LIMIT)
                            put("includeEpisodeContentRatingsV2", false)
                            if (operation == "fetchPlaylist") put("enableWatchFeedEntrypoint", false)
                        }
                        put("operationName", operation)
                        putJsonObject("extensions") {
                            putJsonObject("persistedQuery") {
                                put("version", 1)
                                put("sha256Hash", hash)
                            }
                        }
                    }.toString()

                    var pageJson: JsonObject? = null
                    var retryHash = false
                    for (attempt in 0 until 3) {
                        val response = client.post(SPOTIFY_PATHFINDER_URL) {
                            header("Authorization", "Bearer $token")
                            header("Accept", "application/json")
                            header("Origin", "https://open.spotify.com")
                            header("Referer", "https://open.spotify.com/")
                            header("User-Agent", DESKTOP_USER_AGENT)
                            header("app-platform", "WebPlayer")
                            header("spotify-app-version", version)
                            if (clientToken != null) header("client-token", clientToken)
                            setBody(TextContent(body, ContentType.Application.Json))
                        }
                        val status = response.status.value
                        if (status in 200..299) {
                            val raw = response.bodyAsText()
                            val parsed = runCatching { json.parseToJsonElement(raw).obj() }.getOrNull()
                            if (parsed?.get("data").obj() != null) {
                                pageJson = parsed
                                break
                            }
                            if (!refreshedHashes && raw.contains("PersistedQueryNotFound", ignoreCase = true)) {
                                hashes = spotifyPlaylistHashes(null, forceRefresh = true)
                                refreshedHashes = true
                                retryHash = true
                            }
                            break
                        }
                        if (status == 429 || status == 502 || status == 503) {
                            val waitSec = (response.headers["Retry-After"]?.trim()?.toLongOrNull() ?: (1L shl attempt)).coerceIn(1, 10)
                            delay(waitSec * 1000L)
                            continue
                        }
                        break
                    }
                    if (retryHash) {
                        pages--
                        continue
                    }
                    val content = pageJson?.path("data", "playlistV2", "content").obj() ?: break
                    val items = content["items"] as? JsonArray ?: break
                    val totalCount = content.long("totalCount")?.toInt()
                    if (items.isEmpty() || items == previousItems) {
                        completed = tracks.isNotEmpty()
                        break
                    }
                    tracks += parseSpotifyPathfinderItems(items)
                    previousItems = items
                    offset += items.size
                    if (totalCount != null && offset >= totalCount) {
                        completed = true
                        break
                    }
                }
                if (completed && tracks.isNotEmpty()) return tracks
            }
        }
        return null
    }

    private fun parseSpotifyPathfinderItems(items: JsonArray): List<ImportedTrack> = items.flatMap { item ->
        val found = mutableListOf<ImportedTrack>()
        collectSpotifyTracks(item, null, found)
        val addedAt = dateMs(item.path("addedAt").obj()?.string("isoString"))
        if (addedAt == null) found else found.map { it.copy(addedAtMs = addedAt) }
    }

    private fun collectSpotifyTracks(element: JsonElement, parentUri: String?, out: MutableList<ImportedTrack>) {
        when (element) {
            is JsonArray -> element.forEach { collectSpotifyTracks(it, null, out) }
            is JsonObject -> {
                val uri = element.string("uri") ?: parentUri
                val name = element.string("name")
                val isTrack = element.string("__typename") == "Track" || uri?.startsWith("spotify:track:") == true
                if (isTrack && name != null) {
                    out += ImportedTrack(
                        title = name,
                        artist = element.path("artists", "items").array()
                            .mapNotNull { it.path("profile")?.obj()?.string("name") ?: it.obj()?.string("name") }
                            .joinToString(", "),
                        album = element.path("albumOfTrack").obj()?.string("name"),
                        durationMs = (element.path("trackDuration") ?: element.path("duration"))?.obj()?.long("totalMilliseconds"),
                        sourceId = uri?.takeIf { it.startsWith("spotify:track:") },
                    )
                    return
                }
                element.forEach { (key, value) ->
                    val childUri = if (key == "data") element.string("_uri") else null
                    collectSpotifyTracks(value, childUri, out)
                }
            }
            else -> Unit
        }
    }

    internal fun parseSpotifyEmbed(html: String, type: String): ParsedImport {
        val data = Regex("<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
            ?: throw LinkImportException("Spotify changed its page — use TuneMyMusic for now.")
        val entity = json.parseToJsonElement(data)
            .path("props", "pageProps", "state", "data", "entity") as? JsonObject
            ?: throw LinkImportException("That Spotify $type is private or doesn't exist.")

        val name = entity.string("name") ?: entity.string("title") ?: "Spotify $type"
        val albumName = if (type == "album") name else null
        val tracks = (entity["trackList"] as? JsonArray).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val title = obj.string("title") ?: return@mapNotNull null
            ImportedTrack(
                title = title,
                artist = obj.string("subtitle").orEmpty().replace(' ', ' '),
                album = albumName,
                durationMs = obj.long("duration"),
                sourceId = obj.string("uri")?.takeIf { it.startsWith("spotify:track:") },
            )
        }
        if (tracks.isEmpty()) throw LinkImportException("That Spotify $type has no songs we can read.")

        val warnings = buildList {
            if (type == "playlist" && tracks.size >= SPOTIFY_EMBED_LIMIT) {
                add("Spotify only shared the first $SPOTIFY_EMBED_LIMIT songs of this playlist through the link. For the whole playlist, sign in to Spotify or use the TuneMyMusic CSV option.")
            }
        }
        val cover = (entity.path("coverArt", "sources") as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .maxByOrNull { it.long("width") ?: 0 }
            ?.string("url")
        // the embed names the owner (an album's artist) but has no link to them, fetchSpotify adds that
        val owner = entity.string("subtitle")?.replace(' ', ' ')
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(name to tracks),
            warnings = warnings,
            provider = ImportSource.SPOTIFY,
            playlistCovers = coverFor(name, cover),
            playlistOrigins = authorFor(name, owner?.let { PlaylistAuthor(it) }),
        )
    }

    internal const val SPOTIFY_EMBED_LIMIT = 100

    // apple music: the web page embeds its own data as serialized-server-data

    private suspend fun fetchApple(url: String): ParsedImport {
        val match = APPLE_REGEX.find(url)
            ?: throw LinkImportException("Paste an Apple Music playlist or album link.")
        val type = match.groupValues[1]
        val page = url.substringBefore('#')
        val parsed = parseApplePage(getOk(page, "Apple Music"), type)
        val named = parsed.playlistOrigins.values.firstOrNull()?.author
        val author = named?.copy(avatarUrl = named.profileUrl?.let { optional { appleAvatar(it) } })
        return parsed.from(PlaylistOrigin(remoteId = match.groupValues[2], remoteUrl = page, author = author))
    }

    /** the curator's or artist's share picture is a wide 1200x630 card, and apple's image server cuts any size from it */
    private suspend fun appleAvatar(profileUrl: String): String? =
        metaContent(getOk(profileUrl, "Apple Music"), "og:image")
            ?.replace(Regex("/\\d+x\\d+[a-z]*\\.(?:png|jpe?g|webp)$"), "/300x300cc.jpg")

    internal fun parseApplePage(html: String, type: String): ParsedImport {
        val data = Regex("<script[^>]*id=\"serialized-server-data\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
            ?: throw LinkImportException("Apple Music changed its page — use TuneMyMusic for now.")
        val root = json.parseToJsonElement(data)
        val page = (root.path("data") as? JsonArray)?.firstOrNull()?.path("data")
            ?: (root as? JsonArray)?.firstOrNull()?.path("data")
            ?: throw LinkImportException("That Apple Music $type is private or doesn't exist.")
        val sections = (page.path("sections") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

        val header = sections.firstOrNull { it.string("itemKind") == "containerDetailHeaderLockup" }
            ?.let { (it["items"] as? JsonArray)?.firstOrNull() as? JsonObject }
        val name = header?.string("title") ?: "Apple Music $type"
        // a playlist's curator or an album's artist, linked to their page
        val ownerLink = (header?.get("subtitleLinks") as? JsonArray)?.firstOrNull().obj()
        val owner = ownerLink?.string("title")?.let { title ->
            PlaylistAuthor(name = title, profileUrl = ownerLink.path("segue", "destination", "contentDescriptor").obj()?.string("url"))
        }
        val albumArtist = owner?.name
        val declaredCount = header?.long("trackCount")?.toInt()

        val tracks = sections.filter { it.string("itemKind") == "trackLockup" }
            .flatMap { (it["items"] as? JsonArray).orEmpty() }
            .mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val title = obj.string("title") ?: return@mapNotNull null
                val artists = (obj["subtitleLinks"] as? JsonArray).orEmpty()
                    .mapNotNull { (it.path("title") as? JsonPrimitive)?.contentOrNull }
                ImportedTrack(
                    title = title,
                    artist = obj.string("artistName") ?: artists.joinToString(", ").ifEmpty { albumArtist.orEmpty() },
                    album = if (type == "album") name
                    else (obj["tertiaryLinks"] as? JsonArray)?.firstOrNull()?.let { (it.path("title") as? JsonPrimitive)?.contentOrNull },
                    durationMs = obj.long("duration"),
                )
            }
        if (tracks.isEmpty()) throw LinkImportException("That Apple Music $type has no songs we can read.")

        val warnings = buildList {
            if (declaredCount != null && declaredCount > tracks.size) {
                add("Apple Music's page only listed ${tracks.size} of $declaredCount songs. For the whole playlist, use the TuneMyMusic CSV option.")
            }
        }
        // a template: {w}x{h}, and {c}/{f} for crop and format
        val cover = (header?.path("artwork", "dictionary", "url") as? JsonPrimitive)?.contentOrNull
            ?.replace("{w}", "600")?.replace("{h}", "600")?.replace("{c}", "bb")?.replace("{f}", "jpg")
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(name to tracks),
            warnings = warnings,
            provider = ImportSource.APPLE_MUSIC,
            playlistCovers = coverFor(name, cover),
            playlistOrigins = authorFor(name, owner),
        )
    }

    // deezer: public api, no key needed

    private suspend fun fetchDeezer(url: String): ParsedImport {
        val match = DEEZER_REGEX.find(url)
            ?: throw LinkImportException("Paste a Deezer playlist or album link.")
        val (type, id) = match.destructured
        val info = deezerJson("https://api.deezer.com/$type/$id")
        val name = info.string("title") ?: "Deezer $type"
        val albumName = if (type == "album") name else null

        val tracks = mutableListOf<ImportedTrack>()
        var next: String? = "https://api.deezer.com/$type/$id/tracks?limit=100"
        var pages = 0
        while (next != null && pages < 100) {
            val page = deezerJson(next)
            (page["data"] as? JsonArray).orEmpty().forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                val title = obj.string("title") ?: return@forEach
                tracks += ImportedTrack(
                    title = title,
                    artist = obj["artist"]?.let { (it.path("name") as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                    album = albumName ?: obj["album"]?.let { (it.path("title") as? JsonPrimitive)?.contentOrNull },
                    durationMs = obj.long("duration")?.times(1000),
                )
            }
            next = page.string("next")?.takeIf { it.startsWith("https://api.deezer.com/") }
            pages++
        }
        if (tracks.isEmpty()) throw LinkImportException("That Deezer $type has no songs we can read.")
        val cover = info.string("picture_xl") ?: info.string("cover_xl")
        val author = optional { deezerAuthor(type, info) }
        return ParsedImport(likedSongs = emptyList(), playlists = mapOf(name to tracks), provider = ImportSource.DEEZER, playlistCovers = coverFor(name, cover))
            .from(PlaylistOrigin(remoteId = id, remoteUrl = "https://www.deezer.com/$type/$id", author = author))
    }

    /** an album carries its artist whole; a playlist only names its creator, whose picture is on their own profile */
    private suspend fun deezerAuthor(type: String, info: JsonObject): PlaylistAuthor? {
        if (type == "album") {
            val artist = info["artist"].obj() ?: return null
            val name = artist.string("name") ?: return null
            return PlaylistAuthor(name, artist.string("picture_medium"), artist.idString("id")?.let { "https://www.deezer.com/artist/$it" })
        }
        val creator = info["creator"].obj() ?: return null
        val name = creator.string("name") ?: return null
        val id = creator.idString("id")
        val avatar = id?.let { optional { deezerJson("https://api.deezer.com/user/$it").string("picture_medium") } }
        return PlaylistAuthor(name, avatar, id?.let { "https://www.deezer.com/profile/$it" })
    }

    private suspend fun deezerJson(url: String): JsonObject {
        val obj = json.parseToJsonElement(getOk(url, "Deezer")) as? JsonObject
            ?: throw LinkImportException("Deezer sent something we couldn't read.")
        obj["error"]?.let { error ->
            val message = (error.path("message") as? JsonPrimitive)?.contentOrNull
            throw LinkImportException(if (message?.contains("no data", true) == true) "That Deezer playlist is private or doesn't exist." else "Deezer: ${message ?: "unknown error"}")
        }
        return obj
    }

    // youtube / youtube music: our own client, ids are exact so nothing needs matching

    private suspend fun fetchYouTube(url: String): ParsedImport {
        val browseId = YT_BROWSE_REGEX.find(url)?.groupValues?.get(1)
        val listId = YT_LIST_REGEX.find(url)?.groupValues?.get(1)
        return when {
            browseId != null && browseId.startsWith("MPREb_") -> fetchYouTubeAlbum(browseId)
            listId != null -> fetchYouTubePlaylist(listId)
            browseId != null -> fetchYouTubePlaylist(browseId.removePrefix("VL"))
            else -> throw LinkImportException("Paste a YouTube playlist or album link.")
        }
    }

    suspend fun fetchYouTubePlaylist(playlistId: String): ParsedImport {
        if (playlistId.startsWith("RD")) throw LinkImportException("That's a YouTube mix, which changes every time — save it as a playlist first.")
        val page = YouTube.playlist(playlistId).completed().getOrElse {
            throw LinkImportException("Couldn't open that YouTube playlist. Is it public or unlisted?")
        }
        val tracks = page.songs.map { it.toImportedTrack() }
        if (tracks.isEmpty()) throw LinkImportException("That YouTube playlist is empty.")
        val author = page.playlist.author?.let { youTubeAuthor(it) }
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(page.playlist.title to tracks),
            provider = ImportSource.YOUTUBE_MUSIC,
            playlistCovers = coverFor(page.playlist.title, page.playlist.thumbnail),
        ).from(PlaylistOrigin(remoteId = playlistId, remoteUrl = "https://music.youtube.com/playlist?list=$playlistId", author = author))
    }

    private suspend fun fetchYouTubeAlbum(browseId: String): ParsedImport {
        val page = YouTube.album(browseId).getOrElse {
            throw LinkImportException("Couldn't open that YouTube Music album.")
        }
        val tracks = page.songs.map { it.toImportedTrack() }
        if (tracks.isEmpty()) throw LinkImportException("That album has no songs.")
        val author = page.album.artists?.firstOrNull()?.let { youTubeAuthor(it) }
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(page.album.title to tracks),
            provider = ImportSource.YOUTUBE_MUSIC,
            playlistCovers = coverFor(page.album.title, page.album.thumbnail),
        ).from(PlaylistOrigin(remoteId = browseId, remoteUrl = "https://music.youtube.com/browse/$browseId", author = author))
    }

    /** the channel's picture comes from its own page; youtube's own lists have no channel id, so just a name */
    private suspend fun youTubeAuthor(channel: Artist): PlaylistAuthor {
        val id = channel.id
        val avatar = id?.let { optional { YouTube.artist(it).getOrNull()?.artist?.thumbnail } }
        return PlaylistAuthor(channel.name, avatar, id?.let { "https://music.youtube.com/channel/$it" })
    }

    private fun coverFor(name: String, cover: String?): Map<String, String> =
        if (cover.isNullOrBlank()) emptyMap() else mapOf(name to cover)

    /** a parser only knows who made the playlist, the fetch around it adds where it lives */
    private fun authorFor(name: String, author: PlaylistAuthor?): Map<String, PlaylistOrigin> =
        if (author == null) emptyMap() else mapOf(name to PlaylistOrigin(author = author))

    /** one meta tag's content from a page's head, by its name or property */
    private fun metaContent(html: String, key: String): String? =
        Regex("<meta[^>]+(?:name|property)=\"${Regex.escape(key)}\"[^>]+content=\"([^\"]+)\"")
            .find(html)?.groupValues?.get(1)?.let(::decodeEntities)?.takeIf { it.isNotBlank() }

    private fun decodeEntities(text: String): String = text
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    /** extras like who made a playlist are worth one try, never worth failing the import over */
    private suspend fun <T> optional(block: suspend () -> T?): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** a link reads one playlist, so origin is where that one lives */
    private fun ParsedImport.from(origin: PlaylistOrigin) = copy(playlistOrigins = playlists.keys.associateWith { origin })
}
