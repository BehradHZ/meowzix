package dev.behradhz.meowzix.data.recommendation

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

enum class AudioAnalysisDeferral { BATTERY_SAVER, THERMAL, LOW_MEMORY, LOW_STORAGE }

fun interface AudioAnalysisAdmission {
    fun blockedBy(): AudioAnalysisDeferral?
}

/** Conservative gate for optional acoustic analysis while playback is stable. */
@Singleton
class AudioAnalysisResourcePolicy @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : AudioAnalysisAdmission {
    override fun blockedBy(): AudioAnalysisDeferral? {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power?.isPowerSaveMode == true) return AudioAnalysisDeferral.BATTERY_SAVER
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            power != null && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        ) return AudioAnalysisDeferral.THERMAL

        val memoryManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (memoryManager != null) {
            val memory = ActivityManager.MemoryInfo()
            memoryManager.getMemoryInfo(memory)
            if (memory.lowMemory || memory.availMem < MIN_AVAILABLE_MEMORY_BYTES) return AudioAnalysisDeferral.LOW_MEMORY
        }
        if (StatFs(context.filesDir.absolutePath).availableBytes < MIN_FREE_STORAGE_BYTES) {
            return AudioAnalysisDeferral.LOW_STORAGE
        }
        return null
    }

    companion object {
        const val MIN_AVAILABLE_MEMORY_BYTES = 128L * 1024L * 1024L
        private const val MIN_FREE_STORAGE_BYTES = 128L * 1024L * 1024L
    }
}
