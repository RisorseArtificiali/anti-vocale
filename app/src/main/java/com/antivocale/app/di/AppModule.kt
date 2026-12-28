package com.antivocale.app.di

import android.content.Context
import com.antivocale.app.data.HuggingFaceApiClient
import com.antivocale.app.data.HuggingFaceAuthManager
import com.antivocale.app.data.HuggingFaceTokenManager
import com.antivocale.app.data.HuggingFaceTokenManagerImpl
import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.PreferencesManagerImpl
import com.antivocale.app.data.RecentModelUse
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShortcutIconStore
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.EXTERNAL_MODELS_DIR_NAME
import com.antivocale.app.data.ExternalModelDeleter
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.catalog.BundledModelCatalog
import com.antivocale.app.ui.appearance.LauncherIconManager
import java.util.concurrent.TimeUnit
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.util.CrashReporter
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.OkHttpClient
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    /**
     * The single process-lifetime scope shared by BridgeApplication,
     * DefaultExternalModelRecordsProvider, HuggingFaceAuthManager and LlmManager
     * (TASK-438 consolidated their four private scopes). No dispatcher: launch
     * sites pass their own, preserving each owner's pre-consolidation execution
     * semantics. Never cancelled (see [ApplicationScope]).
     */
    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + CrashReporter.handler)

    /** The binding behind [IoDispatcher] params; story lives on the qualifier. */
    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @Singleton
    fun provideBundledModelCatalog(@ApplicationContext context: Context): BundledModelCatalog {
        return BundledModelCatalog(context)
    }

    @Provides
    @Singleton
    fun providePreferencesManager(@ApplicationContext context: Context): PreferencesManager {
        return PreferencesManagerImpl(context).apply { initialize() }
    }

    /** TASK-271: the read-media permission probe; on Android 10 detection is
     *  also unavailable (scoped storage blocks the tap path), folded in here
     *  so the coordinator's single conjunction stays one source of truth. */
    @Provides
    @Singleton
    fun provideVoiceNotePermissionChecker(@ApplicationContext context: Context):
        com.antivocale.app.data.VoiceNotePermissionChecker =
        com.antivocale.app.data.VoiceNotePermissionChecker {
            com.antivocale.app.data.VoiceNoteDetectionPermission.detectionAvailable() &&
                com.antivocale.app.data.VoiceNoteDetectionPermission.granted(context)
        }

    /**
     * WhatsApp Business support: one detector + coordinator per voice-note
     * source. Built here rather than injected because both classes take
     * their [com.antivocale.app.data.VoiceNoteSource] as a plain constructor
     * value; the shared collaborators stay the usual singletons.
     */
    @Provides
    @Singleton
    fun provideVoiceNoteDetectionCoordinators(
        @ApplicationContext context: android.content.Context,
        preferencesManager: PreferencesManager,
        treeGrant: com.antivocale.app.data.VoiceNoteTreeGrant,
        autoTranscriber: com.antivocale.app.data.VoiceNoteAutoTranscriber,
        permissionChecker: com.antivocale.app.data.VoiceNotePermissionChecker,
        transcriptionBackendManager: com.antivocale.app.transcription.TranscriptionBackendManager,
        backendRegistry: com.antivocale.app.transcription.BackendRegistry,
        @ApplicationScope applicationScope: CoroutineScope,
    ): com.antivocale.app.data.VoiceNoteDetectionCoordinators =
        com.antivocale.app.data.VoiceNoteDetectionCoordinators(
            com.antivocale.app.data.VoiceNoteSource.entries.associateWith { source ->
                com.antivocale.app.data.VoiceNoteDetectionCoordinator(
                    com.antivocale.app.data.VoiceNoteDetector(applicationScope, context, preferencesManager, source),
                    context,
                    preferencesManager,
                    transcriptionBackendManager,
                    backendRegistry,
                    treeGrant,
                    autoTranscriber,
                    permissionChecker,
                    applicationScope,
                    source,
                )
            })

    @Provides
    @Singleton
    fun providePerAppPreferencesManager(@ApplicationContext context: Context): PerAppPreferencesManager {
        return PerAppPreferencesManager(context)
    }

    @Provides
    @Singleton
    fun provideTranscriptionCalibrator(@ApplicationContext context: Context): TranscriptionCalibrator {
        return TranscriptionCalibrator(context)
    }

    @Provides
    @Singleton
    fun provideShareTargetManager(
        @ApplicationContext context: Context,
        preferencesManager: PreferencesManager,
        backendRegistry: BackendRegistry,
        externalModelStore: ExternalModelStore,
        @ApplicationScope applicationScope: CoroutineScope
    ): ShareTargetManager {
        return ShareTargetManager(
            context,
            preferencesManager,
            backendRegistry,
            externalModelStore,
            applicationScope,
        )
    }

    @Provides
    @Singleton
    fun provideShortcutIconStore(
        @ApplicationContext context: Context,
    ): ShortcutIconStore = ShortcutIconStore(context)

    /**
     * The dynamic share-shortcut manager's recency source (TASK-393): the
     * calibrator's per-model last-use timestamps, which are keyed by backend id.
     * The Room logs table was rejected as the source: it records the GH #45
     * display name, a localized string that cannot be mapped back to a backend
     * after a locale change, while calibration keys parse losslessly.
     */
    @Provides
    @Singleton
    fun provideShareShortcutManager(
        @ApplicationContext context: Context,
        preferencesManager: PreferencesManager,
        backendRegistry: BackendRegistry,
        launcherIconManager: LauncherIconManager,
        shortcutIconStore: ShortcutIconStore,
        transcriptionCalibrator: TranscriptionCalibrator
    ): ShareShortcutManager {
        return ShareShortcutManager(
            context = context,
            preferencesManager = preferencesManager,
            backendRegistry = backendRegistry,
            launcherIconManager = launcherIconManager,
            shortcutIconStore = shortcutIconStore,
            recentUsage = {
                transcriptionCalibrator.getAllProfiles().map { profile ->
                    RecentModelUse(
                        backendId = TranscriptionCalibrator.backendIdOf(profile.modelId),
                        lastUsedAtMillis = profile.lastTimestamp,
                    )
                }
            },
        )
    }

    @Provides
    @Singleton
    fun provideExternalModelStore(preferencesManager: PreferencesManager): ExternalModelStore =
        ExternalModelStore(preferencesManager)

    // TASK-971: the repair's progress seam (see the relay class KDoc).
    @Provides
    @Singleton
    fun provideExternalImportProgressRelay(): com.antivocale.app.data.ExternalImportProgressRelay =
        com.antivocale.app.data.ExternalImportProgressRelay()

    // TASK-974: the shared external-model delete semantics (store row, files,
    // selection resets). No @Inject constructor: ExternalModelStore itself is
    // provided here (the defaulted-lambda Dagger gotcha documented on it).
    @Provides
    @Singleton
    fun provideExternalModelDeleter(
        externalModelStore: ExternalModelStore,
        preferencesManager: PreferencesManager,
    ): ExternalModelDeleter = ExternalModelDeleter(externalModelStore, preferencesManager)

    // TASK-670 (GH #83): the voiceprint store, app-private files only.
    @Provides
    @Singleton
    fun provideSpeakerIdentityStore(
        @ApplicationContext context: Context
    ): com.antivocale.app.transcription.diarization.SpeakerIdentityStore =
        com.antivocale.app.transcription.diarization.SpeakerIdentityStore(
            com.antivocale.app.transcription.diarization.SpeakerIdentityStore.dir(context))

    // TASK-670 simplify F2: the enrollment pipeline behind the Settings
    // file pick; the environment seams (SAF copy, metadata probe, model
    // download, titanet session) close over the app context inside create.
    @Provides
    @Singleton
    fun provideSpeakerEnroller(
        @ApplicationContext context: Context,
        preprocessor: com.antivocale.app.audio.AudioPreprocessor,
        preferencesManager: PreferencesManager,
        store: com.antivocale.app.transcription.diarization.SpeakerIdentityStore,
    ): com.antivocale.app.transcription.diarization.SpeakerEnroller =
        com.antivocale.app.transcription.diarization.SpeakerEnroller.create(
            context = context,
            preprocessor = preprocessor,
            threadCount = { preferencesManager.threadCount.first() },
            store = store,
        )

    @Provides
    @Singleton
    fun provideExternalModelImporter(
        store: ExternalModelStore,
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
    ): com.antivocale.app.data.ExternalModelImportOperations =
        ExternalModelImporter(
            store = store,
            filesRoot = { java.io.File(context.filesDir, EXTERNAL_MODELS_DIR_NAME) },
            repoListing = com.antivocale.app.data.HuggingFaceRepoListing(okHttpClient),
        )

    /**
     * TASK-963: the wiped-import repairer, a singleton because its captured
     * state (dangling candidates, selections) must survive from the startup
     * capture to the notification's Recover tap, minutes or hours later.
     * Provided via @Provides (not @Inject), the [ExternalModelStore]
     * precedent: the reimport lambda parameter is invisible to Dagger.
     */
    @Provides
    @Singleton
    fun provideExternalImportRepairer(
        store: ExternalModelStore,
        preferencesManager: PreferencesManager,
        importer: com.antivocale.app.data.ExternalModelImportOperations,
        deleter: com.antivocale.app.data.ExternalModelDeleter,
        progressRelay: com.antivocale.app.data.ExternalImportProgressRelay,
    ): com.antivocale.app.data.ExternalImportRepairer =
        com.antivocale.app.data.ExternalImportRepairer(
            store,
            preferencesManager,
            deleter = deleter,
            reimport = com.antivocale.app.data.ExternalImportRepairer.reimportFor(importer, progressRelay),
        )

    @Provides
    @Singleton
    fun provideLitertLmUrlImporter(
        okHttpClient: OkHttpClient,
    ): com.antivocale.app.data.LitertLmUrlImporter =
        com.antivocale.app.data.LitertLmUrlImporter(
            com.antivocale.app.data.HuggingFaceRepoListing(okHttpClient))

    @Provides
    @Singleton
    fun provideExternalCatalogRepository(
        preferencesManager: PreferencesManager,
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
    ): com.antivocale.app.data.ExternalCatalogRepository =
        com.antivocale.app.data.ExternalCatalogRepository(
            context = context,
            catalogUrl = { preferencesManager.externalCatalogUrl.first() },
            fetchText = { url ->
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.antivocale.app.data.HuggingFaceRepoListing(okHttpClient).fetchText(url)
                }
            },
        )

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext context: Context): AppDatabase {
        return AppDatabase.getDatabase(context)
    }

    @Provides
    fun provideLogDao(database: AppDatabase): LogDao {
        return database.logDao()
    }

    /** TASK-1037 (GH #190): the resumable-session store rides the same database singleton. */
    @Provides
    fun provideSessionDao(database: AppDatabase): SessionDao {
        return database.sessionDao()
    }

    /** TASK-1122 (GH #190): the transcript-parts spill table's DAO (same singleton). */
    @Provides
    fun provideTranscriptPartDao(database: AppDatabase): com.antivocale.app.data.local.TranscriptPartDao {
        return database.transcriptPartDao()
    }

    @Provides
    @Singleton
    fun provideHuggingFaceTokenManager(@ApplicationContext context: Context): HuggingFaceTokenManager {
        return HuggingFaceTokenManagerImpl(context).apply { initialize() }
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * TASK-1226 slice 3: the revision probe's executor, derived from the
     * shared client (the RevisionProbeClient constructor derives its
     * no-redirect twin through newBuilder, so the pool and timeouts stay
     * shared). Injected into ModelViewModel's constructor seam; the wiring
     * test pins that these are the ONLY production construction sites.
     */
    @Provides
    @Singleton
    fun provideRevisionProbeClient(client: OkHttpClient): com.antivocale.app.data.download.RevisionProbeClient =
        com.antivocale.app.data.download.RevisionProbeClient(client)

    @Provides
    @Singleton
    fun provideHuggingFaceAuthManager(
        @ApplicationContext context: Context,
        tokenManager: HuggingFaceTokenManager,
        apiClient: HuggingFaceApiClient,
        @ApplicationScope scope: CoroutineScope
    ): HuggingFaceAuthManager {
        return HuggingFaceAuthManager(context, tokenManager, apiClient, scope)
    }
}
