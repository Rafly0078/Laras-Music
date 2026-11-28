// LyricsHelper.kt

package com.mochyy.mochymusic.lyrics

import android.content.Context
import android.util.LruCache
import com.mochyy.mochymusic.constants.LyricsOrderOverrideKey
import com.mochyy.mochymusic.constants.LyricsProviderOrderKey
import com.mochyy.mochymusic.constants.PreferredLyricsProvider
import com.mochyy.mochymusic.constants.PreferredLyricsProviderKey
import com.mochyy.mochymusic.db.entities.LyricsEntity.Companion.LYRICS_NOT_FOUND
import com.mochyy.mochymusic.extensions.toEnum
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.utils.NetworkConnectivityObserver
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.utils.reportException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

class LyricsHelper
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val networkConnectivity: NetworkConnectivityObserver,
) {

    private suspend fun resolveLyricsProviders(): List<LyricsProvider> {
        val preferences = context.dataStore.data.first()
        val preferred = preferences[PreferredLyricsProviderKey].toEnum(PreferredLyricsProvider.BETTER_LYRICS)
        return LyricsProviderRegistry.effectiveProviderOrder(preferences[LyricsProviderOrderKey].orEmpty(), preferred)
            .mapNotNull { LyricsProviderRegistry.getProviderByName(it) }
    }

    // the app behaviour switch that lets the saved provider order beat the feature count
    private suspend fun isOrderOverridden(): Boolean =
        context.dataStore.data.first()[LyricsOrderOverrideKey] ?: false

    private val cache = LruCache<String, List<LyricsResult>>(MAX_CACHE_SIZE)
    private val bestCache = LruCache<String, LyricsWithProvider>(MAX_CACHE_SIZE)
    private var currentLyricsJob: Job? = null

    /**
     * Picks the best lyrics for [mediaMetadata] out of the enabled providers, in preference order.
     *
     * Providers are tried in order and each result is *graded* rather than taken on faith. The old
     * acceptance test was `contains("<") && contains(">") && contains(":")`, which is true of any
     * LRC file with an emoticon in it, and which said nothing at all about what language came
     * back — so a Chinese translation of an English song scored the same as the real thing and won
     * on provider order alone. Grading compares three things, in this order of importance:
     *
     *  1. **Original script.** Decided from evidence about the song; see [pickBestCandidate].
     *  2. **Timed at all.** Line or word timing beats plain text.
     *  3. **Tier & features.** Apple Music (BetterLyrics) first, then YouLyPlus, then remaining
     *     fallbacks ranked by duet, word timing and backing vocals.
     *  4. **Provider order.** Only breaks ties, unless the user turned on the order override.
     *
     * All enabled providers are queried, since the script comparison needs the full candidate set.
     */
    /**
     * @param forceRefresh skip the in-memory result cache and re-query every provider. Required by
     *   "refetch lyrics": that path deletes the stored row and asks again, and without this it
     *   would be handed back the very result it was trying to discard.
     */
    suspend fun getLyrics(
        mediaMetadata: MediaMetadata,
        forceRefresh: Boolean = false,
    ): LyricsWithProvider {
        if (forceRefresh) {
            bestCache.remove(mediaMetadata.id)
        } else {
            bestCache.get(mediaMetadata.id)?.let { return it }
        }

        // An imported file's own lyrics, from its tags: they're the file's, and they're there
        // offline. Read before anything goes online, so offline mode still has them.
        // Off the caller's thread: the player asks from the main one, and this reads the file.
        mediaMetadata.localUri?.let { uri ->
            withContext(Dispatchers.IO) { readEmbeddedLyrics(context, android.net.Uri.parse(uri)) }?.let { lyrics ->
                return LyricsWithProvider(lyrics, EmbeddedLyrics.Provider).also { bestCache.put(mediaMetadata.id, it) }
            }
        }

        // offline mode counts as no network: lyrics already saved for the song still show
        val isNetworkAvailable = !com.mochyy.mochymusic.utils.OfflineMode.isOn && try {
            networkConnectivity.isCurrentlyConnected()
        } catch (e: Exception) {

            true
        }

        if (!isNetworkAvailable) {
            // not "not found": nothing was asked, and saying so would be saved as the answer
            return LyricsWithProvider(LYRICS_NOT_FOUND, NoConnectionProvider)
        }

        val providers = resolveLyricsProviders()
        val orderFirst = isOrderOverridden()
        // YouTube's auto captions only count when nothing else has lyrics (see [eligible]), so
        // they're only asked for then: asked every time, they cost every song YouTube requests
        // whose answer was nearly always thrown away.
        val (lastResort, regular) = providers.withIndex()
            .partition { it.value.name == YouTubeCaptionsLyricsProvider.name }

        var candidates: List<ProviderCandidate> = emptyList()
        var best: ProviderCandidate? = null

        if (!orderFirst) {
            // Default fast path: try Apple Music (BetterLyrics) + YouLyPlus (and any enabled user
            // module) in parallel first so we don't wait on a dozen fallback providers unless needed.
            val (primaryTier, fallbackTier) = regular.partition { (_, provider) ->
                provider.name == BetterLyricsProvider.name ||
                    provider.name == YouLyPlusLyricsProvider.name ||
                    provider is ModuleLyricsProvider
            }
            if (primaryTier.isNotEmpty()) {
                val primaryPick = resolvePrimaryTier(mediaMetadata, primaryTier)
                if (primaryPick.accepted != null) {
                    val result = LyricsWithProvider(primaryPick.accepted.lyrics, primaryPick.accepted.providerName)
                    bestCache.put(mediaMetadata.id, result)
                    return result
                }
                candidates = primaryPick.collected
            }
            if (fallbackTier.isNotEmpty()) {
                candidates = candidates + fetchIndexed(mediaMetadata, fallbackTier)
            }
        } else {
            candidates = fetchIndexed(mediaMetadata, regular)
        }

        // picking parses every candidate's lyrics, so it runs off the main thread the player calls from
        best = withContext(Dispatchers.Default) {
            pickBestCandidate(mediaMetadata, candidates, providers.size, orderFirst)
        }
        if (best == null && lastResort.isNotEmpty()) {
            candidates = candidates + fetchIndexed(mediaMetadata, lastResort)
            best = withContext(Dispatchers.Default) {
                pickBestCandidate(mediaMetadata, candidates, providers.size, orderFirst)
            }
        }
        if (best == null) return LyricsWithProvider(LYRICS_NOT_FOUND, "Unknown")
        val result = LyricsWithProvider(best.lyrics, best.providerName)
        bestCache.put(mediaMetadata.id, result)
        return result
    }

    private data class PrimaryTierResult(
        val accepted: ProviderCandidate?,
        val collected: List<ProviderCandidate>,
    )

    /**
     * Queries Apple Music (BetterLyrics) and YouLyPlus concurrently. If Apple Music succeeds with
     * valid timed lyrics in a compatible script, accepts it immediately without waiting for
     * YouLyPlus or slower fallbacks; otherwise inspects YouLyPlus before falling back further.
     */
    private suspend fun resolvePrimaryTier(
        mediaMetadata: MediaMetadata,
        primaryTier: List<IndexedValue<LyricsProvider>>,
    ): PrimaryTierResult = coroutineScope {
        val deferreds = primaryTier.map { (order, provider) ->
            provider.name to async(Dispatchers.Default) { fetchCandidate(mediaMetadata, provider, order) }
        }
        val collected = mutableListOf<ProviderCandidate>()
        // Prioritize Apple Music (BetterLyrics), then YouLyPlus, then any active user module.
        val priorityNames = listOf(BetterLyricsProvider.name, YouLyPlusLyricsProvider.name)
        val orderedDeferreds = deferreds.sortedBy { (name, _) ->
            val idx = priorityNames.indexOf(name)
            if (idx >= 0) idx else priorityNames.size
        }
        for ((_, deferred) in orderedDeferreds) {
            val candidate = deferred.await() ?: continue
            collected += candidate
            if (isAcceptableFastPrimary(mediaMetadata, candidate)) {
                deferreds.forEach { (_, d) -> if (!d.isCompleted) d.cancel() }
                return@coroutineScope PrimaryTierResult(accepted = candidate, collected = collected)
            }
        }
        PrimaryTierResult(accepted = null, collected = collected)
    }

    /**
     * One provider's answer for [mediaMetadata], graded. Used by the source picker so it can show
     * which providers actually have lyrics for this song before the user picks one.
     */
    data class ProviderCandidate(
        val providerName: String,
        val lyrics: String,
        val order: Int,
        val sync: LyricsUtils.SyncKind,
        val script: LyricsUtils.Script,
        /** For Latin-script lyrics, the language when it can be told; see [LyricsUtils.latinLanguage]. */
        val language: String? = null,
        // real left/right voices, worked out once off the main thread since the source picker reads it while composing
        val hasDuet: Boolean = false,
        // backing vocals the lyrics page draws under the lead line
        val hasBackground: Boolean = false,
    )

    /**
     * Asks every enabled provider at once. They used to be asked one after another, so a song
     * waited on the sum of eight network round trips (each with its own timeouts) before anything
     * was shown, and switching source felt like nothing happened.
     */
    suspend fun fetchCandidates(
        mediaMetadata: MediaMetadata,
        providers: List<LyricsProvider>? = null,
    ): List<ProviderCandidate> =
        fetchIndexed(mediaMetadata, (providers ?: resolveLyricsProviders()).withIndex().toList())

    /**
     * [providers] asked at once, each keeping its place in the full order. Graded on a background
     * thread: grading parses every answer, and the player asks from the main thread.
     */
    private suspend fun fetchIndexed(
        mediaMetadata: MediaMetadata,
        providers: List<IndexedValue<LyricsProvider>>,
    ): List<ProviderCandidate> = coroutineScope {
        providers.map { (order, provider) ->
            async(Dispatchers.Default) { fetchCandidate(mediaMetadata, provider, order) }
        }.awaitAll().filterNotNull()
    }

    /** The enabled providers, in the user's preferred order. */
    suspend fun orderedProviders(): List<LyricsProvider> = resolveLyricsProviders()

    fun isProviderEnabled(provider: LyricsProvider): Boolean = provider.isEnabled(context)

    /** Asks one provider. Null when it is switched off, has nothing, fails or times out. */
    suspend fun fetchCandidate(
        mediaMetadata: MediaMetadata,
        provider: LyricsProvider,
        order: Int,
    ): ProviderCandidate? {
        if (!provider.isEnabled(context) || com.mochyy.mochymusic.utils.OfflineMode.isOn) return null
        val lyrics = try {
            withTimeoutOrNull(ProviderTimeoutMs) {
                provider.getLyrics(
                    mediaMetadata.id,
                    mediaMetadata.title,
                    mediaMetadata.artists.joinToString { it.name },
                    mediaMetadata.duration,
                    mediaMetadata.album?.title,
                ).onFailure { reportException(it) }.getOrNull()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportException(e)
            null
        }
        if (lyrics.isNullOrBlank() || lyrics == LYRICS_NOT_FOUND) return null
        return ProviderCandidate(
            providerName = provider.name,
            lyrics = lyrics,
            order = order,
            sync = LyricsUtils.syncKind(lyrics),
            script = LyricsUtils.lyricsScript(lyrics),
            language = LyricsUtils.latinLanguage(lyrics),
            hasDuet = LyricsUtils.hasDistinctVoices(lyrics),
            hasBackground = LyricsUtils.hasBackgroundVocals(lyrics),
        ).takeIf { it.sync != LyricsUtils.SyncKind.NONE }
    }

    /** Remembers a source the user picked by hand, so the next lookup returns it. */
    fun rememberChoice(mediaId: String, choice: LyricsWithProvider) {
        bestCache.put(mediaId, choice)
    }

    /**
     * Picks the lyrics most likely to be the song as sung.
     *
     * Language comes first, and it is decided from evidence about the SONG rather than from the
     * candidates alone:
     *
     *  1. A non-Latin title, artist or album ("夜に駆ける", "아이유") says what script the song is in.
     *  2. Otherwise, YouTube's own lyrics or captions for this exact video, when they are in a
     *     non-Latin script. They come from the video itself, not from a title search, so they
     *     cannot be a different song or a translation fetched by mistake.
     *  3. Otherwise, the language most sources agree on - by language, not just script, so an
     *     Indonesian song's English translation counts against it. When most of the lyrics found
     *     are in one language, the one or two in another lose to all of them, however well timed:
     *     a translation or a different song is wrong however finely it is synced.
     *  4. Otherwise (no clear majority) the old rule, narrowed: a non-Latin result beats a Latin
     *     one (the Latin one being a translation or romanisation) only when it is Japanese or
     *     Korean, or when two providers agree on it. A lone Chinese result for a song with a Latin
     *     title is far more often a mismatched search hit than the original, and it used to win
     *     outright, which is how English and Indonesian songs ended up showing Chinese lyrics.
     *
     * Then, among lyrics in the right language, timed beats plain, then the most features
     * ([featureScore]), then provider order. With [orderFirst] the provider order comes before
     * the features, so the user's sort decides, but never over the language or the timing.
     *
     * Not every source gets a say, though: the Chinese services and YouTube's auto captions only
     * do when the better sources have nothing - see [eligible]. Null when nothing is left to pick
     * from.
     */
    suspend fun getAllLyrics(
        mediaId: String,
        songTitle: String,
        songArtists: String,
        duration: Int,
        album: String? = null,
        callback: (LyricsResult) -> Unit,
    ) {
        currentLyricsJob?.cancel()

        val cacheKey = "$songArtists-$songTitle".replace(" ", "")
        cache.get(cacheKey)?.let { results ->
            results.forEach {
                callback(it)
            }
            return
        }

        // offline mode counts as no network: lyrics already saved for the song still show
        val isNetworkAvailable = !com.mochyy.mochymusic.utils.OfflineMode.isOn && try {
            networkConnectivity.isCurrentlyConnected()
        } catch (e: Exception) {

            true
        }

        if (!isNetworkAvailable) {

            return
        }

        val allResult = mutableListOf<LyricsResult>()
        val providers = resolveLyricsProviders()
        currentLyricsJob = CoroutineScope(SupervisorJob()).launch {
            providers.forEach { provider ->
                if (provider.isEnabled(context)) {
                    try {
                        provider.getAllLyrics(mediaId, songTitle, songArtists, duration, album) { lyrics ->
                            val result = LyricsResult(provider.name, lyrics)
                            allResult += result
                            callback(result)
                        }
                    } catch (e: Exception) {

                        reportException(e)
                    }
                }
            }
            cache.put(cacheKey, allResult)
        }

        currentLyricsJob?.join()
    }

    fun cancelCurrentLyricsJob() {
        currentLyricsJob?.cancel()
        currentLyricsJob = null
    }

    companion object {
        private const val MAX_CACHE_SIZE = 3

        /**
         * The provider of a lookup that couldn't go online (offline mode, or no network). Its
         * "not found" isn't an answer: saved, it would stay the song's lyrics after the network
         * came back, so callers don't save it.
         */
        const val NoConnectionProvider = "NoConnection"

        /**
         * One hung provider must not hold the whole lookup hostage. Kept above the providers' own
         * HTTP timeouts: Apple Music (BetterLyrics) alone allows 10s to connect plus 15s for the
         * request, and it is the main source of duet tags. A 15s cap here cut it off on slow
         * days, so songs like duets lost their left/right layout to an untagged copy.
         */
        private const val ProviderTimeoutMs = 35_000L

        /**
         * Providers whose answer comes from this exact video rather than a title search, so their
         * language is the song's language.
         */
        private val LanguageReferenceProviders = setOf("YouTubeMusic", "YouTubeSubtitle")
        private val PreferredHindiProviders = setOf("BetterLyrics", "YouLyPlus")

        /** Chinese services: trusted first-hand only for Chinese songs; see [eligible]. */
        private val ChineseSources = setOf(
            KuGouLyricsProvider.name,
            NetEaseLyricsProvider.name,
            QQMusicLyricsProvider.name,
        )

        private val FastPrimaryLatinCompatibleScripts = setOf(
            LyricsUtils.Script.LATIN,
            LyricsUtils.Script.KANA,
            LyricsUtils.Script.HANGUL,
        )

        /** Marks a language key as a Latin-script language: "latin:en", "latin:id". */
        private const val LatinPrefix = "latin:"

        private const val DuetPoints = 4
        private const val WordPoints = 3
        private const val BackgroundPoints = 2

        // spread so language beats timing, timing beats tier priority (Apple Music > YouLyPlus > fallbacks),
        // tier priority beats feature count, and feature count beats provider order
        private const val FeatureWeight = 1_000
        private const val HindiBonus = 10_000
        private const val FallbackProviderBonus = 20_000
        private const val PrimaryProviderBonus = 40_000
        private const val TimedWeight = 100_000
        private const val ScriptWeight = 1_000_000

        /**
         * Returns true when a primary-tier candidate (Apple Music or YouLyPlus) can be accepted
         * immediately without waiting for remaining fallback providers: must be timed (line or word)
         * and written in a script compatible with the song metadata.
         */
        internal fun isAcceptableFastPrimary(
            mediaMetadata: MediaMetadata,
            candidate: ProviderCandidate,
        ): Boolean {
            if (candidate.sync < LyricsUtils.SyncKind.LINE) return false
            val expectedScript = metadataNativeScript(mediaMetadata)
            return if (expectedScript != null) {
                candidate.script == expectedScript || sameLanguageFamily(expectedScript, candidate.script)
            } else {
                candidate.script in FastPrimaryLatinCompatibleScripts
            }
        }

        /**
         * Selects the best candidate out of [candidates].
         *
         * Language/script and timing always come first. When [orderFirst] is false (default),
         * Apple Music (BetterLyrics) ranks first, YouLyPlus second, and remaining fallbacks compete
         * by feature score ([featureScore]) and provider order.
         */
        internal fun pickBestCandidate(
            mediaMetadata: MediaMetadata,
            candidates: List<ProviderCandidate>,
            providerCount: Int,
            orderFirst: Boolean,
        ): ProviderCandidate? {
            if (candidates.isEmpty()) return null
            val expectedScript = metadataNativeScript(mediaMetadata)
            val referenceScript = expectedScript
                ?: candidates.firstOrNull { it.providerName in LanguageReferenceProviders && isNative(it.script) }?.script
            val chineseSong = isChineseSong(referenceScript, candidates)
            val songLang = songLanguage(referenceScript, candidates)
            val pool = eligible(candidates, chineseSong, songLang)
            if (pool.isEmpty()) return null

            val keys = languageKeys(pool)
            val majority = majorityLanguage(keys, minVotes = 2)
            val agreedNative = pool
                .filter { isNative(it.script) }
                .groupingBy { it.script }
                .eachCount()
                .filterValues { it >= 2 }
                .keys
            val hasPreferredNative = pool.any {
                it.script == LyricsUtils.Script.KANA ||
                    it.script == LyricsUtils.Script.HANGUL ||
                    it.script in agreedNative
            }

            fun matchesSong(candidate: ProviderCandidate): Boolean = when {
                referenceScript != null ->
                    candidate.script == referenceScript || sameLanguageFamily(candidate.script, referenceScript)
                majority != null ->
                    languageKey(candidate, majority) == majority
                hasPreferredNative ->
                    candidate.script == LyricsUtils.Script.KANA ||
                        candidate.script == LyricsUtils.Script.HANGUL ||
                        candidate.script in agreedNative
                else ->
                    !isNative(candidate.script) && candidate.script != LyricsUtils.Script.UNKNOWN
            }

            return pool.maxByOrNull { c ->
                val scriptScore = if (matchesSong(c)) ScriptWeight else 0
                val timedScore = if (c.sync >= LyricsUtils.SyncKind.LINE) TimedWeight else 0
                val orderScore = (providerCount - c.order).coerceAtLeast(0)
                if (orderFirst) {
                    scriptScore + timedScore + orderScore
                } else {
                    val tierBonus = when (c.providerName) {
                        BetterLyricsProvider.name -> PrimaryProviderBonus
                        YouLyPlusLyricsProvider.name -> FallbackProviderBonus
                        else -> 0
                    }
                    val hindiBonus =
                        if (c.script == LyricsUtils.Script.DEVANAGARI && c.providerName in PreferredHindiProviders) {
                            HindiBonus
                        } else {
                            0
                        }
                    scriptScore + timedScore + tierBonus + hindiBonus + featureScore(c) * FeatureWeight + orderScore
                }
            }
        }

        private fun metadataNativeScript(mediaMetadata: MediaMetadata): LyricsUtils.Script? =
            listOfNotNull(mediaMetadata.title, mediaMetadata.album?.title)
                .plus(mediaMetadata.artists.map { it.name })
                .map { LyricsUtils.dominantScript(it) }
                .firstOrNull(::isNative)

        // duet 4, word timing 3, backing vocals 2: two features always beat one, and among equals the duet wins
        private fun featureScore(c: ProviderCandidate): Int {
            // syllable-split word timings show as gibberish word by word, so they don't count as word timing
            val wordTimed = c.sync == LyricsUtils.SyncKind.WORD && !LyricsUtils.isSyllableSplit(c.lyrics)
            return (if (c.hasDuet) DuetPoints else 0) +
                (if (wordTimed) WordPoints else 0) +
                (if (c.hasBackground) BackgroundPoints else 0)
        }

        private fun languageKeys(candidates: List<ProviderCandidate>): List<String> {
            val keys = candidates.map { c ->
                if (c.script == LyricsUtils.Script.LATIN) {
                    c.language?.let { LatinPrefix + it } ?: LyricsUtils.Script.LATIN.name
                } else {
                    c.script.name
                }
            }
            val commonLatin = keys.filter { it.startsWith(LatinPrefix) }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
            return keys.map { if (it == LyricsUtils.Script.LATIN.name && commonLatin != null) commonLatin else it }
        }

        private fun majorityLanguage(keys: List<String>, minVotes: Int): String? {
            val ranked = keys.filter { it != LyricsUtils.Script.UNKNOWN.name }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
            val top = ranked.firstOrNull() ?: return null
            val runnerUp = ranked.getOrNull(1)?.value ?: 0
            return top.key.takeIf { top.value >= minVotes && top.value > runnerUp }
        }

        private fun isChineseSong(
            referenceScript: LyricsUtils.Script?,
            candidates: List<ProviderCandidate>,
        ): Boolean =
            if (referenceScript != null) {
                referenceScript == LyricsUtils.Script.HAN
            } else {
                val others = candidates.filter { it.providerName !in ChineseSources }
                candidates.none { it.script == LyricsUtils.Script.KANA } &&
                    majorityLanguage(languageKeys(others), minVotes = 1) == LyricsUtils.Script.HAN.name
            }

        private fun eligible(
            candidates: List<ProviderCandidate>,
            chineseSong: Boolean,
            songLanguage: String?,
        ): List<ProviderCandidate> {
            val (chinese, rest) = candidates.partition { it.providerName in ChineseSources }
            val (captions, main) = rest.partition { it.providerName == YouTubeCaptionsLyricsProvider.name }
            val wordTimedOriginals = chinese.filter { c ->
                c.sync == LyricsUtils.SyncKind.WORD && c.script != LyricsUtils.Script.HAN &&
                    songLanguage != null && languageKey(c, songLanguage) == songLanguage
            }
            return (if (chineseSong) main + chinese else main + wordTimedOriginals)
                .ifEmpty { chinese.filter { it.script != LyricsUtils.Script.HAN } }
                .ifEmpty { captions }
        }

        private fun songLanguage(referenceScript: LyricsUtils.Script?, candidates: List<ProviderCandidate>): String? {
            if (referenceScript != null) return referenceScript.name
            val others = candidates.filter { it.providerName !in ChineseSources && it.providerName != YouTubeCaptionsLyricsProvider.name }
            return majorityLanguage(languageKeys(others), minVotes = 1)
        }

        private fun languageKey(candidate: ProviderCandidate, songLanguage: String): String = when {
            candidate.script == LyricsUtils.Script.LATIN ->
                candidate.language?.let { LatinPrefix + it }
                    ?: songLanguage.takeIf { it.startsWith(LatinPrefix) || it == LyricsUtils.Script.LATIN.name }
                    ?: LyricsUtils.Script.LATIN.name
            candidate.script == LyricsUtils.Script.KANA && songLanguage == LyricsUtils.Script.HAN.name -> songLanguage
            else -> candidate.script.name
        }

        private fun isNative(script: LyricsUtils.Script) =
            script != LyricsUtils.Script.LATIN && script != LyricsUtils.Script.UNKNOWN

        private fun sameLanguageFamily(a: LyricsUtils.Script, b: LyricsUtils.Script): Boolean {
            val cjk = setOf(LyricsUtils.Script.HAN, LyricsUtils.Script.KANA)
            return a in cjk && b in cjk
        }
    }
}

data class LyricsResult(
    val providerName: String,
    val lyrics: String,
)

data class LyricsWithProvider(
    val lyrics: String,
    val provider: String,
)
