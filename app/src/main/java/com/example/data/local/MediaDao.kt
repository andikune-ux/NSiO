package com.example.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.example.data.model.MediaItem
import com.example.data.model.MediaRefreshPolicy
import kotlinx.coroutines.flow.Flow

@Dao
interface MediaDao {
    // Read large profile catalogs in bounded CursorWindow-sized batches. The
    // transaction keeps every page on the same database snapshot and preserves
    // the existing createdAt DESC ordering without dropping older media.
    @Query("SELECT COUNT(*) FROM media_items WHERE profileId = :profileId")
    suspend fun countMediaForProfile(profileId: String): Int

    @Query("SELECT * FROM media_items WHERE profileId = :profileId ORDER BY createdAt DESC, id ASC LIMIT :limit OFFSET :offset")
    suspend fun getMediaForProfilePage(profileId: String, limit: Int, offset: Int): List<MediaItem>

    @Transaction
    suspend fun getMediaForProfileBatched(profileId: String): List<MediaItem> {
        val allItems = ArrayList<MediaItem>()
        val batchSize = 128
        var offset = 0
        while (true) {
            val page = getMediaForProfilePage(profileId, batchSize, offset)
            allItems.addAll(page)
            if (page.size < batchSize) break
            offset += page.size
        }
        return allItems
    }

    @Query("SELECT * FROM media_items WHERE profileId = :profileId AND sourceType = :sourceType ORDER BY createdAt DESC")
    fun getMediaBySource(profileId: String, sourceType: String): Flow<List<MediaItem>>

    @Query("SELECT * FROM media_items WHERE profileId = :profileId AND pluginId = :pluginId ORDER BY createdAt DESC")
    fun getMediaByPlugin(profileId: String, pluginId: String): Flow<List<MediaItem>>

    @Query("SELECT * FROM media_items WHERE profileId = :profileId AND repositoryId = :repositoryId ORDER BY createdAt DESC")
    fun getMediaByRepository(profileId: String, repositoryId: String): Flow<List<MediaItem>>

    @Query("SELECT COUNT(*) FROM media_items WHERE profileId = :profileId AND pluginId = :pluginId")
    suspend fun countCloudStreamCatalog(profileId: String, pluginId: String): Int

    @Query("SELECT * FROM media_items WHERE profileId = :profileId AND pluginId = :pluginId ORDER BY createdAt DESC, id ASC LIMIT :limit OFFSET :offset")
    suspend fun getCloudStreamCatalogPage(profileId: String, pluginId: String, limit: Int, offset: Int): List<MediaItem>

    @Transaction
    suspend fun getCloudStreamCatalog(profileId: String, pluginId: String): List<MediaItem> =
        readAllPages(
            total = countCloudStreamCatalog(profileId, pluginId),
            load = { limit, offset -> getCloudStreamCatalogPage(profileId, pluginId, limit, offset) }
        )

    @Query("SELECT * FROM media_items WHERE profileId = :profileId ORDER BY createdAt DESC, id ASC LIMIT :limit OFFSET :offset")
    suspend fun getMediaListForProfilePage(profileId: String, limit: Int, offset: Int): List<MediaItem>

    @Transaction
    suspend fun getMediaListForProfile(profileId: String): List<MediaItem> =
        readAllPages(
            total = countMediaForProfile(profileId),
            load = { limit, offset -> getMediaListForProfilePage(profileId, limit, offset) }
        )

    @Query("SELECT COUNT(*) FROM media_items")
    suspend fun countAllMedia(): Int

    @Query("SELECT * FROM media_items ORDER BY id ASC LIMIT :limit OFFSET :offset")
    suspend fun getAllMediaPage(limit: Int, offset: Int): List<MediaItem>

    @Transaction
    suspend fun getAllMediaList(): List<MediaItem> =
        readAllPages(
            total = countAllMedia(),
            load = { limit, offset -> getAllMediaPage(limit, offset) }
        )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMedia(item: MediaItem)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<MediaItem>)

    @Update
    suspend fun updateMedia(item: MediaItem)

    @Query("UPDATE media_items SET thumbnailUrl = :thumbnailUrl WHERE id = :id")
    suspend fun updateThumbnailUrl(id: String, thumbnailUrl: String)

    @Query("UPDATE media_items SET availabilityStatus = :status WHERE id = :id")
    suspend fun updateAvailabilityStatus(id: String, status: String)

    @Query("UPDATE media_items SET thumbnailUrl = '' WHERE thumbnailUrl LIKE 'file:%/telegram/%'")
    suspend fun clearTelegramCachedThumbnails()

    @Query("UPDATE media_items SET progressMs = :progressMs, lastWatchedAt = CASE WHEN :progressMs > 0 THEN :watchedAt ELSE lastWatchedAt END WHERE id = :id")
    suspend fun updateProgress(id: String, progressMs: Long, watchedAt: Long = System.currentTimeMillis())

    @Query("UPDATE media_items SET progressMs = :progressMs, durationMs = CASE WHEN :durationMs > 0 THEN :durationMs ELSE durationMs END, lastWatchedAt = CASE WHEN :progressMs > 0 THEN :watchedAt ELSE lastWatchedAt END WHERE id = :id")
    suspend fun updatePlaybackState(id: String, progressMs: Long, durationMs: Long, watchedAt: Long = System.currentTimeMillis())

    @Query("UPDATE media_items SET durationMs = :durationMs WHERE id = :id AND durationMs <= 0 AND :durationMs > 0")
    suspend fun updateDurationIfMissing(id: String, durationMs: Long)

    @Delete
    suspend fun deleteMedia(item: MediaItem)

    @Query("DELETE FROM media_items WHERE id = :id")
    suspend fun deleteMediaById(id: String)

    @Query("DELETE FROM media_items WHERE profileId = :profileId")
    suspend fun clearProfileMedia(profileId: String)

    @Query("SELECT * FROM media_items WHERE playlistId = :playlistId ORDER BY createdAt DESC, id ASC LIMIT :limit OFFSET :offset")
    suspend fun getPlaylistItemsPage(playlistId: String, limit: Int, offset: Int): List<MediaItem>

    @Transaction
    suspend fun getPlaylistItems(playlistId: String): List<MediaItem> =
        readAllPages(
            total = countForPlaylist(playlistId),
            load = { limit, offset -> getPlaylistItemsPage(playlistId, limit, offset) }
        )

    @Query("DELETE FROM media_items WHERE playlistId = :playlistId")
    suspend fun clearPlaylist(playlistId: String)

    @Query("DELETE FROM media_items WHERE profileId = :profileId AND pluginId = :pluginId")
    suspend fun clearCloudStreamCatalog(profileId: String, pluginId: String)

    @Transaction
    suspend fun replaceCloudStreamCatalog(profileId: String, pluginId: String, items: List<MediaItem>) {
        require(items.all { it.profileId == profileId && it.pluginId == pluginId }) {
            "Identitas katalog CloudStream tidak konsisten."
        }
        clearCloudStreamCatalog(profileId, pluginId)
        if (items.isNotEmpty()) insertAll(items)
    }

    @Transaction
    suspend fun replacePlaylist(playlistId: String, items: List<MediaItem>) {
        require(items.all { it.playlistId == playlistId }) {
            "Identitas playlist tidak konsisten."
        }
        val existing = getPlaylistItems(playlistId)
        val merged = MediaRefreshPolicy.mergePlaylist(existing, items)
        clearPlaylist(playlistId)
        if (merged.isNotEmpty()) insertAll(merged)
    }

    @Query("DELETE FROM media_items WHERE UPPER(sourceType) LIKE 'TELEGRAM%' OR url LIKE 'telegram://%' OR playlistId IN (SELECT id FROM source_playlists WHERE UPPER(sourceType) LIKE 'TELEGRAM%')")
    suspend fun deleteTelegramAccountEntries()

    @Query("SELECT COUNT(*) FROM media_items WHERE playlistId = :playlistId")
    suspend fun countForPlaylist(playlistId: String): Int

    @Query("SELECT COUNT(*) FROM media_items WHERE url = :url AND id != :excludedId")
    suspend fun countOtherReferencesToUrl(url: String, excludedId: String): Int

    @Query("SELECT COUNT(*) FROM media_items WHERE thumbnailUrl = :thumbnailUrl AND id != :excludedId")
    suspend fun countOtherReferencesToThumbnail(thumbnailUrl: String, excludedId: String): Int

    @Query("SELECT COUNT(*) FROM media_items WHERE url = :url AND playlistId != :excludedPlaylistId")
    suspend fun countReferencesOutsidePlaylist(url: String, excludedPlaylistId: String): Int

    @Query("SELECT COUNT(*) FROM media_items WHERE thumbnailUrl = :thumbnailUrl AND playlistId != :excludedPlaylistId")
    suspend fun countThumbnailReferencesOutsidePlaylist(thumbnailUrl: String, excludedPlaylistId: String): Int
}

// Keep each cursor well below CursorWindow's ~2MB shared limit.
private const val MEDIA_PAGE_SIZE = 150

private suspend fun readAllPages(
    total: Int,
    load: suspend (limit: Int, offset: Int) -> List<MediaItem>
): List<MediaItem> {
    if (total <= 0) return emptyList()
    val result = ArrayList<MediaItem>(total)
    var offset = 0
    while (offset < total) {
        val page = load(MEDIA_PAGE_SIZE, offset)
        if (page.isEmpty()) break
        result.addAll(page)
        offset += page.size
        if (page.size < MEDIA_PAGE_SIZE) break
    }
    // The total can change between pages; dedupe by primary key to be safe.
    return result.distinctBy { it.id }
}
