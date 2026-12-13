package dev.behradhz.meowzix.data.downloads

import android.app.ActivityManager
import android.content.Context
import android.content.Intent

/** Home/screen-off leaves the main task in Recents. A removed task must not start offline work. */
internal object MainDownloadTask {
    @Volatile private var explicitlyRemoved = false

    fun markRemoved() { explicitlyRemoved = true }
    fun markOpened() { explicitlyRemoved = false }

    fun isMainComponent(className: String?): Boolean {
        val name = className?.substringAfterLast('.') ?: return false
        return name == "MainActivity" || name.startsWith("LauncherIcon")
    }

    fun isPresent(context: Context): Boolean {
        if (explicitlyRemoved) return false
        val manager = context.getSystemService(ActivityManager::class.java) ?: return true
        // The system can remove a task between listing it and reading taskInfo.
        return runCatching {
            manager.appTasks.any { task ->
                runCatching {
                    val info = task.taskInfo
                    val base = info.baseIntent
                    (base.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) == 0 &&
                        (isMainComponent(base.component?.className) ||
                            isMainComponent(info.baseActivity?.className))
                }.getOrDefault(false)
            }
        }.getOrDefault(true)
    }
}
