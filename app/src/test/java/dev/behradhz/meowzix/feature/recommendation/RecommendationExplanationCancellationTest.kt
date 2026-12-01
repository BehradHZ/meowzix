package dev.behradhz.meowzix.feature.recommendation

import dev.behradhz.meowzix.domain.history.TimeBucket
import dev.behradhz.meowzix.domain.library.MusicLibraryRepository
import dev.behradhz.meowzix.domain.playback.*
import dev.behradhz.meowzix.domain.recommendation.*
import dev.behradhz.meowzix.domain.settings.*
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecommendationExplanationCancellationTest {
    // Unused repositories reject unexpected calls: this test exercises the real ViewModel's
    // request lifetime and never touches a database, model, or global diagnostic report.
    private inline fun <reified T> dependency(crossinline call: (String) -> Any? = { error("Unexpected call: $it") }): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> call(method.name) } as T

    @Test fun closingDetailsAndClosingWhyCancelTheirOwnWorkWithoutPublishing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            var started = 0
            var cancelled = 0
            val engine = object : RecommendationEngine {
                override suspend fun sections(currentTrackId: UUID?, seed: Long) = error("Unexpected ranking")
                override suspend fun continueTheVibe(anchorTrackId: UUID, limit: Int) = error("Unexpected mix")
                override suspend fun whyThisSong(trackId: UUID) = error("Unexpected reason lookup")
                override suspend fun generate(allowedTrackIds: List<UUID>?, currentTrackId: UUID?, timeBucket: TimeBucket, seed: Long) =
                    error("Unexpected queue generation")
                override suspend fun assessTrack(trackId: UUID): RecommendationDecisionSnapshot? {
                    started++
                    try { awaitCancellation() } finally { cancelled++ }
                }
            }
            val vm = RecommendationActionsViewModel(
                engine, dependency<MusicLibraryRepository> { method ->
                    check(method == "trackById"); null
                }, dependency<QueueRepository> { method ->
                    check(method == "getQueueState"); MutableStateFlow(QueueState())
                }, dependency<RecommendationFeedbackRepository>(), dependency<PersonalizationMaintenance>(),
                dependency<SettingsRepository> { method ->
                    check(method == "getRecommendationPreferenceSettings")
                    flowOf(RecommendationPreferenceSettings())
                }, ProgressiveQueue(), dependency<PersonalizationModel>(),
            )
            vm.why(UUID.randomUUID(), listOf(RecommendationReason.FAVORITE), inlineMenu = true)
            runCurrent()
            assertFalse(vm.state.value.loading)
            assertEquals(0, started)
            vm.openInsights()
            runCurrent()
            assertEquals(1, started)
            vm.closeInlineInsights()
            runCurrent()
            assertEquals(1, cancelled)
            assertFalse(vm.state.value.showInsights)
            assertNull(vm.state.value.insightsText)
            vm.openInsights()
            runCurrent()
            assertEquals(2, started)
            vm.dismiss()
            runCurrent()
            assertEquals(2, cancelled)
            assertNull(vm.state.value.trackId)
            assertNull(vm.state.value.insightsText)
            vm.why(UUID.randomUUID(), inlineMenu = true)
            runCurrent()
            assertEquals(3, started)
            vm.dismiss()
            runCurrent()
            assertEquals(3, cancelled)
            assertNull(vm.state.value.trackId)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
