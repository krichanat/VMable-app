package com.vmable.dev.linux

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the user lets Android and Ubuntu have in common: a switch for each on the "Use with Android" page. */
class Sharing(private val context: Context) {
    private val prefs = context.getSharedPreferences("sharing", Context.MODE_PRIVATE)

    inner class Switch internal constructor(private val name: String, default: Boolean) {
        private val now = MutableStateFlow(prefs.getBoolean(name, default))
        val on: StateFlow<Boolean> = now
        fun set(on: Boolean) { prefs.edit().putBoolean(name, on).apply(); now.value = on }
    }

    /** Text and pictures that are copied in one of them can be pasted in the other. */
    val clipboard = Switch("clipboard", true)
    /** Android's notifications in GNOME's list. Android has to allow it as well: [mayListen]. */
    val fromAndroid = Switch("fromAndroid", false)
    /** Ubuntu's notifications in Android while the desktop is not to be seen. */
    val toAndroid = Switch("toAndroid", true)
    /** Ubuntu may open files and links in Android's apps. */
    val open = Switch("open", true)

    /** What plays in one can be seen and paused in the other. For Android's players it has to be allowed as well: [mayListen]. */
    val media = Switch("media", true)
    /** Android's apps in GNOME's list. */
    val apps = Switch("apps", false)

    /** Ubuntu's slider moves Android's brightness, and Do Not Disturb is one for both. Android has to allow each. */
    val brightness = Switch("brightness", true)
    val quiet = Switch("quiet", true)
    fun mayBrightness() = Settings.System.canWrite(context)
    fun mayQuiet() = context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    val listener = ComponentName(context, Notices::class.java)
    fun mayListen() = context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(listener)
    /** The same, as of the last time that somebody looked: Android does not tell when it changes. */
    val allowed = MutableStateFlow(mayListen())
    fun look() = mayListen().also { allowed.value = it }

    /** VMable is then one of the browsers that Android offers for links. */
    private val links = ComponentName(context, "com.vmable.dev.ui.LinksToUbuntu")
    var browser: Boolean
        get() = context.packageManager.getComponentEnabledSetting(links) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        set(on) = context.packageManager.setComponentEnabledSetting(links,
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
}
