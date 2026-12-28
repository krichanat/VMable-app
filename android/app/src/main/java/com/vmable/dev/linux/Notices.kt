package com.vmable.dev.linux

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.vmable.dev.VmableApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * Android's notifications for GNOME's list. Android binds this only while Ubuntu runs and the user wants it (default_autobind in the
 * manifest, [begin]), and only after the user has allowed it on Android's own page, where single apps can be left out as well.
 */
class Notices : NotificationListenerService() {
    /** What GNOME gets of one. */
    class Told(val key: String, val app: String, val name: String, val title: String, val body: String, val actions: List<String>, val icon: ByteArray, val seconds: Long)

    private val main = Handler(Looper.getMainLooper())
    private val sent = HashSet<String>()
    private val waiting = HashMap<String, Runnable>()
    private val icons = HashMap<String, Pair<String, ByteArray>>()

    override fun onListenerConnected() {
        if (together == null) { runCatching { requestUnbind() }; return }
        current = this
        all()
    }

    override fun onListenerDisconnected() { main.removeCallbacksAndMessages(null); if (current === this) current = null }
    override fun onDestroy() { onListenerDisconnected(); super.onDestroy() }

    private fun all() = runCatching { activeNotifications }.getOrNull().orEmpty().sortedBy { it.postTime }.forEach(::later)

    override fun onNotificationPosted(n: StatusBarNotification) = later(n)

    /** Some change several times a second: only how they look in the end counts. */
    private fun later(n: StatusBarNotification) {
        if (!wanted(n)) return
        waiting.remove(n.key)?.let(main::removeCallbacks)
        waiting[n.key] = Runnable { waiting -= n.key; tell(n) }.also { main.postDelayed(it, SETTLE) }
    }

    override fun onNotificationRemoved(n: StatusBarNotification) {
        waiting.remove(n.key)?.let(main::removeCallbacks)
        if (sent.remove(n.key)) together?.close(n.key)
    }

    private fun wanted(n: StatusBarNotification): Boolean {
        val rank = Ranking()
        val low = currentRanking?.getRanking(n.key, rank) == true && rank.importance < android.app.NotificationManager.IMPORTANCE_LOW
        return passes(n.notification, own = n.packageName == packageName, clearable = n.isClearable, low = low)
    }

    private fun tell(n: StatusBarNotification) {
        // What comes while the device is locked waits until its owner is there.
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        val e = n.notification.extras
        fun text(key: String) = e.getCharSequence(key)?.toString()?.trim().orEmpty()
        val (name, icon) = icons.getOrPut(n.packageName) { look(n) }
        sent += n.key
        together?.show(Told(n.key, n.packageName, name, text(Notification.EXTRA_TITLE).take(200), text(Notification.EXTRA_BIG_TEXT).ifEmpty { text(Notification.EXTRA_TEXT) }.take(2000),
            buttons(n.notification).map { it.title.toString().take(60) }, icon, n.postTime / 1000))
    }

    private fun look(n: StatusBarNotification): Pair<String, ByteArray> {
        val app = runCatching { packageManager.getApplicationInfo(n.packageName, 0) }.getOrNull() ?: return n.packageName to ByteArray(0)
        val icon = runCatching {
            val picture = Bitmap.createBitmap(ICON, ICON, Bitmap.Config.ARGB_8888)
            app.loadIcon(packageManager).apply { setBounds(0, 0, ICON, ICON) }.draw(Canvas(picture))
            ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }.getOrDefault(ByteArray(0))
        return app.loadLabel(packageManager).toString() to icon
    }

    /** [button]: which of [buttons]; -1: the notification itself. */
    fun clicked(key: String, button: Int) = main.post {
        val n = active(key) ?: return@post
        press(if (button < 0) n.notification.contentIntent else buttons(n.notification).getOrNull(button)?.actionIntent)
        if (button < 0 && n.notification.flags and Notification.FLAG_AUTO_CANCEL != 0) closed(key)
    }

    fun closed(key: String) = main.post { sent -= key; runCatching { cancelNotification(key) } }

    private fun active(key: String) = runCatching { getActiveNotifications(arrayOf(key)) }.getOrNull()?.firstOrNull()

    /** The page of the other app opens because the desktop is in front, and the user pressed there. */
    private fun press(i: PendingIntent?) {
        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= 36) options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE)
        else if (Build.VERSION.SDK_INT >= 34) @Suppress("DEPRECATION") options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        runCatching { i?.send(options.toBundle()) }.onFailure { Log.w("VMableNotices", "not opened: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val SETTLE = 300L
        private const val ICON = 96
        @Volatile var current: Notices? = null; private set
        private var together: Together? = null
        private var watch: Job? = null

        /** Buttons that need no text: GNOME's notifications have no field for an answer. */
        internal fun buttons(n: Notification) = n.actions.orEmpty().filter { it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() && it.actionIntent != null }.take(3)

        /** Not our own (they are Ubuntu's), nothing that is only there while something runs, and no heading of a group. */
        internal fun passes(n: Notification, own: Boolean, clearable: Boolean, low: Boolean) =
            !own && clearable && !low && n.flags and Notification.FLAG_GROUP_SUMMARY == 0 && n.category != Notification.CATEGORY_TRANSPORT &&
                n.category != Notification.CATEGORY_PROGRESS

        private val unlocked = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { current?.all() } }

        private val main = Handler(Looper.getMainLooper())
        private var app: VmableApp? = null

        // All of this on the main thread, as Android's own calls to a listener are.
        fun begin(context: Context, to: Together) = main.post {
            val app = (context.applicationContext as VmableApp).also { app = it }
            together = to
            app.registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED)
            watch = app.controller.scope.launch(Dispatchers.Main) { app.sharing.fromAndroid.on.collect { on -> if (on) bind() else unbind() } }
        }

        /** Also when the user comes back from Android's page and has allowed it. */
        fun bind() {
            val sharing = app?.sharing ?: return
            if (together != null && current == null && sharing.fromAndroid.on.value && sharing.mayListen())
                runCatching { requestRebind(sharing.listener) }.onFailure { Log.w("VMableNotices", "not bound: $it") }
        }

        fun again() = main.post { current?.all() }

        private fun unbind() {
            val was = current ?: return
            for (key in was.sent) together?.close(key)
            was.sent.clear()
            current = null
            was.main.removeCallbacksAndMessages(null)
            runCatching { was.requestUnbind() }
        }

        fun end() = main.post {
            watch?.cancel()
            unbind()
            app?.let { runCatching { it.unregisterReceiver(unlocked) } }
            app = null
            together = null
        }
    }
}
