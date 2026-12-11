package dev.behradhz.meowzix.data.di

import android.content.Context
import androidx.room.Room
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.multibindings.Multibinds
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.behradhz.meowzix.data.db.AudioFeatureDao
import dev.behradhz.meowzix.data.db.DownloadDao
import dev.behradhz.meowzix.data.db.HistoryDao
import dev.behradhz.meowzix.data.db.LibraryDao
import dev.behradhz.meowzix.data.db.LibraryToolsDao
import dev.behradhz.meowzix.data.db.LyricsDao
import dev.behradhz.meowzix.data.db.MIGRATION_1_2
import dev.behradhz.meowzix.data.db.MIGRATION_2_3
import dev.behradhz.meowzix.data.db.MIGRATION_3_4
import dev.behradhz.meowzix.data.db.MIGRATION_4_5
import dev.behradhz.meowzix.data.db.MIGRATION_5_6
import dev.behradhz.meowzix.data.db.MIGRATION_6_7
import dev.behradhz.meowzix.data.db.MIGRATION_7_8
import dev.behradhz.meowzix.data.db.MIGRATION_8_9
import dev.behradhz.meowzix.data.db.MIGRATION_9_10
import dev.behradhz.meowzix.data.db.MIGRATION_10_11
import dev.behradhz.meowzix.data.db.MIGRATION_11_12
import dev.behradhz.meowzix.data.db.MIGRATION_12_13
import dev.behradhz.meowzix.data.db.MIGRATION_13_14
import dev.behradhz.meowzix.data.db.MIGRATION_14_15
import dev.behradhz.meowzix.data.db.MIGRATION_15_16
import dev.behradhz.meowzix.data.db.MIGRATION_16_17
import dev.behradhz.meowzix.data.db.MIGRATION_17_18
import dev.behradhz.meowzix.data.db.MIGRATION_18_19
import dev.behradhz.meowzix.data.db.MIGRATION_19_20
import dev.behradhz.meowzix.data.db.MIGRATION_20_21
import dev.behradhz.meowzix.data.db.MIGRATION_21_22
import dev.behradhz.meowzix.data.db.MIGRATION_22_23
import dev.behradhz.meowzix.data.db.MIGRATION_23_24
import dev.behradhz.meowzix.data.db.MIGRATION_24_25
import dev.behradhz.meowzix.data.db.LoudnessAnalysisDao
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.data.db.PlaylistDao
import dev.behradhz.meowzix.data.db.RecommendationDao
import dev.behradhz.meowzix.data.db.TRACK_SEARCH_DATABASE_CALLBACK
import dev.behradhz.meowzix.data.db.TelegramDao
import dev.behradhz.meowzix.data.db.TelegramSendDao
import dev.behradhz.meowzix.data.db.TrainingSampleDao
import dev.behradhz.meowzix.data.downloads.ResilientDownloadRepository
import dev.behradhz.meowzix.data.history.RoomListeningHistoryRepository
import dev.behradhz.meowzix.data.localmedia.LocalMediaScanner
import dev.behradhz.meowzix.data.localmedia.MediaStoreScanner
import dev.behradhz.meowzix.data.recommendation.AndroidPcmAudioFeatureExtractor
import dev.behradhz.meowzix.data.recommendation.AudioAnalysisAdmission
import dev.behradhz.meowzix.data.recommendation.AudioAnalysisResourcePolicy
import dev.behradhz.meowzix.data.recommendation.AudioFeatureExtractionCoordinator
import dev.behradhz.meowzix.data.recommendation.DataStoreRecommendationFeedbackRepository
import dev.behradhz.meowzix.data.recommendation.ResearchRecommendationRouter
import dev.behradhz.meowzix.domain.recommendation.GenerativeResearchProvider
import dev.behradhz.meowzix.data.recommendation.LocalLinearPersonalizationModel
import dev.behradhz.meowzix.data.recommendation.RoomLoudnessNormalizationRepository
import dev.behradhz.meowzix.data.repository.LocalMusicLibraryRepository
import dev.behradhz.meowzix.data.repository.RoomLibraryToolsRepository
import dev.behradhz.meowzix.data.repository.RoomPlaybackCatalog
import dev.behradhz.meowzix.data.repository.RoomPlaylistRepository
import dev.behradhz.meowzix.data.settings.DataStoreSettingsRepository
import dev.behradhz.meowzix.data.telegram.TdLibRemoteTrackPlaybackResolver
import dev.behradhz.meowzix.data.telegram.TdLibTelegramForwardRepository
import dev.behradhz.meowzix.data.telegram.TdLibTelegramRepository
import dev.behradhz.meowzix.domain.downloads.DownloadRepository
import dev.behradhz.meowzix.domain.history.ListeningHistoryRepository
import dev.behradhz.meowzix.domain.library.LibraryToolsRepository
import dev.behradhz.meowzix.domain.library.MusicLibraryRepository
import dev.behradhz.meowzix.domain.library.PlaylistRepository
import dev.behradhz.meowzix.domain.playback.AudioVisualizerRepository
import dev.behradhz.meowzix.domain.playback.LoudnessNormalizationRepository
import dev.behradhz.meowzix.domain.playback.PlaybackCatalog
import dev.behradhz.meowzix.domain.playback.PlaybackController
import dev.behradhz.meowzix.domain.playback.QueueRepository
import dev.behradhz.meowzix.domain.playback.RemoteTrackPlaybackResolver
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureExtractor
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcousticRepository
import dev.behradhz.meowzix.domain.recommendation.PersonalizationModel
import dev.behradhz.meowzix.domain.recommendation.RecommendationEngine
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackRepository
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.telegram.TelegramForwardRepository
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import dev.behradhz.meowzix.playback.MediaBrowseMixProvider
import dev.behradhz.meowzix.playback.RecommendationMediaBrowseMixProvider
import dev.behradhz.meowzix.playback.AndroidAudioVisualizer
import dev.behradhz.meowzix.playback.ResolvingPlaybackController
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds @Singleton abstract fun bindMusicLibraryRepository(impl: LocalMusicLibraryRepository): MusicLibraryRepository
    @Binds @Singleton abstract fun bindLibraryToolsRepository(impl: RoomLibraryToolsRepository): LibraryToolsRepository
    @Binds @Singleton abstract fun bindPlaybackCatalog(impl: RoomPlaybackCatalog): PlaybackCatalog
    @Binds @Singleton abstract fun bindMediaBrowseMixProvider(impl: RecommendationMediaBrowseMixProvider): MediaBrowseMixProvider
    @Binds @Singleton abstract fun bindPlaybackController(impl: ResolvingPlaybackController): PlaybackController
    @Binds @Singleton abstract fun bindQueueRepository(impl: ResolvingPlaybackController): QueueRepository
    @Binds @Singleton abstract fun bindAudioVisualizerRepository(impl: AndroidAudioVisualizer): AudioVisualizerRepository
    @Binds @Singleton abstract fun bindTelegramRepository(impl: TdLibTelegramRepository): TelegramRepository
    @Binds @Singleton abstract fun bindTelegramForwardRepository(impl: TdLibTelegramForwardRepository): TelegramForwardRepository
    @Binds @Singleton abstract fun bindRemoteTrackPlaybackResolver(impl: TdLibRemoteTrackPlaybackResolver): RemoteTrackPlaybackResolver
    @Binds @Singleton abstract fun bindDownloadRepository(impl: ResilientDownloadRepository): DownloadRepository
    @Binds @Singleton abstract fun bindSettingsRepository(impl: DataStoreSettingsRepository): SettingsRepository
    @Binds @Singleton abstract fun bindFullTrackAcoustics(impl: AudioFeatureExtractionCoordinator): FullTrackAcousticRepository
    @Binds abstract fun bindAudioAnalysisAdmission(impl: AudioAnalysisResourcePolicy): AudioAnalysisAdmission
    @Binds @Singleton abstract fun bindPlaylistRepository(impl: RoomPlaylistRepository): PlaylistRepository
    @Binds @Singleton abstract fun bindListeningHistoryRepository(impl: RoomListeningHistoryRepository): ListeningHistoryRepository
    @Binds @Singleton abstract fun bindRecommendationEngine(impl: ResearchRecommendationRouter): RecommendationEngine
    @Multibinds abstract fun generativeResearchProviders(): Set<GenerativeResearchProvider>
    @Binds @Singleton abstract fun bindRecommendationFeedbackRepository(impl: DataStoreRecommendationFeedbackRepository): RecommendationFeedbackRepository
    @Binds @Singleton abstract fun bindPersonalizationModel(impl: LocalLinearPersonalizationModel): PersonalizationModel
    @Binds @Singleton abstract fun bindAudioFeatureExtractor(impl: AndroidPcmAudioFeatureExtractor): AudioFeatureExtractor
    @Binds @Singleton abstract fun bindLoudnessNormalizationRepository(impl: RoomLoudnessNormalizationRepository): LoudnessNormalizationRepository
    @Binds @Singleton abstract fun bindTrainingScheduler(impl: dev.behradhz.meowzix.data.recommendation.RecommendationWorkScheduler): dev.behradhz.meowzix.domain.recommendation.TrainingScheduler
    @Binds @Singleton abstract fun bindPersonalizationMaintenance(impl: dev.behradhz.meowzix.data.recommendation.LocalPersonalizationMaintenance): dev.behradhz.meowzix.domain.recommendation.PersonalizationMaintenance
    @Binds @Singleton abstract fun bindLocalMediaScanner(impl: MediaStoreScanner): LocalMediaScanner
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): MeowzixDatabase =
        Room.databaseBuilder(context, MeowzixDatabase::class.java, "meowzix.db")
            .addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
                MIGRATION_13_14,
                MIGRATION_14_15,
                MIGRATION_15_16,
                MIGRATION_16_17,
                MIGRATION_17_18,
                MIGRATION_18_19,
                MIGRATION_19_20,
                MIGRATION_20_21,
                MIGRATION_21_22,
                MIGRATION_22_23,
                MIGRATION_23_24,
                MIGRATION_24_25,
            )
            .addCallback(TRACK_SEARCH_DATABASE_CALLBACK)
            .build()

    @Provides fun provideLibraryDao(database: MeowzixDatabase): LibraryDao = database.libraryDao()
    @Provides fun provideLibraryToolsDao(database: MeowzixDatabase): LibraryToolsDao = database.libraryToolsDao()
    @Provides fun provideRecommendationDao(database: MeowzixDatabase): RecommendationDao = database.recommendationDao()
    @Provides fun provideTelegramDao(database: MeowzixDatabase): TelegramDao = database.telegramDao()
    @Provides fun provideTelegramSendDao(database: MeowzixDatabase): TelegramSendDao = database.telegramSendDao()
    @Provides fun provideDownloadDao(database: MeowzixDatabase): DownloadDao = database.downloadDao()
    @Provides fun providePlaylistDao(database: MeowzixDatabase): PlaylistDao = database.playlistDao()
    @Provides fun provideHistoryDao(database: MeowzixDatabase): HistoryDao = database.historyDao()
    @Provides fun provideAudioFeatureDao(database: MeowzixDatabase): AudioFeatureDao = database.audioFeatureDao()
    @Provides fun provideLoudnessAnalysisDao(database: MeowzixDatabase): LoudnessAnalysisDao = database.loudnessAnalysisDao()
    @Provides fun provideTrainingSampleDao(database: MeowzixDatabase): TrainingSampleDao = database.trainingSampleDao()
    @Provides fun provideLyricsDao(database: MeowzixDatabase): LyricsDao = database.lyricsDao()
}
