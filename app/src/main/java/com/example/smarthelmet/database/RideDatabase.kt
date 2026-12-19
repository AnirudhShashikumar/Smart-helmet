package com.example.smarthelmet.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [RideEntity::class, BorrowerGeofence::class],
    version = 5,
    exportSchema = false
)
@TypeConverters(
    PointTypeConverter::class,
    TelemetryHistoryConverter::class,
    GeoPointListConverter::class
)
abstract class RideDatabase : RoomDatabase() {

    abstract fun rideDao(): RideDao

    abstract fun borrowerGeofenceDao(): BorrowerGeofenceDao

    companion object {

        @Volatile
        private var INSTANCE: RideDatabase? = null

        /**
         * Version 2 -> 3
         *
         * Adds the speedHistory column as TEXT.
         *
         * Existing rows receive an empty string, which is converted to
         * emptyList() by TelemetryHistoryConverter.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {

            override fun migrate(
                db: SupportSQLiteDatabase
            ) {
                db.execSQL(
                    "ALTER TABLE ride_history " +
                            "ADD COLUMN speedHistory TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * Version 3 -> 4
         *
         * Adds the borrower_geofences table for custom freeform Borrower Mode.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {

            override fun migrate(
                db: SupportSQLiteDatabase
            ) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `borrower_geofences` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `polygonCoordinates` TEXT NOT NULL,
                        `isActive` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `lastKnownInsideStatus` INTEGER,
                        `lastKnownLat` REAL,
                        `lastKnownLng` REAL,
                        `breachCount` INTEGER NOT NULL DEFAULT 0,
                        `lastBreachAt` INTEGER,
                        `endedAt` INTEGER
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * Version 4 -> 5
         *
         * Adds borrowerName, speedLimitKmh, and alertPhoneNumber to borrower_geofences.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {

            override fun migrate(
                db: SupportSQLiteDatabase
            ) {
                db.execSQL(
                    "ALTER TABLE borrower_geofences ADD COLUMN borrowerName TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE borrower_geofences ADD COLUMN speedLimitKmh INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE borrower_geofences ADD COLUMN alertPhoneNumber TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        fun getDatabase(
            context: Context
        ): RideDatabase {

            return INSTANCE ?: synchronized(this) {

                val instance =
                    Room.databaseBuilder(
                        context.applicationContext,
                        RideDatabase::class.java,
                        "smart_helmet_database"
                    )
                        .addMigrations(
                            MIGRATION_2_3,
                            MIGRATION_3_4,
                            MIGRATION_4_5
                        )
                        /*
                         * Do not use fallbackToDestructiveMigration().
                         *
                         * A missing migration should fail loudly rather
                         * than silently deleting the rider's saved history.
                         */
                        .build()

                INSTANCE = instance

                instance
            }
        }
    }
}
