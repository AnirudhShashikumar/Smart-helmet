package com.example.smarthelmet.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlin.jvm.JvmSuppressWildcards

@Dao
@JvmSuppressWildcards
interface BorrowerGeofenceDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGeofence(geofence: BorrowerGeofence): Long

    @Query("SELECT * FROM borrower_geofences WHERE isActive = 1 ORDER BY createdAt DESC LIMIT 1")
    suspend fun getActiveGeofence(): BorrowerGeofence?

    @Query("SELECT * FROM borrower_geofences ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestGeofence(): BorrowerGeofence?

    @Query("UPDATE borrower_geofences SET isActive = 0, endedAt = :endedAt WHERE isActive = 1")
    suspend fun deactivateAll(endedAt: Long): Int

    @Query(
        "UPDATE borrower_geofences " +
            "SET lastKnownInsideStatus = :insideStatus, " +
            "lastKnownLat = :lat, " +
            "lastKnownLng = :lng, " +
            "breachCount = :breachCount, " +
            "lastBreachAt = :lastBreachAt " +
            "WHERE id = :id"
    )
    suspend fun updateStatus(
        id: Long,
        insideStatus: Boolean?,
        lat: Double?,
        lng: Double?,
        breachCount: Int,
        lastBreachAt: Long?
    ): Int
}
