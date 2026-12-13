package com.laras.music.ui.player.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.laras.music.LocalArtworkColor
import com.laras.music.R
import com.laras.music.constants.BedsideKeepAwakeKey
import com.laras.music.constants.BedsideLockScreenKey
import com.laras.music.constants.BedsideNightTint
import com.laras.music.constants.BedsideNightTintKey
import com.laras.music.constants.BedsideScreenSaverKey
import com.laras.music.ui.player.bedside.BedsideOrange
import com.laras.music.ui.player.bedside.LockScreenSupported
import com.laras.music.ui.player.bedside.coverTint
import com.laras.music.ui.player.bedside.openLockScreenAccess
import com.laras.music.ui.player.bedside.rememberLockScreenAccess
import com.laras.music.ui.player.customize.CoverOption
import com.laras.music.utils.rememberEnumPreference
import com.laras.music.utils.rememberPreference

// both bedside styles' sheet: what they turn into when left alone and how they treat the screen; the clock faces are swiped on the clock itself
@Composable
internal fun ColumnScope.BedsideOptions() {
    var tint by rememberEnumPreference(BedsideNightTintKey, BedsideNightTint.ORANGE)
    val seed = LocalArtworkColor.current
    val coverHue = remember(seed) { coverTint(seed) }
    OptionSheet(title = stringResource(R.string.bedside_sheet_title)) {
        BedsideNightTint.entries.forEachIndexed { index, option ->
            OptionRow(
                selected = tint == option,
                onClick = { tint = option },
                caption = if (index == 0) stringResource(R.string.bedside_rest_caption) else null,
                compact = true,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(
                        Modifier
                            .size(18.dp)
                            .background(option.swatch(coverHue), CircleShape),
                    )
                    Spacer(Modifier.width(14.dp))
                    TwoLines(stringResource(option.title), stringResource(option.caption))
                }
            }
        }
        SwitchRow(
            CoverOption.Switch(
                title = stringResource(R.string.bedside_saver),
                description = stringResource(R.string.bedside_saver_caption),
                icon = R.drawable.contrast,
                key = BedsideScreenSaverKey,
                default = true,
            ),
        )
        SwitchRow(
            CoverOption.Switch(
                title = stringResource(R.string.bedside_keep_awake),
                description = stringResource(R.string.bedside_keep_awake_caption),
                icon = R.drawable.lock_open,
                key = BedsideKeepAwakeKey,
                default = true,
            ),
        )
        if (LockScreenSupported) LockScreenRows()
    }
}

// the lock screen switch, and under it a way to the phone's own switch when that one is still off
@Composable
private fun LockScreenRows() {
    val context = LocalContext.current
    val wanted by rememberPreference(BedsideLockScreenKey, defaultValue = true)
    val allowed by rememberLockScreenAccess()
    SwitchRow(
        CoverOption.Switch(
            title = stringResource(R.string.bedside_lock_screen),
            description = stringResource(R.string.bedside_lock_screen_caption),
            icon = R.drawable.lock,
            key = BedsideLockScreenKey,
            default = true,
        ),
    )
    if (wanted && !allowed) {
        OptionRow(selected = false, onClick = { openLockScreenAccess(context) }, tag = stringResource(R.string.bedside_lock_blocked_tag)) {
            TwoLines(stringResource(R.string.bedside_lock_blocked), stringResource(R.string.bedside_lock_blocked_caption))
        }
    }
}

private val BedsideNightTint.title: Int
    get() = when (this) {
        BedsideNightTint.OFF -> R.string.bedside_tint_off
        BedsideNightTint.ORANGE -> R.string.bedside_tint_orange
        BedsideNightTint.COVER -> R.string.bedside_tint_cover
    }

private val BedsideNightTint.caption: Int
    get() = when (this) {
        BedsideNightTint.OFF -> R.string.bedside_tint_off_caption
        BedsideNightTint.ORANGE -> R.string.bedside_tint_orange_caption
        BedsideNightTint.COVER -> R.string.bedside_tint_cover_caption
    }

// a dot of the colour it settles into, the cover colour taken from the song playing now
private fun BedsideNightTint.swatch(coverHue: Color): Color = when (this) {
    BedsideNightTint.OFF -> Color.White
    BedsideNightTint.ORANGE -> BedsideOrange
    BedsideNightTint.COVER -> coverHue
}
