package com.sharely.share.data.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [TransferEntity::class],
    version = 2,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun transferDao(): TransferDao

    companion object {
        internal fun open(context: Context) = Room.databaseBuilder(
            context.applicationContext,
            AppDatabase::class.java,
            "sharely.db",
        ).build()
    }
}
