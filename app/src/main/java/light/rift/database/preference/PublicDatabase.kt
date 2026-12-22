package light.rift.database.preference

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.matrix.roomigrant.GenerateRoomMigrations
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import light.rift.Key
import light.rift.RiftApp

/**
 * The public key/value store: a single [KeyValuePair] table holding
 * values that must be readable before (and independently of) the main
 * profile database. The file lives in the profile database directory
 * under [Key.DB_PUBLIC]; name, version and journal mode are part of
 * the on-disk contract with existing installs and the `:bg` process,
 * so they stay exactly as they are.
 */
@Database(entities = [KeyValuePair::class], version = 1)
@GenerateRoomMigrations
abstract class PublicDatabase : RoomDatabase() {

    abstract fun keyValuePairDao(): KeyValuePair.Dao

    companion object {

        /** Lazily built process-wide instance. */
        val instance: PublicDatabase by lazy { open() }

        /** The singleton's DAO, for callers that only need the table. */
        val kvPairDao: KeyValuePair.Dao get() = instance.keyValuePairDao()

        private fun open(): PublicDatabase {
            val app = RiftApp.application
            // The database directory is shared with the profile
            // database; make sure it exists before Room opens a file
            // inside it on a fresh install.
            app.getDatabasePath(Key.DB_PROFILE).parentFile?.mkdirs()
            return Room.databaseBuilder(app, PublicDatabase::class.java, Key.DB_PUBLIC)
                .setJournalMode(JournalMode.TRUNCATE)
                .allowMainThreadQueries()
                // UI and :bg processes share this file; invalidation
                // has to cross the process boundary.
                .enableMultiInstanceInvalidation()
                .fallbackToDestructiveMigration()
                .setQueryExecutor { task -> GlobalScope.launch { task.run() } }
                .build()
        }
    }
}
