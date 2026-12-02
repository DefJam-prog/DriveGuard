package com.astrovno.driveguard
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.astrovno.driveguard.data.*
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
@HiltAndroidApp class DriveGuardApplication : Application()
@Module @InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton fun database(@ApplicationContext context: Context): DriveGuardDatabase =
        Room.databaseBuilder(context, DriveGuardDatabase::class.java, "driveguard.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14).build()
    @Provides fun trips(database: DriveGuardDatabase): TripDao = database.trips()
    @Provides fun cameras(database: DriveGuardDatabase): SpeedCameraDao = database.cameras()
    @Provides fun truckRestrictions(database: DriveGuardDatabase): TruckRestrictionDao = database.truckRestrictions()
    @Provides fun osmTruckRestrictions(database: DriveGuardDatabase): OsmTruckRestrictionDao = database.osmTruckRestrictions()

    private val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `speed_cameras` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `latitude` REAL NOT NULL, `longitude` REAL NOT NULL, `type` TEXT NOT NULL, `directionDegrees` INTEGER, `createdAt` INTEGER NOT NULL, `expiresAt` INTEGER)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_speed_cameras_expiresAt` ON `speed_cameras` (`expiresAt`)")
        }
    }
    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // The old mobile-camera TTL was three hours. Extend only still-active rows
            // by the additional three hours so their total lifetime becomes six hours.
            db.execSQL(
                "UPDATE `speed_cameras` SET `expiresAt` = `expiresAt` + 10800000 " +
                    "WHERE `type` = 'MOBILE' AND `expiresAt` IS NOT NULL AND `expiresAt` > ?",
                arrayOf(System.currentTimeMillis())
            )
        }
    }
    private val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `truck_restrictions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `latitude` REAL NOT NULL, `longitude` REAL NOT NULL, `type` TEXT NOT NULL, `value` REAL NOT NULL, `createdAt` INTEGER NOT NULL)")
        }
    }
    private val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `speedLimitKmh` INTEGER")
        }
    }
    private val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `camSamId` INTEGER")
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `camSamType` INTEGER")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_speed_cameras_camSamId` ON `speed_cameras` (`camSamId`)")
        }
    }
    private val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Rebuild to purge bundled CamSam points while preserving user-entered cameras.
            db.execSQL("CREATE TABLE IF NOT EXISTS `speed_cameras_new` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `latitude` REAL NOT NULL, `longitude` REAL NOT NULL, `type` TEXT NOT NULL, `directionDegrees` INTEGER, `createdAt` INTEGER NOT NULL, `expiresAt` INTEGER, `speedLimitKmh` INTEGER, `osmId` INTEGER)")
            db.execSQL("INSERT INTO `speed_cameras_new` (`id`,`latitude`,`longitude`,`type`,`directionDegrees`,`createdAt`,`expiresAt`,`speedLimitKmh`) SELECT `id`,`latitude`,`longitude`,`type`,`directionDegrees`,`createdAt`,`expiresAt`,`speedLimitKmh` FROM `speed_cameras` WHERE `camSamId` IS NULL")
            db.execSQL("DROP TABLE `speed_cameras`")
            db.execSQL("ALTER TABLE `speed_cameras_new` RENAME TO `speed_cameras`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_speed_cameras_expiresAt` ON `speed_cameras` (`expiresAt`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_speed_cameras_osmId` ON `speed_cameras` (`osmId`)")
        }
    }
    private val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `bundledOsm` INTEGER NOT NULL DEFAULT 0")
        }
    }
    private val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `osm_truck_restrictions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `osmWayId` INTEGER NOT NULL, `latitude` REAL NOT NULL, `longitude` REAL NOT NULL, `type` TEXT NOT NULL, `tagKey` TEXT NOT NULL, `rawValue` TEXT NOT NULL, `value` REAL, `roadName` TEXT, `importedAt` INTEGER NOT NULL)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_osm_truck_restrictions_osmWayId_tagKey` ON `osm_truck_restrictions` (`osmWayId`, `tagKey`)")
        }
    }
    private val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_osm_truck_restrictions_latitude_longitude` ON `osm_truck_restrictions` (`latitude`, `longitude`)")
        }
    }
    private val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_speed_cameras_latitude_longitude` ON `speed_cameras` (`latitude`, `longitude`)")
        }
    }
    private val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Shared temporary cameras from the DriveGuard camera server.
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `remoteId` TEXT")
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `verified` INTEGER NOT NULL DEFAULT 1")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_speed_cameras_remoteId` ON `speed_cameras` (`remoteId`)")
        }
    }
    private val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Cameras that drivers reported as non-existent.
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `hidden` INTEGER NOT NULL DEFAULT 0")
        }
    }
    private val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Truck speed limit (OSM maxspeed:hgv); filled by the next snapshot re-import.
            db.execSQL("ALTER TABLE `speed_cameras` ADD COLUMN `truckSpeedLimitKmh` INTEGER")
        }
    }
}
