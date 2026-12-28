package com.vmable.dev.linux

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.ui.display.VmDisplayActivity
import java.io.File

/**
 * What Android and Ubuntu have in common while the desktop runs: the clipboard, notifications both ways, files and links.
 * The other end is our extension in GNOME Shell (together.js); any program of Ubuntu's can hand over files and links (usr/local/bin/vmable-android).
 * What is copied or written in a notification is never put into a log.
 */
class Together(private val linux: LinuxSession) : Service {
    private val context = linux.context
    private val sharing = (context.applicationContext as VmableApp).sharing
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    @Volatile private var bus: Bus? = null
    /** Who GNOME Shell is on the bus. Only it may say what was copied or noticed. */
    private var shell = ""

    override fun start(system: Bus, session: Bus) {
        bus = session
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_ubuntu), NotificationManager.IMPORTANCE_DEFAULT))
        ContextCompat.registerReceiver(context, swiped, IntentFilter(SWIPED), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(context, quietChanged, IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        context.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, light)
        session.export(PATH) {
            iface(NAME) {
                fromShell("Ready", "") { ready() }
                fromShell("Copied", "s") { copied(it.arg(0)) }
                fromShell("CopiedPicture", "ay") { copiedPicture(it.arg(0)) }
                fromShell("Noticed", "usssas") { noticed(it.arg<Long>(0).toInt(), it.arg(1), it.arg(2), it.arg(3), it.arg<List<*>>(4).filterIsInstance<String>()) }
                fromShell("Gone", "u") { notifications.cancel(TAG_UBUNTU, it.arg<Long>(0).toInt()) }
                fromShell("Clicked", "si") { Notices.current?.clicked(it.arg(0), it.arg(1)) }
                fromShell("Closed", "s") { Notices.current?.closed(it.arg(0)) }
                fromShell("Quiet", "b") { quiet(it.arg(0)) }
                method("Hand", "asb") { hand(it.arg<List<*>>(0).filterIsInstance<String>(), it.arg(1)); emptyList() }
                method("Launch", "s") { launch(it.arg(0)); emptyList() }
            }
        }
        Notices.begin(context, this)
    }

    override fun stop() {
        bus = null
        Notices.end()
        shellReady = false
        runCatching { context.unregisterReceiver(swiped) }
        runCatching { context.unregisterReceiver(quietChanged) }
        context.contentResolver.unregisterContentObserver(light)
        clearNotifications()
    }

    /** Not on the bus's own thread: there it could not ask who the shell is. */
    private fun Interface.fromShell(name: String, input: String, then: (Call) -> Unit) = method(name, input) { call ->
        linux.handler.post {
            runCatching {
                if (call.sender != shell) shell = bus!!.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetNameOwner", "s", listOf("org.gnome.Shell"))[0] as String
                if (call.sender == shell) then(call) else Log.w(TAG, "$name: not from the shell")
            }.onFailure { Log.w(TAG, "$name: ${it.javaClass.simpleName}") }
        }
        emptyList()
    }

    private fun tell(member: String, sig: String, args: List<Any>) {
        val bus = bus ?: return
        linux.handler.post { runCatching { bus.tell("org.gnome.Shell", PATH, NAME, member, sig, args) }.onFailure { Log.w(TAG, "$member: ${it.javaClass.simpleName}") } }
    }

    /** GNOME Shell has started, maybe not for the first time: it knows nothing yet. */
    private fun ready() {
        last = null
        seen = 0
        if (focused) lookAtClipboard()
        shellReady = true
        tellSettings()
        Notices.again()
        linux.androidApps.again()
    }

    // ---------------------------------------------------------------- the clipboard

    /** The last text that went either way, so that it does not come back. */
    @Volatile private var last: String? = null
    @Volatile private var seen = 0L

    @Volatile private var focused = false

    private fun copied(text: String) {
        if (!sharing.clipboard.on.value || text == last || text.length > LONGEST) return
        last = text
        runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("Ubuntu", text)) }.onFailure { Log.w(TAG, "clipboard: ${it.javaClass.simpleName}") }
    }

    /**
     * Android lets only the app in front read the clipboard, and tells the user each time it reads something new. So this looks first
     * whether there is something new, which Android does not count as reading. What an app has marked as secret stays in Android.
     */
    @Synchronized fun lookAtClipboard() {
        if (bus == null || !sharing.clipboard.on.value) return
        val about = clipboard.primaryClipDescription ?: return
        if (about.timestamp == seen) return
        seen = about.timestamp
        if (about.label == "Ubuntu" || about.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) return
        if (!about.hasMimeType("text/*") && !about.hasMimeType("image/*")) return
        val item = runCatching { clipboard.primaryClip?.getItemAt(0) }.getOrNull() ?: return
        val picture = item.uri
        if (picture != null && about.hasMimeType("image/*")) { linux.handler.post { copyPicture(picture) }; return }
        val text = item.text?.toString()
        if (!text.isNullOrEmpty()) copyToUbuntu(text)
    }

    /** False: too long, or Ubuntu has it already. */
    fun copyToUbuntu(text: String): Boolean {
        if (text == last || text.length > LONGEST) return false
        last = text
        tell("Copy", "s", listOf(text))
        return true
    }

    private fun copyPicture(from: Uri) {
        val png = runCatching { Pictures.png(context.contentResolver, from) }.onFailure { Log.w(TAG, "picture: ${it.javaClass.simpleName}") }.getOrNull() ?: return
        last = null
        tell("CopyPicture", "ay", listOf(png))
    }

    private val pictures = File(context.cacheDir, "clip")       // xml/shared_files.xml
    private var number = System.currentTimeMillis()

    /** Android's clipboard takes no picture itself, only the address of one. The app that pastes it gets the right to read that one file. */
    private fun copiedPicture(png: ByteArray) {
        if (!sharing.clipboard.on.value || png.size > Pictures.MOST || !Pictures.isPng(png)) return
        runCatching {
            pictures.mkdirs()
            pictures.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(2).forEach { it.delete() }      // the last ones may still be read
            val file = File(pictures, "${++number}.png").apply { writeBytes(png) }
            last = null
            clipboard.setPrimaryClip(ClipData("Ubuntu", arrayOf("image/png"), ClipData.Item(FileProvider.getUriForFile(context, "${context.packageName}.files", file))))
        }.onFailure { Log.w(TAG, "clipboard: ${it.javaClass.simpleName}") }
    }

    private val changed = ClipboardManager.OnPrimaryClipChangedListener(::lookAtClipboard)
    /** The desktop's window has the focus, or lost it. */
    fun focus(has: Boolean) {
        focused = has
        clipboard.removePrimaryClipChangedListener(changed)
        if (has) { clipboard.addPrimaryClipChangedListener(changed); lookAtClipboard(); linux.handler.post(::tellSettings) }     // back from Android's page, maybe with a new permission
    }

    // ---------------------------------------------------------------- brightness and Do Not Disturb: Android's own

    @Volatile private var shellReady = false
    private val lock = Any()
    private var written = -1        // what this wrote last, in Android's numbers
    private var told = 0L

    private fun sharesBrightness() = sharing.brightness.on.value && sharing.mayBrightness()
    private fun sharesQuiet() = sharing.quiet.on.value && sharing.mayQuiet()

    private fun tellSettings() {
        if (!shellReady) return
        if (sharesBrightness()) { linux.brightness.value = null; tellBrightness() }
        if (sharesQuiet()) tellQuiet()
    }

    /** From GNOME's slider. False: the user does not share it, so only the desktop's window can change. */
    fun setBrightness(value: Int): Boolean {
        if (!sharesBrightness()) return false
        // GNOME starts with the brightness of last time, and says again what it has just been told: neither is the user's wish.
        if (!shellReady || SystemClock.uptimeMillis() - told < ECHO) return true
        synchronized(lock) {
            val r = context.contentResolver
            written = systemBrightness(value, brightest(Settings.System.getInt(r, Settings.System.SCREEN_BRIGHTNESS, 0)))
            return runCatching { Settings.System.putInt(r, Settings.System.SCREEN_BRIGHTNESS, written) }.getOrDefault(false)
        }
    }

    private val light = object : ContentObserver(linux.handler) {
        override fun onChange(self: Boolean) {
            if (!shellReady || !sharesBrightness()) return
            val ours = synchronized(lock) { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 0) == written }
            if (!ours) tellBrightness()
        }
    }

    private fun tellBrightness() {
        told = SystemClock.uptimeMillis()
        tell("Brightness", "d", listOf(brightnessNow(context) / 1000.0))
    }

    private fun quietNow() = notifications.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL
    private fun tellQuiet() = tell("SetQuiet", "b", listOf(quietNow()))

    private fun quiet(on: Boolean) {
        if (!sharesQuiet() || on == quietNow()) return
        notifications.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        linux.handler.postDelayed(::tellQuiet, ECHO)       // Android lets an app end only what it began: then the switch goes back
    }

    private val quietChanged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (shellReady && sharesQuiet()) tellQuiet() }
    }

    // ---------------------------------------------------------------- Ubuntu's notifications

    /** The desktop is to be seen: GNOME shows its own banners there. */
    @Volatile var visible = false
        set(now) { field = now; if (now) clearNotifications() }

    private fun clearNotifications() { for (n in notifications.activeNotifications) if (n.tag == TAG_UBUNTU) notifications.cancel(n.tag, n.id) }

    private fun noticed(id: Int, from: String, title: String, body: String, actions: List<String>) {
        if (visible || !sharing.toAndroid.on.value) return
        fun press(action: Int) = PendingIntent.getActivity(context, id * 8 + action + 1,
            Intent(context, VmDisplayActivity::class.java).putExtra(PRESS, id).putExtra(ACTION, action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun plain() = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_vm).setSubText(from)
        val n = plain().setContentTitle(title.ifEmpty { from }).setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(press(-1)).setAutoCancel(true).setOnlyAlertOnce(true)
            .setDeleteIntent(PendingIntent.getBroadcast(context, id, Intent(SWIPED).setPackage(context.packageName).putExtra(PRESS, id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            // On a locked screen, if Android is set to hide what is private: only who it is from.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(plain().setContentTitle(context.getString(R.string.channel_ubuntu)).build())
        actions.take(3).forEachIndexed { i, label -> n.addAction(0, label, press(i)) }
        notifications.notify(TAG_UBUNTU, id, n.build())
    }

    private val swiped = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = tell("Dismiss", "u", listOf(i.getIntExtra(PRESS, 0)))
    }

    /** The user came here through one of them. */
    fun pressed(i: Intent) {
        val id = i.getIntExtra(PRESS, 0)
        if (id != 0) tell("Press", "ui", listOf(id, i.getIntExtra(ACTION, -1)))
        i.removeExtra(PRESS)
    }

    // ---------------------------------------------------------------- Android's notifications (Notices.kt)

    internal fun show(n: Notices.Told) =
        tell("Show", "sssssasayx", listOf(n.key, n.app, n.name, n.title, n.body, n.actions, n.icon, n.seconds))
    internal fun close(key: String) = tell("Close", "s", listOf(key))

    // ---------------------------------------------------------------- files and links

    /** Opens [uri] (http, https or a file of Ubuntu's) with the program that Ubuntu has for it. */
    fun open(uri: String) = tell("Open", "s", listOf(uri))

    /** Shows files in Ubuntu's file manager, selected. */
    fun showFiles(uris: List<String>) {
        val bus = bus ?: return
        linux.handler.post { runCatching { bus.tell("org.freedesktop.FileManager1", "/org/freedesktop/FileManager1", "org.freedesktop.FileManager1", "ShowItems", "ass", listOf(uris, "")) } }
    }

    /** The folder of Android's apps in GNOME's list comes or goes. */
    fun folder(there: Boolean) = tell("Folder", "b", listOf(there))

    /** One of Android's apps, from GNOME's list. */
    private fun launch(app: String) {
        if (!sharing.apps.on.value) throw DBusError.failed(context.getString(R.string.share_off))
        if (!visible) throw DBusError.failed("the desktop is not in front")
        if (!linux.androidApps.launch(app)) throw DBusError.failed(context.getString(R.string.share_no_app))
    }

    /** From Ubuntu to Android's apps. [share]: Android asks who gets it. */
    private fun hand(what: List<String>, share: Boolean) {
        if (!sharing.open.on.value) throw DBusError.failed(context.getString(R.string.share_off))
        if (what.isEmpty() || what.size > MOST) throw DBusError.invalidArgs("1 to $MOST files or links")
        if (!visible) throw DBusError.failed("the desktop is not in front")       // Android would not open anything
        val files = what.filter { it.startsWith("file:") }.map(::ours)
        val links = what.filterNot { it.startsWith("file:") }
        for (l in links) if (Uri.parse(l).normalizeScheme().scheme !in SCHEMES) throw DBusError.invalidArgs("not a link that Android gets from here")
        if (share) linux.show(Intent.createChooser(send(files, links), null))
        else {
            for (f in files) linux.show(Intent(Intent.ACTION_VIEW).setDataAndType(f, type(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            for (l in links) linux.show(view(Uri.parse(l).normalizeScheme()))
        }
    }

    private fun send(files: List<Uri>, links: List<String>): Intent {
        if (files.isEmpty()) return Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, links.joinToString("\n"))
        val types = files.map(::type).distinct()
        val i = if (files.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, files[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
        // The clip is what carries the right to read them through Android's sheet.
        i.clipData = ClipData(null, types.toTypedArray(), ClipData.Item(files[0])).apply { files.drop(1).forEach { addItem(ClipData.Item(it)) } }
        return i.setType(types.singleOrNull() ?: types.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Where VMable itself is the browser, the link would come straight back. */
    private fun view(link: Uri): Intent {
        val i = Intent(Intent.ACTION_VIEW, link)
        return if (sharing.browser && link.scheme in listOf("http", "https"))
            Intent.createChooser(i, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(context, "com.vmable.dev.ui.LinksToUbuntu")))
        else i
    }

    private fun type(f: Uri) = context.contentResolver.getType(f) ?: "application/octet-stream"

    /** An address by which Android's apps can read a file of Ubuntu's, and only that file. */
    private fun ours(uri: String): Uri {
        val path = Uri.parse(uri).path ?: throw DBusError.invalidArgs("no path")
        val file = File(linux.root, path).canonicalFile
        if (!file.isFile) throw DBusError.failed("not a file")
        return try { FileProvider.getUriForFile(context, "${context.packageName}.files", file) }
            catch (_: IllegalArgumentException) { throw DBusError.failed("not in a place that is shared") }
    }

    companion object {
        private const val TAG = "VMableTogether"
        private const val PATH = "/com/vmable/Together"
        private const val NAME = "com.vmable.Together"
        private const val CHANNEL = "ubuntu"
        private const val TAG_UBUNTU = "ubuntu"
        private const val SWIPED = "com.vmable.dev.SWIPED"
        private const val PRESS = "com.vmable.dev.PRESS"
        private const val ACTION = "com.vmable.dev.ACTION"
        private const val LONGEST = 200_000         // letters: an Android transaction takes 1 MB with everything
        private const val MOST = 100
        private const val ECHO = 500L               // ms
        private val SCHEMES = listOf("http", "https", "mailto", "tel", "sms", "geo")
    }
}
