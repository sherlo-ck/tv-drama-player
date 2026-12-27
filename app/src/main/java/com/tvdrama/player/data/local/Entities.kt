package com.tvdrama.player.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "watch_history")
data class WatchHistoryEntity(
    @PrimaryKey val seriesId: String,
    val sourceId: String,
    val seriesJson: String,
    val episodeIndex: Int,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long
)

@Entity(tableName = "favorite_series")
data class FavoriteEntity(
    @PrimaryKey val seriesId: String,
    val sourceId: String,
    val seriesJson: String,
    val createdAt: Long
)

@Entity(tableName = "source_config")
data class SourceConfigEntity(
    @PrimaryKey val id: String,
    val name: String,
    val type: String,
    val endpoint: String,
    val enabled: Boolean,
    val updatedAt: Long
)
