package com.music.innertube

import com.music.innertube.models.ArtistItem
import com.music.innertube.models.PlaylistItem
import com.music.innertube.models.response.GetSearchSuggestionsResponse
import com.music.innertube.models.response.SearchResponse
import com.music.innertube.pages.SearchPage
import com.music.innertube.pages.SearchSummaryPage
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SearchParsingResilienceTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    @Test
    fun `search card shelf parses when buttons or button text are absent`() {
        val raw = """
        {
          "contents": {
            "tabbedSearchResultsRenderer": {
              "tabs": [{
                "tabRenderer": {
                  "content": {
                    "sectionListRenderer": {
                      "contents": [{
                        "musicCardShelfRenderer": {
                          "title": { "runs": [{ "text": "Hindia" }] },
                          "subtitle": { "runs": [{ "text": "Artist" }] },
                          "thumbnail": {
                            "musicThumbnailRenderer": {
                              "thumbnail": { "thumbnails": [{ "url": "https://example.com/a.jpg" }] }
                            }
                          },
                          "buttons": [
                            {
                              "buttonRenderer": {
                                "icon": { "iconType": "MIX" },
                                "command": {
                                  "watchPlaylistEndpoint": { "playlistId": "RDEM123" }
                                }
                              }
                            }
                          ],
                          "onTap": {
                            "browseEndpoint": {
                              "browseId": "UCartist123",
                              "browseEndpointContextSupportedConfigs": {
                                "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ARTIST" }
                              }
                            }
                          }
                        }
                      }]
                    }
                  }
                }
              }]
            }
          }
        }
        """.trimIndent()

        val parsed = json.decodeFromString<SearchResponse>(raw)
        val card = parsed.contents?.tabbedSearchResultsRenderer?.tabs?.firstOrNull()
            ?.tabRenderer?.content?.sectionListRenderer?.contents?.firstOrNull()?.musicCardShelfRenderer
        assertNotNull(card)

        val item = SearchSummaryPage.fromMusicCardShelfRenderer(card!!)
        assertNotNull(item)
        val artist = item as ArtistItem
        assertEquals("UCartist123", artist.id)
        assertEquals("Hindia", artist.title)
        assertNull(artist.shuffleEndpoint)
        assertEquals("RDEM123", artist.radioEndpoint?.playlistId)
    }

    @Test
    fun `search continuation parses safely alongside continuationItemRenderer`() {
        val raw = """
        {
          "continuationContents": {
            "musicShelfContinuation": {
              "contents": [
                {
                  "musicResponsiveListItemRenderer": {
                    "flexColumns": [
                      {
                        "musicResponsiveListItemFlexColumnRenderer": {
                          "text": { "runs": [{ "text": "Evaluasi" }] }
                        }
                      },
                      {
                        "musicResponsiveListItemFlexColumnRenderer": {
                          "text": {
                            "runs": [
                              { "text": "Hindia" },
                              { "text": " • " },
                              { "text": "3:14" }
                            ]
                          }
                        }
                      }
                    ],
                    "playlistItemData": { "videoId": "vid123" },
                    "thumbnail": {
                      "musicThumbnailRenderer": {
                        "thumbnail": { "thumbnails": [{ "url": "https://example.com/song.jpg" }] }
                      }
                    }
                  }
                },
                {
                  "continuationItemRenderer": {
                    "continuationEndpoint": {
                      "continuationCommand": { "token": "next_tok_456" }
                    }
                  }
                }
              ]
            }
          }
        }
        """.trimIndent()

        val parsed = json.decodeFromString<SearchResponse>(raw)
        val cont = parsed.continuationContents?.musicShelfContinuation
        assertNotNull(cont)
        val songs = cont!!.contents.orEmpty().mapNotNull { it.musicResponsiveListItemRenderer }.mapNotNull { SearchPage.toYTItem(it) }
        assertEquals(1, songs.size)
        assertEquals("vid123", songs.first().id)
        val token = cont.contents.orEmpty().firstNotNullOfOrNull {
            it.continuationItemRenderer?.continuationEndpoint?.continuationCommand?.token
        }
        assertEquals("next_tok_456", token)
    }

    @Test
    fun `playlist item in search does not get dropped when optional endpoints are missing`() {
        val raw = """
        {
          "contents": {
            "tabbedSearchResultsRenderer": {
              "tabs": [{
                "tabRenderer": {
                  "content": {
                    "sectionListRenderer": {
                      "contents": [{
                        "musicShelfRenderer": {
                          "contents": [{
                            "musicResponsiveListItemRenderer": {
                              "flexColumns": [
                                {
                                  "musicResponsiveListItemFlexColumnRenderer": {
                                    "text": { "runs": [{ "text": "Indo Indie" }] }
                                  }
                                },
                                {
                                  "musicResponsiveListItemFlexColumnRenderer": {
                                    "text": { "runs": [{ "text": "Curator" }] }
                                  }
                                }
                              ],
                              "navigationEndpoint": {
                                "browseEndpoint": {
                                  "browseId": "VLPL123",
                                  "browseEndpointContextSupportedConfigs": {
                                    "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_PLAYLIST" }
                                  }
                                }
                              },
                              "thumbnail": {
                                "musicThumbnailRenderer": {
                                  "thumbnail": { "thumbnails": [{ "url": "https://example.com/pl.jpg" }] }
                                }
                              }
                            }
                          }]
                        }
                      }]
                    }
                  }
                }
              }]
            }
          }
        }
        """.trimIndent()

        val parsed = json.decodeFromString<SearchResponse>(raw)
        val renderer = parsed.contents?.tabbedSearchResultsRenderer?.tabs?.firstOrNull()
            ?.tabRenderer?.content?.sectionListRenderer?.contents?.firstOrNull()
            ?.musicShelfRenderer?.contents?.firstOrNull()?.musicResponsiveListItemRenderer
        assertNotNull(renderer)

        val item = SearchPage.toYTItem(renderer!!)
        assertNotNull(item)
        val playlist = item as PlaylistItem
        assertEquals("PL123", playlist.id)
        assertEquals("Indo Indie", playlist.title)
        assertNull(playlist.shuffleEndpoint)
        assertNull(playlist.radioEndpoint)
    }

    @Test
    fun `search suggestions response handles missing section renderer gracefully`() {
        val raw = """
        {
          "contents": [
            {},
            {
              "searchSuggestionsSectionRenderer": {
                "contents": [
                  {
                    "searchSuggestionRenderer": {
                      "suggestion": { "runs": [{ "text": "rehat kunto aji" }] }
                    }
                  }
                ]
              }
            }
          ]
        }
        """.trimIndent()

        val parsed = json.decodeFromString<GetSearchSuggestionsResponse>(raw)
        assertNull(parsed.contents?.getOrNull(0)?.searchSuggestionsSectionRenderer)
        assertEquals(
            "rehat kunto aji",
            parsed.contents?.getOrNull(1)?.searchSuggestionsSectionRenderer?.contents?.firstOrNull()
                ?.searchSuggestionRenderer?.suggestion?.runs?.firstOrNull()?.text
        )
    }
}
