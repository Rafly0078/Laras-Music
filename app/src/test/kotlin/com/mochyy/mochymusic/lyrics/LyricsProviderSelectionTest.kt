package com.mochyy.mochymusic.lyrics

import com.mochyy.mochymusic.constants.PreferredLyricsProvider
import com.mochyy.mochymusic.models.MediaMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsProviderSelectionTest {
    private val latinTrack = MediaMetadata(
        id = "track-latin",
        title = "Blinding Lights",
        artists = listOf(MediaMetadata.Artist(id = null, name = "The Weeknd")),
        duration = 200,
    )

    private val japaneseTrack = MediaMetadata(
        id = "track-jp",
        title = "夜に駆ける",
        artists = listOf(MediaMetadata.Artist(id = null, name = "YOASOBI")),
        duration = 260,
    )

    private val koreanTrack = MediaMetadata(
        id = "track-kr",
        title = "밤편지",
        artists = listOf(MediaMetadata.Artist(id = null, name = "아이유")),
        duration = 253,
    )

    @Test
    fun `default provider order puts Apple Music first and YouLyPlus second`() {
        val defaultOrder = LyricsProviderRegistry.getDefaultProviderOrder()
        assertTrue(defaultOrder.size >= 2)
        assertEquals(BetterLyricsProvider.name, defaultOrder[0])
        assertEquals(YouLyPlusLyricsProvider.name, defaultOrder[1])

        val effective = LyricsProviderRegistry.effectiveProviderOrder(
            orderString = "",
            preferred = PreferredLyricsProvider.BETTER_LYRICS,
        )
        assertEquals(BetterLyricsProvider.name, effective[0])
        assertEquals(YouLyPlusLyricsProvider.name, effective[1])
    }

    @Test
    fun `pickBestCandidate prefers Apple Music over YouLyPlus and richly tagged fallbacks`() {
        val candidates = listOf(
            LyricsHelper.ProviderCandidate(
                providerName = "Unison",
                lyrics = "[00:01.00]<00:01.00>hello",
                order = 2,
                sync = LyricsUtils.SyncKind.WORD,
                script = LyricsUtils.Script.LATIN,
                language = "en",
                hasDuet = true,
                hasBackground = true,
            ),
            LyricsHelper.ProviderCandidate(
                providerName = YouLyPlusLyricsProvider.name,
                lyrics = "[00:01.00]<00:01.00>hello",
                order = 1,
                sync = LyricsUtils.SyncKind.WORD,
                script = LyricsUtils.Script.LATIN,
                language = "en",
                hasDuet = true,
                hasBackground = true,
            ),
            LyricsHelper.ProviderCandidate(
                providerName = BetterLyricsProvider.name,
                lyrics = "[00:01.00]hello",
                order = 0,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
        )

        val picked = LyricsHelper.pickBestCandidate(
            mediaMetadata = latinTrack,
            candidates = candidates,
            providerCount = 14,
            orderFirst = false,
        )
        assertNotNull(picked)
        assertEquals(BetterLyricsProvider.name, picked?.providerName)
    }

    @Test
    fun `pickBestCandidate falls back to YouLyPlus before other fallbacks when Apple Music is absent`() {
        val candidates = listOf(
            LyricsHelper.ProviderCandidate(
                providerName = "Paxsenix",
                lyrics = "[00:01.00]<00:01.00>hello",
                order = 3,
                sync = LyricsUtils.SyncKind.WORD,
                script = LyricsUtils.Script.LATIN,
                language = "en",
                hasDuet = true,
                hasBackground = true,
            ),
            LyricsHelper.ProviderCandidate(
                providerName = YouLyPlusLyricsProvider.name,
                lyrics = "[00:01.00]hello",
                order = 1,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
        )

        val picked = LyricsHelper.pickBestCandidate(
            mediaMetadata = latinTrack,
            candidates = candidates,
            providerCount = 14,
            orderFirst = false,
        )
        assertEquals(YouLyPlusLyricsProvider.name, picked?.providerName)
    }

    @Test
    fun `pickBestCandidate picks best remaining fallback by features when Apple Music and YouLyPlus are absent`() {
        val candidates = listOf(
            LyricsHelper.ProviderCandidate(
                providerName = "SimpMusic",
                lyrics = "[00:01.00]hello",
                order = 5,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
            LyricsHelper.ProviderCandidate(
                providerName = "LrcLib",
                lyrics = "[00:01.00]<00:01.00>hello",
                order = 6,
                sync = LyricsUtils.SyncKind.WORD,
                script = LyricsUtils.Script.LATIN,
                language = "en",
                hasDuet = true,
            ),
            LyricsHelper.ProviderCandidate(
                providerName = "Unison",
                lyrics = "[00:01.00]hello",
                order = 2,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
        )

        val picked = LyricsHelper.pickBestCandidate(
            mediaMetadata = latinTrack,
            candidates = candidates,
            providerCount = 14,
            orderFirst = false,
        )
        assertEquals("LrcLib", picked?.providerName)
    }

    @Test
    fun `pickBestCandidate rejects wrong-script primary and respects explicit order override`() {
        val mismatchedPrimary = listOf(
            LyricsHelper.ProviderCandidate(
                providerName = BetterLyricsProvider.name,
                lyrics = "[00:01.00]你好",
                order = 0,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.HAN,
            ),
            LyricsHelper.ProviderCandidate(
                providerName = "LrcLib",
                lyrics = "[00:01.00]hello",
                order = 6,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
            LyricsHelper.ProviderCandidate(
                providerName = "SimpMusic",
                lyrics = "[00:01.00]hello",
                order = 5,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
        )

        val fallbackPicked = LyricsHelper.pickBestCandidate(
            mediaMetadata = latinTrack,
            candidates = mismatchedPrimary,
            providerCount = 14,
            orderFirst = false,
        )
        assertEquals("SimpMusic", fallbackPicked?.providerName)

        val customOrdered = listOf(
            LyricsHelper.ProviderCandidate(
                providerName = "LrcLib",
                lyrics = "[00:01.00]hello",
                order = 0,
                sync = LyricsUtils.SyncKind.LINE,
                script = LyricsUtils.Script.LATIN,
                language = "en",
            ),
            LyricsHelper.ProviderCandidate(
                providerName = BetterLyricsProvider.name,
                lyrics = "[00:01.00]<00:01.00>hello",
                order = 1,
                sync = LyricsUtils.SyncKind.WORD,
                script = LyricsUtils.Script.LATIN,
                language = "en",
                hasDuet = true,
            ),
        )
        val overridden = LyricsHelper.pickBestCandidate(
            mediaMetadata = latinTrack,
            candidates = customOrdered,
            providerCount = 14,
            orderFirst = true,
        )
        assertEquals("LrcLib", overridden?.providerName)
        assertNull(LyricsHelper.pickBestCandidate(latinTrack, emptyList(), 14, false))
    }

    @Test
    fun `isAcceptableFastPrimary enforces timing and script compatibility`() {
        val timedLatin = LyricsHelper.ProviderCandidate(
            providerName = BetterLyricsProvider.name,
            lyrics = "[00:01.00]hello",
            order = 0,
            sync = LyricsUtils.SyncKind.LINE,
            script = LyricsUtils.Script.LATIN,
            language = "en",
        )
        val plainLatin = timedLatin.copy(lyrics = "hello", sync = LyricsUtils.SyncKind.PLAIN)
        val timedChinese = timedLatin.copy(lyrics = "[00:01.00]你好", script = LyricsUtils.Script.HAN, language = null)
        val timedKana = timedLatin.copy(lyrics = "[00:01.00]よるにかける", script = LyricsUtils.Script.KANA, language = null)
        val timedHangul = timedLatin.copy(lyrics = "[00:01.00]이 밤 그날의 반딧불을", script = LyricsUtils.Script.HANGUL, language = null)

        assertTrue(LyricsHelper.isAcceptableFastPrimary(latinTrack, timedLatin))
        assertTrue(LyricsHelper.isAcceptableFastPrimary(latinTrack, timedKana))
        assertTrue(LyricsHelper.isAcceptableFastPrimary(latinTrack, timedHangul))
        assertFalse(LyricsHelper.isAcceptableFastPrimary(latinTrack, plainLatin))
        assertFalse(LyricsHelper.isAcceptableFastPrimary(latinTrack, timedChinese))

        assertTrue(LyricsHelper.isAcceptableFastPrimary(japaneseTrack, timedKana))
        assertFalse(LyricsHelper.isAcceptableFastPrimary(japaneseTrack, timedLatin))

        assertTrue(LyricsHelper.isAcceptableFastPrimary(koreanTrack, timedHangul))
        assertFalse(LyricsHelper.isAcceptableFastPrimary(koreanTrack, timedLatin))
    }
}
