package mby.selfpush.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.time.Clock
import javax.inject.Singleton
import mby.selfpush.core.model.SignOutReason

@Module
@InstallIn(SingletonComponent::class)
internal abstract class DataModule {
    @Binds
    abstract fun tokenCipher(impl: KeystoreTokenCipher): TokenCipher

    @Binds
    abstract fun keyCipher(impl: KeystoreKeyCipher): KeyCipher

    @Binds
    abstract fun keyRegistration(impl: DeviceKeysRepository): KeyRegistration

    @Binds
    abstract fun deviceTrust(impl: PairingRepository): DeviceTrust

    @Binds
    abstract fun settingsReport(impl: DeviceSettingsReporter): SettingsReport

    @Binds
    abstract fun envelopeReceiver(impl: EncryptedMessages): EnvelopeReceiver

    @Binds
    abstract fun pushEndpointScheduler(impl: WorkManagerPushEndpointScheduler): PushEndpointScheduler

    @Binds
    abstract fun inboxScheduler(impl: WorkManagerInboxScheduler): InboxScheduler

    @Binds
    abstract fun mirrorScheduler(impl: WorkManagerMirrorScheduler): MirrorScheduler

    companion object {
        @Provides
        fun clock(): Clock = Clock.systemUTC()

        @Provides
        @Singleton
        fun outboxFiles(@ApplicationContext context: Context): OutboxFiles = OutboxFiles(File(context.filesDir, "outbox"))

        @Provides
        @Singleton
        fun localState(@ApplicationContext context: Context): DataStore<LocalState> = DataStoreFactory.create(
            serializer = LocalStateSerializer,
            // An unreadable file can't hold a usable credential; start over and say why.
            corruptionHandler = ReplaceFileCorruptionHandler { LocalState(signOutReason = SignOutReason.CREDENTIAL_LOST) },
            produceFile = { context.dataStoreFile("selfpush.json") },
        )
    }
}
