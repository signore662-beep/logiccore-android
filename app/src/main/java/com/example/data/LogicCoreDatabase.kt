package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [KnowledgeItemEntity::class, SatRunEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class LogicCoreDatabase : RoomDatabase() {
    abstract fun dao(): LogicCoreDao

    companion object {
        @Volatile
        private var INSTANCE: LogicCoreDatabase? = null

        fun getInstance(context: Context): LogicCoreDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    LogicCoreDatabase::class.java,
                    "logic_core.db",
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
