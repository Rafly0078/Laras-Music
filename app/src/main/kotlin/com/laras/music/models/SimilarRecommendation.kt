// SimilarRecommendation.kt

package com.laras.music.models

import com.music.innertube.models.YTItem
import com.laras.music.db.entities.LocalItem

data class SimilarRecommendation(
    val title: LocalItem,
    val items: List<YTItem>,
)
