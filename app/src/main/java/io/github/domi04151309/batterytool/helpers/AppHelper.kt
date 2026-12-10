package io.github.domi04151309.batterytool.helpers

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.PowerManager
import android.util.Log
import io.github.domi04151309.batterytool.R
import io.github.domi04151309.batterytool.data.RunningAppItem
import io.github.domi04151309.batterytool.data.SimpleListItem
import io.github.domi04151309.batterytool.services.NotificationService

/** The two sections of the blocked apps list plus the entries whose app is no longer installed. */
internal data class BlockedAppSections(
    val soon: List<SimpleListItem>,
    val stopped: List<SimpleListItem>,
    val missing: Set<String>,
)

object AppHelper {
    fun generateListItem(
        context: Context,
        packageName: String,
    ): SimpleListItem =
        generateListItem(
            context,
            context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA),
        )

    fun generateListItem(
        context: Context,
        applicationInfo: ApplicationInfo,
    ): SimpleListItem =
        SimpleListItem(
            title = appTitle(context, applicationInfo),
            summary = applicationInfo.packageName,
            icon = applicationInfo.loadIcon(context.packageManager),
        )

    /**
     * Splits the blacklist into the two sections the list shows: apps that will be stopped once the
     * screen has been off long enough and apps that are stopped already. Entries whose app is gone
     * are reported in [BlockedAppSections.missing] and dropped from the stored list, so a single
     * uninstalled app cannot break the list forever.
     */
    internal fun blockedAppSections(context: Context): BlockedAppSections {
        val blacklist = P.getBlacklist(context)
        val soon = pendingStopApps(context, blacklist)
        val soonApps = mutableListOf<SimpleListItem>()
        val stoppedApps = mutableListOf<SimpleListItem>()
        val missing = mutableSetOf<String>()
        for (packageName in blacklist) {
            // An app can be uninstalled long after it was added to the list. Looking it up used to
            // throw out of the list thread and killed the process, so the list could not be opened
            // until the entry was gone.
            val applicationInfo =
                try {
                    context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
                } catch (exception: PackageManager.NameNotFoundException) {
                    Log.w(Global.LOG_TAG, exception)
                    missing.add(packageName)
                    continue
                }
            val listItem = generateListItem(context, applicationInfo)
            when {
                applicationInfo.flags and ApplicationInfo.FLAG_STOPPED != 0 -> stoppedApps.add(listItem)
                soon.contains(packageName) -> soonApps.add(listItem)
            }
        }
        if (missing.isNotEmpty()) {
            P.setBlacklist(context, blacklist - missing)
            Log.i(Global.LOG_TAG, "Removed ${missing.size} uninstalled apps from the list")
        }
        return BlockedAppSections(soonApps, stoppedApps, missing)
    }

    /**
     * User apps that currently have a process but are not in the foreground, sorted by their label.
     * Foreground apps are left out on purpose: they are not "running in the background", and
     * force stopping the app the user is looking at would be surprising.
     */
    internal fun loadRunningApps(context: Context): List<RunningAppItem> {
        val candidates =
            context.packageManager
                .getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { isUserApp(context, it) }
                .map { it.packageName }
                .toSet()
        val running = if (candidates.isEmpty()) HashSet() else Root.getRunning(candidates)
        val focused = if (running.isEmpty()) HashSet() else Root.getFocusedApps()
        if (focused.isNotEmpty()) {
            Log.d(
                Global.LOG_TAG,
                "running apps: skipping ${context.resources.getString(R.string.running_foreground)} " +
                    focused.joinToString(),
            )
        }
        return candidates
            .filter { running.contains(it) && !focused.contains(it) }
            .mapNotNull { packageName -> runningItem(context, packageName) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
    }

    /**
     * Packages of [blacklist] that have a process right now and would therefore be stopped once
     * the screen has been off long enough. The "Will get stopped soon" section and
     * hibernateApps() both use it, so the list the user sees is exactly the set that gets
     * force-stopped. The focused app (IGNORE_FOCUSED_APPS), the playing music package
     * (ALLOW_MUSIC) and apps that were already stopped stay out of the result.
     *
     * Detection is process based on purpose: `dumpsys activity services` only knows about
     * services, so an app that keeps a cached process without a service never showed up there.
     * The whole list is checked with a single root shell.
     */
    internal fun pendingStopApps(
        context: Context,
        blacklist: Set<String>,
        playingMusicPackage: String? = null,
    ): HashSet<String> {
        if (blacklist.isEmpty()) return HashSet()
        val running = Root.getRunning(blacklist)
        if (running.isEmpty()) return running
        val focused = focusedApps(context)
        return running.filterTo(HashSet()) { packageName ->
            packageName != playingMusicPackage &&
                !focused.contains(packageName) &&
                !isStopped(context, packageName)
        }
    }

    private fun isUserApp(
        context: Context,
        applicationInfo: ApplicationInfo,
    ): Boolean =
        applicationInfo.packageName != context.packageName &&
            applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0 &&
            applicationInfo.flags and ApplicationInfo.FLAG_INSTALLED != 0

    private fun focusedApps(context: Context): Set<String> =
        if (
            P.getPreferences(context).getBoolean(
                P.IGNORE_FOCUSED_APPS,
                P.IGNORE_FOCUSED_APPS_DEFAULT,
            )
        ) {
            Root.getFocusedApps()
        } else {
            PseudoHashSet()
        }

    private fun isStopped(
        context: Context,
        packageName: String,
    ): Boolean =
        try {
            context.packageManager.getApplicationInfo(
                packageName,
                PackageManager.GET_META_DATA,
            ).flags and ApplicationInfo.FLAG_STOPPED != 0
        } catch (exception: PackageManager.NameNotFoundException) {
            // Stopped until the app is opened again, and a missing app has nothing to stop.
            Log.w(Global.LOG_TAG, exception)
            true
        }

    private fun runningItem(
        context: Context,
        packageName: String,
    ): RunningAppItem? =
        try {
            val listItem = generateListItem(context, packageName)
            RunningAppItem(
                title = listItem.title,
                summary = listItem.summary,
                icon = listItem.icon,
                packageName = packageName,
            )
        } catch (exception: PackageManager.NameNotFoundException) {
            // The app was uninstalled between the query and the lookup.
            Log.w(Global.LOG_TAG, exception)
            null
        }

    private fun appTitle(
        context: Context,
        applicationInfo: ApplicationInfo,
    ): String {
        val label = applicationInfo.loadLabel(context.packageManager).toString()
        return if (P.getForced(context).contains(applicationInfo.packageName)) {
            label + " " + context.resources.getString(R.string.main_forced)
        } else {
            label
        }
    }

    private fun hibernateApps(
        context: Context,
        playingMusicPackage: String?,
    ) {
        if (!Root.isAvailable()) {
            Log.w(Global.LOG_TAG, "hibernate: root is not available, nothing was stopped")
            return
        }
        // The same call that fills the "Will get stopped soon" section, so what the user was
        // shown is what gets stopped here.
        val apps = pendingStopApps(context, P.getBlacklist(context), playingMusicPackage)
        val commands = apps.map { packageName -> "am force-stop $packageName" }
        if (commands.isNotEmpty()) Root.shell(commands.toTypedArray())
    }

    internal fun hibernate(context: Context) {
        if (P.getPreferences(context).getBoolean(P.ALLOW_MUSIC, P.ALLOW_MUSIC_DEFAULT)) {
            NotificationService.getInstance()?.getPlayingPackageName { packageName ->
                hibernateApps(
                    context,
                    packageName,
                )
            }
        } else {
            hibernateApps(context, null)
        }
    }

    internal fun isInteractive(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isInteractive
    }
}
