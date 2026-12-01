package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [SavedAnime::class, HistoryAnime::class], version = 2, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun savedAnimeDao(): SavedAnimeDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Migrasi non-destruktif dari skema versi 1 ke versi 2:
         * menambahkan indeks `timestamp` untuk mempercepat kueri pengurutan favorit & riwayat.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_saved_animes_timestamp` ON `saved_animes` (`timestamp`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_animes_timestamp` ON `history_animes` (`timestamp`)")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "anime_database"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
