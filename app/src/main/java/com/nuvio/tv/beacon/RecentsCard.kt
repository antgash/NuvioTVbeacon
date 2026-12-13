package com.nuvio.tv.beacon

import android.app.Activity
import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import com.nuvio.tv.R

/**
 * beacon: gives the task its own name and icon for the TV's recent apps screen.
 *
 * Without this, recents looks the name and icon up from the launcher activity (for example
 * `launcher.AppIconDefault`). After an app update that lookup can fail in the recents screen,
 * which then shows the raw class name and the generic green Android icon. A task description
 * set by the app itself is always used first, so the right name and icon show every time.
 */
object RecentsCard {
    fun apply(activity: Activity) {
        runCatching {
            val label = activity.getString(R.string.app_name)
            val icon = activity.packageManager.getActivityIcon(activity.componentName)
            val size = (96 * activity.resources.displayMetrics.density).toInt().coerceIn(48, 512)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, size, size)
            icon.draw(Canvas(bitmap))
            @Suppress("DEPRECATION")
            activity.setTaskDescription(ActivityManager.TaskDescription(label, bitmap))
        }
    }
}
