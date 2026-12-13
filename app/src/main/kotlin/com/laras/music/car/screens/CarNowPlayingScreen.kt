// CarNowPlayingScreen.kt

package com.laras.music.car.screens

import androidx.car.app.Screen
import androidx.car.app.media.model.MediaPlaybackTemplate
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.Template
import androidx.media3.common.util.UnstableApi
import com.laras.music.R
import com.laras.music.car.CarApp

// android auto's own player, drawn by the car from our media session so it fits every screen, with a way into the lyrics
@UnstableApi
class CarNowPlayingScreen(private val app: CarApp) : Screen(app.carContext) {
    override fun onGetTemplate(): Template {
        val lyrics = Action.Builder()
            .setIcon(app.images.icon(R.drawable.lyrics))
            .setTitle(app.string(R.string.car_lyrics))
            .setOnClickListener { app.push(CarLyricsScreen(app)) }
            .build()
        val header = Header.Builder()
            .setStartHeaderAction(Action.BACK)
            .addEndHeaderAction(lyrics)
            .build()
        return MediaPlaybackTemplate.Builder().setHeader(header).build()
    }
}
