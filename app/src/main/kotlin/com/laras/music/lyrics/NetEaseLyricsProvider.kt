// NetEaseLyricsProvider.kt

package com.laras.music.lyrics

import android.content.Context
import com.music.directlyrics.NetEase
import com.laras.music.constants.EnableNetEaseKey
import com.laras.music.utils.dataStore
import com.laras.music.utils.get

object NetEaseLyricsProvider : LyricsProvider {
    override val name = "NetEase"
    override fun isEnabled(context: Context): Boolean = context.dataStore[EnableNetEaseKey] ?: true

    override suspend fun getLyrics(
        id: String,
        title: String,
        artist: String,
        duration: Int,
        album: String?,
    ): Result<String> = NetEase.getLyrics(title, artist, duration)
}
