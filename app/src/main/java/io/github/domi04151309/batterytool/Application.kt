package io.github.domi04151309.batterytool

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import com.google.android.material.color.DynamicColors
import io.github.domi04151309.batterytool.helpers.Global
import io.github.domi04151309.batterytool.helpers.P

class Application : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        pruneBlacklist()
    }

    private fun pruneBlacklist() {
        // A stale entry is not only dead weight in the list: the list itself cannot be built while
        // an entry points at an app that is gone or at a system app.
        val blacklist = P.getBlacklist(this)
        if (blacklist.isEmpty()) return
        val removable = blacklist.filterNot { canBeStopped(it) }.toSet()
        if (removable.isEmpty()) return
        P.setBlacklist(this, blacklist - removable)
        Log.i(Global.LOG_TAG, "Removed ${removable.size} invalid apps from the list: $removable")
    }

    private fun canBeStopped(packageName: String): Boolean =
        try {
            packageManager
                .getApplicationInfo(packageName, 0)
                .flags and ApplicationInfo.FLAG_SYSTEM == 0
        } catch (exception: PackageManager.NameNotFoundException) {
            // Uninstalled since it was added.
            Log.w(Global.LOG_TAG, exception)
            false
        }
}
