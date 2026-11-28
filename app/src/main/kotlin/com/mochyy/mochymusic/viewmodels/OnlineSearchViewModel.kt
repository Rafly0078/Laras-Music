// OnlineSearchViewModel.kt

package com.mochyy.mochymusic.viewmodels

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.innertube.YouTube
import com.music.innertube.models.filterExplicit
import com.music.innertube.models.filterVideoSongs
import com.music.innertube.models.filterYoutubeShorts
import com.music.innertube.pages.SearchSummaryPage
import com.mochyy.mochymusic.constants.HideExplicitKey
import com.mochyy.mochymusic.constants.HideVideoSongsKey
import com.mochyy.mochymusic.constants.HideYoutubeShortsKey
import com.mochyy.mochymusic.models.ItemsPage
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.utils.get
import com.mochyy.mochymusic.utils.reportException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class OnlineSearchViewModel
@Inject
constructor(
    @ApplicationContext val context: Context,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    // navigation already decoded it, decoding again turned a typed + into a space
    val query = savedStateHandle.get<String>("query").orEmpty()
    val filter = MutableStateFlow<YouTube.SearchFilter?>(null)
    var summaryPage by mutableStateOf<SearchSummaryPage?>(null)
    var isSummaryLoading by mutableStateOf(true)
    var summaryError by mutableStateOf<Throwable?>(null)
    val viewStateMap = mutableStateMapOf<String, ItemsPage?>()
    val loadingFilterMap = mutableStateMapOf<String, Boolean>()
    val errorFilterMap = mutableStateMapOf<String, Throwable?>()
    var isLoadingMore by mutableStateOf(false)
    private val retrySignal = MutableStateFlow(0)

    init {
        viewModelScope.launch {
            combine(filter, retrySignal) { activeFilter, _ -> activeFilter }
                .collectLatest { activeFilter ->
                    if (activeFilter == null) {
                        if (summaryPage == null) {
                            loadSummary()
                        }
                    } else {
                        if (viewStateMap[activeFilter.value] == null) {
                            loadFiltered(activeFilter)
                        }
                    }
                }
        }
    }

    fun retry() {
        val activeFilter = filter.value
        if (activeFilter == null) {
            summaryError = null
        } else {
            errorFilterMap[activeFilter.value] = null
        }
        retrySignal.value += 1
    }

    private suspend fun loadSummary() {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            summaryPage = SearchSummaryPage(emptyList())
            summaryError = null
            isSummaryLoading = false
            return
        }
        isSummaryLoading = true
        summaryError = null
        try {
            val result = withContext(Dispatchers.IO) {
                YouTube.searchSummary(trimmed)
            }
            result.onSuccess {
                val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, true)
                summaryPage =
                    it.filterExplicit(
                        hideExplicit,
                    ).filterVideoSongs(hideVideoSongs).filterYoutubeShorts(hideYoutubeShorts).withoutRepeats()
                summaryError = null
            }.onFailure {
                if (it is CancellationException) throw it
                summaryError = it
                reportException(it)
            }
        } finally {
            isSummaryLoading = false
        }
    }

    private suspend fun loadFiltered(activeFilter: YouTube.SearchFilter) {
        val key = activeFilter.value
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            viewStateMap[key] = ItemsPage(emptyList(), null)
            errorFilterMap[key] = null
            loadingFilterMap[key] = false
            return
        }
        loadingFilterMap[key] = true
        errorFilterMap[key] = null
        try {
            val result = withContext(Dispatchers.IO) {
                YouTube.search(trimmed, activeFilter)
            }
            result.onSuccess { page ->
                val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, true)
                viewStateMap[key] =
                    ItemsPage(
                        page.items
                            .distinctBy { it.id }
                            .filterExplicit(
                                hideExplicit,
                            )
                            .filterVideoSongs(hideVideoSongs)
                            .filterYoutubeShorts(hideYoutubeShorts),
                        page.continuation,
                    )
                errorFilterMap[key] = null
            }.onFailure {
                if (it is CancellationException) throw it
                errorFilterMap[key] = it
                reportException(it)
            }
        } finally {
            loadingFilterMap[key] = false
        }
    }

    // youtube sometimes lists the same song twice in one section, and two rows with one key closed the app
    private fun SearchSummaryPage.withoutRepeats() =
        copy(summaries = summaries.map { section -> section.copy(items = section.items.distinctBy { it.id }) })

    fun loadMore() {
        val activeKey = filter.value?.value ?: return
        val viewState = viewStateMap[activeKey] ?: return
        val continuation = viewState.continuation ?: return
        if (isLoadingMore) return
        viewModelScope.launch {
            isLoadingMore = true
            try {
                val searchResult = withContext(Dispatchers.IO) {
                    YouTube.searchContinuation(continuation).getOrNull()
                } ?: return@launch
                val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, true)
                val newItems = searchResult.items
                    .filterExplicit(hideExplicit)
                    .filterVideoSongs(hideVideoSongs)
                    .filterYoutubeShorts(hideYoutubeShorts)
                viewStateMap[activeKey] = ItemsPage(
                    (viewState.items + newItems).distinctBy { it.id },
                    searchResult.continuation
                )
            } finally {
                isLoadingMore = false
            }
        }
    }
}
