// DeezerLyricsProvider.kt

package com.laras.music.lyrics

import android.content.Context
import com.music.directlyrics.Deezer
import com.laras.music.constants.EnableDeezerKey
import com.laras.music.utils.dataStore
import com.laras.music.utils.get

object DeezerLyricsProvider : LyricsProvider {
    override val name = "Deezer"
    override fun isEnabled(context: Context): Boolean = context.dataStore[EnableDeezerKey] ?: true

    override suspend fun getLyrics(
        id: String,
        title: String,
        artist: String,
        duration: Int,
        album: String?,
    ): Result<String> = Deezer.getLyrics(title, artist, duration)
}
