package com.example.smarthelmet.database

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import com.example.smarthelmet.geofence.GeoPoint

/**
 * Persisted Borrower Mode geofence session.
 *
 * polygonCoordinates stores a closed geographical ring (first == last).
 * lastKnownInsideStatus: true = inside, false = outside, null = awaiting first valid fix.
 */
@Entity(tableName = "borrower_geofences")
data class BorrowerGeofence(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val polygonCoordinates: List<GeoPoint>,
    val isActive: Boolean,
    val createdAt: Long,
    val borrowerName: String = "",
    val speedLimitKmh: Int = 0,
    val alertPhoneNumber: String = "",
    val lastKnownInsideStatus: Boolean? = null,
    val lastKnownLat: Double? = null,
    val lastKnownLng: Double? = null,
    val breachCount: Int = 0,
    val lastBreachAt: Long? = null,
    val endedAt: Long? = null
)

/**
 * Serializes GeoPoint lists as "lng,lat;lng,lat;..." matching PointTypeConverter.
 */
class GeoPointListConverter {
    @TypeConverter
    fun fromGeoPointList(points: List<GeoPoint>?): String {
        if (points.isNullOrEmpty()) return ""
        return points.joinToString(";") { "${it.longitude},${it.latitude}" }
    }

    @TypeConverter
    fun toGeoPointList(data: String?): List<GeoPoint> {
        if (data.isNullOrEmpty()) return emptyList()
        return data.split(";").mapNotNull { entry ->
            val parts = entry.split(",")
            if (parts.size == 2) {
                val lng = parts[0].toDoubleOrNull()
                val lat = parts[1].toDoubleOrNull()
                if (lng != null && lat != null && lng.isFinite() && lat.isFinite()) {
                    GeoPoint(latitude = lat, longitude = lng)
                } else {
                    null
                }
            } else {
                null
            }
        }
    }
}
