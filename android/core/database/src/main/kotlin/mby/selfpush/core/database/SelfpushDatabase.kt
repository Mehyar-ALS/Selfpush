package mby.selfpush.core.database

import android.content.Context
import androidx.room3.AutoMigration
import androidx.room3.Database
import androidx.room3.DeleteColumn
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.driver.AndroidSQLiteDriver
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Database(
    entities = [
        PushEntity::class,
        RecipientEntity::class,
        PushLocalEntity::class,
        SyncStateEntity::class,
        OutboxEntity::class,
    ],
    version = 5,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4, spec = DropOpenedState::class),
        AutoMigration(from = 4, to = 5),
    ],
)
abstract class SelfpushDatabase : RoomDatabase() {
    abstract fun inboxDao(): InboxDao

    companion object {
        /** The framework driver needs no native library, so host tests can use it too. */
        fun build(context: Context, name: String?): SelfpushDatabase {
            val builder = if (name == null) {
                Room.inMemoryDatabaseBuilder<SelfpushDatabase>(context)
            } else {
                Room.databaseBuilder<SelfpushDatabase>(context, name)
            }
            return builder.setDriver(AndroidSQLiteDriver()).build()
        }
    }
}

/** Pushes are no longer marked opened: received is the last delivery state. */
@DeleteColumn.Entries(
    DeleteColumn(tableName = "recipients", columnName = "opened_at"),
    DeleteColumn(tableName = "push_local", columnName = "open_pending"),
)
internal class DropOpenedState : AutoMigrationSpec

@Module
@InstallIn(SingletonComponent::class)
internal abstract class DatabaseModule {
    @Binds
    abstract fun inboxStore(store: RoomInboxStore): InboxStore

    companion object {
        @Provides
        @Singleton
        fun database(@ApplicationContext context: Context): SelfpushDatabase =
            SelfpushDatabase.build(context, "selfpush.db")

        @Provides
        fun inboxDao(database: SelfpushDatabase): InboxDao = database.inboxDao()
    }
}
