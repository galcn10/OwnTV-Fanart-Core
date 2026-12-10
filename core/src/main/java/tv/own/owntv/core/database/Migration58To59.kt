package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * glcn v58 → v59 (upstream v57 → v58): `local_file_progress`, where the Files section keeps how far a local, WebDAV or
 * Jellyfin file was played. A new table only. Last hop, so it carries [OwnTVDatabase.healSchema] (standing rule).
 */
val GLCN_MIGRATION_58_59 = object : Migration(58, 59) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            """CREATE TABLE IF NOT EXISTS `local_file_progress` (
                `profileId` INTEGER NOT NULL,
                `path` TEXT NOT NULL,
                `sizeBytes` INTEGER NOT NULL,
                `positionMs` INTEGER NOT NULL,
                `durationMs` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`profileId`, `path`),
                FOREIGN KEY(`profileId`) REFERENCES `profiles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )""".trimIndent(),
        )
        OwnTVDatabase.healSchema(connection)
    }
}
