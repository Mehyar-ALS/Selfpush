package mby.selfpush.core.database

import android.content.Context
import androidx.room3.AutoMigration
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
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
    version = 3,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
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
