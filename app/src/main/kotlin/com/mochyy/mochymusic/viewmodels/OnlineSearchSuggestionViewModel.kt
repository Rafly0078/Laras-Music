// OnlineSearchSuggestionViewModel.kt

package com.mochyy.mochymusic.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.innertube.YouTube
import com.music.innertube.models.WatchEndpoint
import com.music.innertube.models.YTItem
import com.music.innertube.models.filterExplicit
import com.music.innertube.models.filterVideoSongs
import com.music.innertube.utils.YouTubeUrlParser
import com.mochyy.mochymusic.constants.HideExplicitKey
import com.mochyy.mochymusic.constants.HideVideoSongsKey
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.SearchHistory
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.utils.get
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class OnlineSearchSuggestionViewModel
@Inject
constructor(
    @ApplicationContext val context: Context,
    database: MusicDatabase,
) : ViewModel() {
    val query = MutableStateFlow("")
    private val retrySignal = MutableStateFlow(0)
    private val _viewState = MutableStateFlow(SearchSuggestionViewState())
    val viewState = _viewState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(query, retrySignal) { q, _ -> q }
                .flatMapLatest { rawQuery ->
                    if (rawQuery.isEmpty()) {
                        database.searchHistory().map { history ->
                            SearchSuggestionViewState(
                                history = history,
                            )
                        }
                    } else if (com.mochyy.mochymusic.utils.OfflineMode.isOn) {
                        // offline: the library is all there is to search, shown where YouTube's
                        // top results would be
                        combine(
                            database.searchHistory(rawQuery).map { it.take(3) },
                            database.searchSongs(rawQuery, OfflinePreviewSize),
                            database.searchAlbums(rawQuery, OfflinePreviewSize),
                            database.searchArtists(rawQuery, OfflinePreviewSize),
                            database.searchPlaylists(rawQuery, OfflinePreviewSize),
                        ) { history, songs, albums, artists, playlists ->
                            SearchSuggestionViewState(
                                history = history,
                                items = com.mochyy.mochymusic.ui.screens.library.searchLibrary(
                                    rawQuery, songs, artists, albums, playlists,
                                ),
                            )
                        }
                    } else {
                        channelFlow {
                            val parsedUrl = YouTubeUrlParser.parse(rawQuery)
                            var latestHistory: List<SearchHistory> = emptyList()
                            var parsedItem: YTItem? = null
                            var latestSuggestions: com.music.innertube.models.SearchSuggestions? = null
                            var loading = true
                            var error = false

                            fun emitState() {
                                val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                                val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                                trySend(
                                    SearchSuggestionViewState(
                                        history = latestHistory,
                                        suggestions =
                                        latestSuggestions
                                            ?.queries
                                            ?.filter { suggestionQuery ->
                                                latestHistory.none { it.query == suggestionQuery }
                                            }
                                            // a suggestion repeated twice gave two rows the same key and closed the app
                                            ?.distinct()
                                            .orEmpty(),
                                        items = listOfNotNull(parsedItem) +
                                        latestSuggestions
                                            ?.recommendedItems
                                            ?.distinctBy { it.id }
                                            ?.filter { it.id != parsedItem?.id }
                                            ?.filterExplicit(hideExplicit)
                                            ?.filterVideoSongs(hideVideoSongs)
                                            .orEmpty(),
                                        isFromLink = parsedUrl != null,
                                        isLoading = loading,
                                        hasError = error,
                                    )
                                )
                            }

                            emitState()

                            // show matching local search history immediately without waiting for network
                            launch(Dispatchers.IO) {
                                database.searchHistory(rawQuery).map { it.take(3) }.collect { history ->
                                    latestHistory = history
                                    emitState()
                                }
                            }

                            launch(Dispatchers.IO) {
                                try {
                                    if (parsedUrl != null) {
                                        parsedItem = fetchParsedUrlItem(parsedUrl)
                                        error = parsedItem == null
                                    } else {
                                        delay(SUGGESTION_DEBOUNCE_MS)
                                        val res = YouTube.searchSuggestions(rawQuery)
                                        res.onSuccess {
                                            latestSuggestions = it
                                            error = false
                                        }.onFailure {
                                            if (it is CancellationException) throw it
                                            error = true
                                        }
                                    }
                                } finally {
                                    loading = false
                                    emitState()
                                }
                            }
                        }
                    }
                }.collect {
                    _viewState.value = it
                }
        }
    }

    fun retry() {
        retrySignal.value += 1
    }

    private suspend fun fetchParsedUrlItem(parsedUrl: YouTubeUrlParser.ParsedUrl): YTItem? {
        println("[LINK_PARSE_DEBUG] Fetching metadata for: $parsedUrl")
        return try {
            val item = when (parsedUrl) {
                is YouTubeUrlParser.ParsedUrl.Video -> {
                    YouTube.queue(listOf(parsedUrl.id)).getOrNull()?.firstOrNull()
                }

                is YouTubeUrlParser.ParsedUrl.Artist -> {
                    YouTube.artist(parsedUrl.id).getOrNull()?.artist
                }
            }
            println("[LINK_PARSE_DEBUG] Fetch successful: ${item?.id} (${item?.javaClass?.simpleName})")
            item
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[LINK_PARSE_DEBUG] Fetch failed: ${e.message}")
            e.printStackTrace()
            null
        }
    }
}

data class SearchSuggestionViewState(
    val history: List<SearchHistory> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val items: List<YTItem> = emptyList(),
    val isFromLink: Boolean = false,
    val isLoading: Boolean = false,
    val hasError: Boolean = false,
)

/** how many of each kind offline search shows */
private const val OfflinePreviewSize = 8
private const val SUGGESTION_DEBOUNCE_MS = 250L
