package com.example.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.data.model.DownloadItem
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun getAllDownloads(): Flow<List<DownloadItem>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDownload(item: DownloadItem)

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getDownloadById(id: String): DownloadItem?

    @Query("SELECT * FROM downloads WHERE mediaId = :mediaId AND url = :url AND status IN ('PENDING', 'DOWNLOADING', 'PAUSED') ORDER BY createdAt DESC LIMIT 1")
    suspend fun getResumableDownloadForMedia(mediaId: String, url: String): DownloadItem?

    @Query("SELECT * FROM downloads WHERE mediaId LIKE 'telegram:%' OR url LIKE 'telegram://%'")
    suspend fun getTelegramDownloads(): List<DownloadItem>

    @Query("SELECT * FROM downloads")
    suspend fun getAllDownloadsSnapshot(): List<DownloadItem>

    @Query("DELETE FROM downloads WHERE mediaId LIKE 'telegram:%' OR url LIKE 'telegram://%'")
    suspend fun deleteTelegramDownloads()

    @Update
    suspend fun updateDownload(item: DownloadItem)

    @Query("UPDATE downloads SET status = :status, progressPercent = :progressPercent, downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, localPath = :localPath WHERE id = :id")
    suspend fun updateProgress(
        id: String,
        status: String,
        progressPercent: Int,
        downloadedBytes: Long,
        totalBytes: Long,
        localPath: String
    )

    @Query("UPDATE downloads SET etag = :etag, lastModified = :lastModified WHERE id = :id")
    suspend fun updateValidators(id: String, etag: String, lastModified: String)

    @Delete
    suspend fun deleteDownload(item: DownloadItem)

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: String)
}
