package com.exapps.velox.core.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.exapps.velox.core.data.local.entity.AlbumEntity
import com.exapps.velox.core.data.local.entity.ArtistEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AlbumDao {
    @Query("SELECT * FROM albums ORDER BY title COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<AlbumEntity>>

    @Query("SELECT * FROM albums WHERE id = :id")
    suspend fun getById(id: Long): AlbumEntity?

    // REPLACE is safe here (unlike media_items, B04): no entity declares a
    // foreign key to albums, so replacing a row can never cascade-delete.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(albums: List<AlbumEntity>)

    /** B05 (audit v1.11): stale-id computation happens in the caller (see
     * MediaItemDao.getAllIds) so deletions can be chunked to ≤900 ids. */
    @Query("SELECT id FROM albums")
    suspend fun getAllIds(): List<Long>

    @Query("DELETE FROM albums WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

@Dao
interface ArtistDao {
    @Query("SELECT * FROM artists ORDER BY name COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<ArtistEntity>>

    @Query("SELECT * FROM artists WHERE id = :id")
    suspend fun getById(id: Long): ArtistEntity?

    // REPLACE is safe here (unlike media_items, B04): no entity declares a
    // foreign key to artists, so replacing a row can never cascade-delete.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(artists: List<ArtistEntity>)

    /** B05 (audit v1.11): stale-id computation happens in the caller (see
     * MediaItemDao.getAllIds) so deletions can be chunked to ≤900 ids. */
    @Query("SELECT id FROM artists")
    suspend fun getAllIds(): List<Long>

    @Query("DELETE FROM artists WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}
