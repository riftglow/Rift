package light.rift.database

import android.util.Log
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.matrix.roomigrant.GenerateRoomMigrations
import light.rift.Key
import light.rift.RiftApp
import light.rift.fmt.KryoConverters
import light.rift.fmt.gson.GsonConverters
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

/**
 * Migration 6 -> 7: remove the four plugin protocols (Trojan-Go, Naive, Mieru, Hysteria v1).
 * Drops the trojanGoBean / mieruBean / naiveBean columns from proxy_entities and deletes
 * every row of the removed types (7 = Trojan-Go, 9 = Naive, 21 = Mieru).
 * Uses table recreation instead of ALTER TABLE ... DROP COLUMN so it works on every
 * SQLite version (DROP COLUMN needs SQLite 3.35+).
 * Hysteria v1 rows (type 15, protocolVersion == 1 inside the Kryo blob) cannot be
 * identified by SQL, so they are deleted at runtime by cleanupRemovedProtocols().
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `proxy_entities_new` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`groupId` INTEGER NOT NULL, `type` INTEGER NOT NULL, " +
                    "`userOrder` INTEGER NOT NULL, `tx` INTEGER NOT NULL, " +
                    "`rx` INTEGER NOT NULL, `status` INTEGER NOT NULL, " +
                    "`ping` INTEGER NOT NULL, `uuid` TEXT NOT NULL, `error` TEXT, " +
                    "`socksBean` BLOB, `httpBean` BLOB, `ssBean` BLOB, " +
                    "`vmessBean` BLOB, `trojanBean` BLOB, `hysteriaBean` BLOB, " +
                    "`tuicBean` BLOB, `sshBean` BLOB, `wgBean` BLOB, " +
                    "`shadowTLSBean` BLOB, `anyTLSBean` BLOB, `chainBean` BLOB, " +
                    "`nekoBean` BLOB, `configBean` BLOB)"
        )
        db.execSQL(
            "INSERT INTO `proxy_entities_new` " +
                    "(`id`, `groupId`, `type`, `userOrder`, `tx`, `rx`, `status`, `ping`, `uuid`, `error`, " +
                    "`socksBean`, `httpBean`, `ssBean`, `vmessBean`, `trojanBean`, `hysteriaBean`, `tuicBean`, " +
                    "`sshBean`, `wgBean`, `shadowTLSBean`, `anyTLSBean`, `chainBean`, `nekoBean`, `configBean`) " +
                    "SELECT `id`, `groupId`, `type`, `userOrder`, `tx`, `rx`, `status`, `ping`, `uuid`, `error`, " +
                    "`socksBean`, `httpBean`, `ssBean`, `vmessBean`, `trojanBean`, `hysteriaBean`, `tuicBean`, " +
                    "`sshBean`, `wgBean`, `shadowTLSBean`, `anyTLSBean`, `chainBean`, `nekoBean`, `configBean` " +
                    "FROM `proxy_entities` WHERE `type` NOT IN (7, 9, 21)"
        )
        db.execSQL("DROP TABLE IF EXISTS `proxy_entities`")
        db.execSQL("ALTER TABLE `proxy_entities_new` RENAME TO `proxy_entities`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `groupId` ON `proxy_entities` (`groupId`)")
    }
}

/**
 * Migration 7 -> 8: remove NekoBean (TYPE_NEKO = 999, dead plugin holder).
 * Drops the nekoBean column from proxy_entities and deletes every row of
 * type 999. NekoBean only ever held plugin-protocol data (plgId /
 * protocolId / sharedStorage); all four plugin protocols were removed in
 * 0.2.29 -6, so no new NekoBean can be created and displayType() was
 * already "invalid". Uses table recreation like MIGRATION_6_7 (DROP COLUMN
 * needs SQLite 3.35+).
 */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `proxy_entities_new` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`groupId` INTEGER NOT NULL, `type` INTEGER NOT NULL, " +
                    "`userOrder` INTEGER NOT NULL, `tx` INTEGER NOT NULL, " +
                    "`rx` INTEGER NOT NULL, `status` INTEGER NOT NULL, " +
                    "`ping` INTEGER NOT NULL, `uuid` TEXT NOT NULL, `error` TEXT, " +
                    "`socksBean` BLOB, `httpBean` BLOB, `ssBean` BLOB, " +
                    "`vmessBean` BLOB, `trojanBean` BLOB, `hysteriaBean` BLOB, " +
                    "`tuicBean` BLOB, `sshBean` BLOB, `wgBean` BLOB, " +
                    "`shadowTLSBean` BLOB, `anyTLSBean` BLOB, `chainBean` BLOB, " +
                    "`configBean` BLOB)"
        )
        db.execSQL(
            "INSERT INTO `proxy_entities_new` " +
                    "(`id`, `groupId`, `type`, `userOrder`, `tx`, `rx`, `status`, `ping`, `uuid`, `error`, " +
                    "`socksBean`, `httpBean`, `ssBean`, `vmessBean`, `trojanBean`, `hysteriaBean`, `tuicBean`, " +
                    "`sshBean`, `wgBean`, `shadowTLSBean`, `anyTLSBean`, `chainBean`, `configBean`) " +
                    "SELECT `id`, `groupId`, `type`, `userOrder`, `tx`, `rx`, `status`, `ping`, `uuid`, `error`, " +
                    "`socksBean`, `httpBean`, `ssBean`, `vmessBean`, `trojanBean`, `hysteriaBean`, `tuicBean`, " +
                    "`sshBean`, `wgBean`, `shadowTLSBean`, `anyTLSBean`, `chainBean`, `configBean` " +
                    "FROM `proxy_entities` WHERE `type` NOT IN (999)"
        )
        db.execSQL("DROP TABLE IF EXISTS `proxy_entities`")
        db.execSQL("ALTER TABLE `proxy_entities_new` RENAME TO `proxy_entities`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `groupId` ON `proxy_entities` (`groupId`)")
    }
}

/**
 * Migration 8 -> 9: add Snell protocol (TYPE_SNELL = 24).
 * Adds the snellBean column to proxy_entities. Plain ADD COLUMN: the
 * column is nullable, so existing rows are untouched.
 */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `snellBean` BLOB")
    }
}

/**
 * Migration 9 -> 10: add downloadSpeed (bytes/s) for per-node download test.
 * Plain ADD COLUMN with DEFAULT 0: existing rows get 0 (no speed measured).
 */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `downloadSpeed` INTEGER NOT NULL DEFAULT 0")
    }
}

/**
 * Migration 10 -> 11: add frontProxyId (ShadowTLS Tier 2 node-level front
 * proxy). Plain ADD COLUMN with DEFAULT 0: existing rows get 0 (no front).
 */
val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `frontProxyId` INTEGER NOT NULL DEFAULT 0")
    }
}

/**
 * Migration 11 -> 12: add dnsServer (per-node DNS). Plain ADD COLUMN with
 * DEFAULT '': existing rows get "" (follow global DNS).
 */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `dnsServer` TEXT NOT NULL DEFAULT ''")
    }
}

/**
 * Migration 12 -> 13: add family (service map). Plain ADD COLUMN with
 * DEFAULT '': existing rows get "" (ordinary custom rules).
 */
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `rules` ADD COLUMN `family` TEXT NOT NULL DEFAULT ''")
    }
}

/**
 * Migration 13 -> 14: add MASQUE protocol (TYPE_MASQUE = 25, 第 6 批).
 * Adds the masqueBean column to proxy_entities. Plain ADD COLUMN: the
 * column is nullable, so existing rows are untouched.
 */
val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `masqueBean` BLOB")
    }
}

/**
 * Migration 14 -> 15: add NaiveProxy protocol (TYPE_NAIVE = 26, 321).
 * Adds the naiveBean column to proxy_entities. Plain ADD COLUMN: the
 * column is nullable, so existing rows are untouched. (The retired
 * plugin-era naiveBean column was dropped in 6 -> 7; this is a new
 * column for the native sing-box naive outbound.)
 */
val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `naiveBean` BLOB")
    }
}

/**
 * Migration 15 -> 16: add Sudoku v1 protocol (TYPE_SUDOKU = 27, 337).
 * Adds the sudokuBean column to proxy_entities. Plain ADD COLUMN: the
 * column is nullable, so existing rows are untouched.
 */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `proxy_entities` ADD COLUMN `sudokuBean` BLOB")
    }
}

@Database(
    entities = [ProxyGroup::class, ProxyEntity::class, RuleEntity::class],
    version = 16,
    autoMigrations = [
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6)
    ]
)
@TypeConverters(value = [KryoConverters::class, GsonConverters::class])
@GenerateRoomMigrations
abstract class RiftDatabase : RoomDatabase() {

    abstract fun groupDao(): ProxyGroup.Dao
    abstract fun proxyDao(): ProxyEntity.Dao
    abstract fun rulesDao(): RuleEntity.Dao

    companion object {
        @OptIn(DelicateCoroutinesApi::class)
        @Suppress("EXPERIMENTAL_API_USAGE")
        val instance by lazy { openDatabase() }

        val groupDao get() = instance.groupDao()
        val proxyDao get() = instance.proxyDao()
        val rulesDao get() = instance.rulesDao()

        private fun openDatabase(): RiftDatabase {
            ensureDatabaseDirectory()
            val db = Room.databaseBuilder(
                RiftApp.application, RiftDatabase::class.java, Key.DB_PROFILE
            )
//                .addMigrations(*RiftDatabase_Migrations.build())
                .addMigrations(MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16)
                .setJournalMode(JournalMode.TRUNCATE)
                .allowMainThreadQueries()
                .enableMultiInstanceInvalidation()
                .setQueryExecutor { GlobalScope.launch { it.run() } }
                .build()
            cleanupRemovedProtocols(db)
            // 自愈重复的未分组种子组（2026-12-09，168）：空库并发建组与
            // 合并恢复都可能留下多个种子组，分组页会显示两张“未分组”。
            // 幂等、同步跑在 UI 读库之前；失败只记日志，不挡开库。
            try {
                GroupManager.dedupUngroupedGroups(db)
            } catch (e: Exception) {
                Log.w("RiftDatabase", "dedupUngroupedGroups failed", e)
            }
            return db
        }

        /**
         * Runtime cleanup for rows the SQL migration cannot identify: old Hysteria v1
         * nodes (type 15, protocolVersion == 1 stored inside the Kryo blob). A v1 row
         * would crash outbound building (HysteriaFmt now requires protocolVersion == 2),
         * so it is deleted on first launch after the upgrade. Also defensively deletes
         * any row of the removed plugin types (7, 9, 21) that somehow survived the
         * migration. Idempotent: after the first run there is nothing left to delete.
         * Runs synchronously here so the rows are gone before any UI reads the node list.
         */
        private fun cleanupRemovedProtocols(db: RiftDatabase) {
            try {
                val dao = db.proxyDao()
                val removed = dao.getAll().filter { entity ->
                    (entity.type == ProxyEntity.TYPE_HYSTERIA &&
                            entity.hysteriaBean?.protocolVersion == 1) ||
                            entity.type == 7 || entity.type == 9 || entity.type == 21
                }
                if (removed.isNotEmpty()) {
                    dao.deleteProxy(removed)
                    Log.i("RiftDatabase", "Removed ${removed.size} node(s) of deleted protocols")
                }
            } catch (e: Exception) {
                Log.w("RiftDatabase", "cleanupRemovedProtocols failed", e)
            }
        }

        private fun ensureDatabaseDirectory() {
            RiftApp.application.getDatabasePath(Key.DB_PROFILE).parentFile?.mkdirs()
        }
    }
}
