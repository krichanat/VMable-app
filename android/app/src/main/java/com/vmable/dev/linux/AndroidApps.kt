package com.vmable.dev.linux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import com.vmable.dev.VmableApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Android's apps in GNOME's list of apps, in a folder of their own: a launcher and an icon for each, in the place that is last in
 * Ubuntu's search order (vmable-session, XDG_DATA_DIRS). GNOME notices by itself when files come and go there; together.js makes the folder.
 */
class AndroidApps(private val linux: LinuxSession, private val folder: (Boolean) -> Unit) : Service {
    private val context = linux.context
    private val sharing = (context.applicationContext as VmableApp).sharing
    private val launchers = File(linux.root, "$SHARE/applications")
    private val icons = File(linux.root, "$SHARE/icons/android")
    private val look = Channel<Unit>(Channel.CONFLATED)
    private var work: List<Job> = emptyList()

    private val changed = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { look.trySend(Unit) } }

    override fun start(system: Bus, session: Bus) {
        context.registerReceiver(changed, IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED); addAction(Intent.ACTION_PACKAGE_REPLACED); addDataScheme("package")
        })
        val scope = (context.applicationContext as VmableApp).controller.scope
        work = listOf(scope.launch { sharing.apps.on.collect { look.trySend(Unit) } },
            scope.launch(Dispatchers.IO) { for (x in look) runCatching { write() }.onFailure { Log.w(TAG, "not written: $it") } })
    }

    override fun stop() { work.forEach(Job::cancel); runCatching { context.unregisterReceiver(changed) } }

    fun again() { look.trySend(Unit) }

    /** The launcher of [app], without its ending, or "" if there is none. */
    fun entry(app: String) = "$PREFIX$app".takeIf { File(launchers, "$it.desktop").exists() }.orEmpty()

    /** False: Android has no page of that app to start with. */
    fun launch(app: String): Boolean {
        linux.show((context.packageManager.getLaunchIntentForPackage(app) ?: return false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    private fun write() {
        val pm = context.packageManager
        val on = sharing.apps.on.value
        val wanted = if (!on) emptyMap() else pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(0))
            .filter { it.activityInfo.packageName != context.packageName && NAME.matches(it.activityInfo.packageName) }.associateBy { it.activityInfo.packageName }
        launchers.mkdirs(); icons.mkdirs()
        for (f in launchers.listFiles().orEmpty()) if (f.name.startsWith(PREFIX) && f.name.removePrefix(PREFIX).removeSuffix(".desktop") !in wanted) f.delete()
        for (f in icons.listFiles().orEmpty()) if (f.name.removeSuffix(".png") !in wanted) f.delete()
        for ((app, info) in wanted) {
            runCatching { icon(app, info) }
            put(File(launchers, "$PREFIX$app.desktop"), launcher(app, info.loadLabel(pm).toString()).toByteArray())
        }
        folder(on)
    }

    private fun icon(app: String, info: ResolveInfo) {
        val since = context.packageManager.getPackageInfo(app, 0).lastUpdateTime / 1000 * 1000
        val file = File(icons, "$app.png")
        if (file.lastModified() == since) return
        val picture = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        info.loadIcon(context.packageManager).apply { setBounds(0, 0, SIZE, SIZE) }.draw(Canvas(picture))
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        picture.recycle()
        file.setLastModified(since)
    }

    /** Whole or not at all: GNOME reads it at once. */
    private fun put(file: File, what: ByteArray) {
        if (file.isFile && file.readBytes().contentEquals(what)) return
        val part = File(file.path + ".part")
        part.writeBytes(what)
        part.renameTo(file)
    }

    companion object {
        private const val TAG = "VMableApps"
        private const val SHARE = "usr/local/lib/vmable/share"
        private const val PREFIX = "vmable-android-"
        private const val SIZE = 192
        private val NAME = Regex("[A-Za-z0-9_.]+")

        /** [label] comes from another app: it must stay one line, and mean only itself. */
        internal fun launcher(app: String, label: String): String {
            val name = label.replace(Regex("\\p{Cntrl}+"), " ").trim().take(100).ifEmpty { app }.replace("\\", "\\\\")
            return """
                [Desktop Entry]
                Type=Application
                Name=$name
                Comment=Android
                Exec=/usr/local/bin/vmable-android app $app
                Icon=/$SHARE/icons/android/$app.png
                Categories=X-VMable-Android;
                StartupNotify=false
            """.trimIndent() + "\n"
        }
    }
}
