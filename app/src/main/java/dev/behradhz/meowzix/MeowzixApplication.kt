package dev.behradhz.meowzix

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import dev.behradhz.meowzix.data.downloads.ManagedStorageManager
import dev.behradhz.meowzix.data.downloads.ResilientDownloadRepository
import dev.behradhz.meowzix.data.recommendation.SmartOutcomeAdaptationObserver
import dev.behradhz.meowzix.domain.telegram.TelegramForwardRepository
import dev.behradhz.meowzix.playback.SmartQueueLiveAdapter
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@HiltAndroidApp
class MeowzixApplication : Application() {
    @Inject lateinit var telegramForwardRepository: TelegramForwardRepository
    @Inject lateinit var resilientDownloadRepository: ResilientDownloadRepository
    @Inject lateinit var personalizationTrainer: dev.behradhz.meowzix.data.recommendation.PersonalizationTrainer
    @Inject lateinit var managedStorageManager: ManagedStorageManager
    @Inject lateinit var smartQueueLiveAdapter: SmartQueueLiveAdapter
    @Inject lateinit var smartOutcomeAdaptationObserver: SmartOutcomeAdaptationObserver
    @Inject lateinit var researchStudy: dev.behradhz.meowzix.data.recommendation.ResearchStudy

    @Inject lateinit var automaticTrackDeduplicator: dev.behradhz.meowzix.data.repository.AutomaticTrackDeduplicator

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        telegramForwardRepository.initialize()
        resilientDownloadRepository.initialize()
        personalizationTrainer.refreshIfStale()
        smartQueueLiveAdapter.initialize()
        smartOutcomeAdaptationObserver.initialize()
        automaticTrackDeduplicator.initialize()
        applicationScope.launch {
            try { researchStudy.prepareAssignment() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* Research assignment must not prevent startup. */ }
        }
        applicationScope.launch {
            managedStorageManager.reconcileAndEnforceBudget()
        }
    }
}
