package com.tvdrama.player.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DramaDao {
    // 观看历史与进度
    @Query("SELECT * FROM watch_history ORDER BY updatedAt DESC LIMIT :limit")
    fun observeHistory(limit: Int = 50): Flow<List<WatchHistoryEntity>>

    @Query("SELECT * FROM watch_history WHERE seriesId = :seriesId LIMIT 1")
    suspend fun getHistory(seriesId: String): WatchHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(entity: WatchHistoryEntity)

    @Query("DELETE FROM watch_history WHERE seriesId = :seriesId")
    suspend fun deleteHistory(seriesId: String)

    @Query("DELETE FROM watch_history")
    suspend fun clearHistory()

    // 追剧收藏
    @Query("SELECT * FROM favorite_series ORDER BY createdAt DESC")
    fun observeFavorites(): Flow<List<FavoriteEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM favorite_series WHERE seriesId = :seriesId)")
    fun observeIsFavorite(seriesId: String): Flow<Boolean>

    @Query("SELECT EXISTS(SELECT 1 FROM favorite_series WHERE seriesId = :seriesId)")
    suspend fun isFavorite(seriesId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFavorite(entity: FavoriteEntity)

    @Query("DELETE FROM favorite_series WHERE seriesId = :seriesId")
    suspend fun deleteFavorite(seriesId: String)

    // 可插拔片源配置
    @Query("SELECT * FROM source_config ORDER BY updatedAt DESC")
    fun observeSources(): Flow<List<SourceConfigEntity>>

    @Query("SELECT * FROM source_config WHERE enabled = 1 ORDER BY updatedAt DESC")
    suspend fun getEnabledSources(): List<SourceConfigEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSource(entity: SourceConfigEntity)

    @Query("DELETE FROM source_config WHERE id = :id")
    suspend fun deleteSource(id: String)
}
