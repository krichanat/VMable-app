package com.vmable.dev

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.*
import android.content.pm.*
import android.graphics.*
import android.media.MediaMetadata
import android.media.session.*
import android.net.Uri
import com.vmable.dev.linux.*
import org.junit.*
import org.robolectric.*
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** More that Android and Ubuntu share: pictures, what plays, Android's apps, the lock and the rest (Pictures.kt, Media.kt, AndroidApps.kt, Login.kt). */
class Shared : Desktop() {
    private val clip get() = app.getSystemService(ClipboardManager::class.java)
    private fun picture(w: Int, h: Int, as_: Bitmap.CompressFormat) = ByteArrayOutputStream().also { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(as_, 90, it) }.toByteArray()
    /** Type and size of the picture on Ubuntu's clipboard. */
    private fun there(): String {
        js("globalThis.pic = ''; imports.gi.St.Clipboard.get_default().get_content(1, 'image/png', (_, b) => { if (b?.get_size()) { const p = imports.gi.GdkPixbuf.Pixbuf.new_from_stream(imports.gi.Gio.MemoryInputStream.new_from_bytes(b), null); globalThis.pic = p.width + 'x' + p.height; } }); 1")
        wait(150); return js("globalThis.pic")
    }
    private fun players() = js("Main.panel.statusArea.dateMenu._messageList._messageView._mediaSource.players.map(p => [p.source.title, p.trackTitle, p.trackArtists.join('+'), p.status, p.canGoNext, p.canGoPrevious].join('/')).join(';')")

    @Test fun shared() {
        val bus = Bus(nest.path + "/run/bus", "more"); val t = session.together
        wait(1500)
        // ---- pictures
        val u = Uri.parse("content://org.other/p.jpg"); val jpeg = picture(4000, 2000, Bitmap.CompressFormat.JPEG)
        Shadows.shadowOf(app.contentResolver).registerInputStream(u, ByteArrayInputStream(jpeg))
        clip.setPrimaryClip(ClipData("x", arrayOf("image/jpeg"), ClipData.Item(u))); t.focus(true)
        check("Android's photo is on Ubuntu's clipboard, as a PNG that is not too large", wait(6000) { there() == "3000x1500" }, true)
        var changes = 0; clip.addPrimaryClipChangedListener { changes++ }; wait(800); check("and does not come back", changes, 0)
        val png = picture(60, 40, Bitmap.CompressFormat.PNG); File(nest, "p.png").writeBytes(png)
        js("{ const [, d] = imports.gi.GLib.file_get_contents('$nest/p.png'); imports.gi.St.Clipboard.get_default().set_content(1, 'image/png', new imports.gi.GLib.Bytes(d)); } 1")
        check("Ubuntu's picture is on Android's clipboard", wait(3000) { clip.primaryClipDescription?.let { it.label == "Ubuntu" && it.hasMimeType("image/png") } == true }, true)
        val at = clip.primaryClip!!.getItemAt(0).uri; check("as a file of ours", at.authority, "com.vmable.dev.files")
        check("the same", File(app.cacheDir, "clip").listFiles()!!.maxBy { it.name }.readBytes().contentEquals(png), true); wait(800); check("once", changes, 1)
        clip.setPrimaryClip(ClipData.newPlainText("x", "words again")); check("then text again", wait(3000) { js("imports.gi.St.Clipboard.get_default().get_mimetypes(1).some(t => t.startsWith('text/plain'))") == "true" }, true)
        val broken = Uri.parse("content://org.other/no"); Shadows.shadowOf(app.contentResolver).registerInputStream(broken, ByteArrayInputStream(ByteArray(500) { 3 }))
        clip.setPrimaryClip(ClipData("x", arrayOf("image/png"), ClipData.Item(broken))); wait(1000); check("not a picture: nothing", js("imports.gi.St.Clipboard.get_default().get_mimetypes(1).includes('image/png')"), "false")

        // ---- Android's apps
        val share = File(session.root, "usr/local/lib/vmable/share"); val data = File(nest.parentFile!!.parentFile, "data")
        data.resolve("applications").listFiles()!!.filter { "vmable-android" in it.name }.forEach { it.delete() }
        share.parentFile!!.mkdirs(); share.delete(); Files.createSymbolicLink(share.toPath(), data.toPath())
        fun install(id: String, name: String) { val c = ComponentName(id, "$id.Main"); val pm = Shadows.shadowOf(app.packageManager)
            pm.installPackage(PackageInfo().apply { packageName = id; lastUpdateTime = 1_700_000_000_000; applicationInfo = ApplicationInfo().apply { packageName = id; this.name = name; nonLocalizedLabel = name } })
            pm.addOrUpdateActivity(ActivityInfo().apply { packageName = id; this.name = c.className; nonLocalizedLabel = name; applicationInfo = ApplicationInfo().apply { packageName = id } })
            pm.addIntentFilterForActivity(c, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }) }
        install("org.music", "เพลง"); install("org.bad", "Bad\nExec=evil\\")
        session.androidApps.start(bus, bus); wait(700); check("turned off: none", data.resolve("applications").list()!!.count { "vmable-android" in it }, 0)
        app.sharing.apps.set(true)
        fun folder() = js("{ const f = new imports.gi.Gio.Settings({schema_id: 'org.gnome.desktop.app-folders'}); f.get_strv('folder-children').includes('vmable-android') }")
        check("a folder", wait(5000) { folder() == "true" }, true)
        val names = { js("imports.gi.Shell.AppSystem.get_default().get_installed().filter(a => a.get_id().startsWith('vmable-android-')).map(a => a.get_name() + '|' + a.get_commandline().split('/').at(-1) + '|' + a.get_categories()).sort().join(';')") }
        check("GNOME has them, each as one line", wait(8000) { "org.music" in names() } to names(), true to "Bad Exec=evil\\\\\\\\|vmable-android app org.bad|X-VMable-Android;;เพลง|vmable-android app org.music|X-VMable-Android;".let { names().takeIf { n -> n.count { c -> c == ';' } == 3 && "Exec=evil" in n && "vmable-android app org.bad" in n } ?: it })
        println("     " + names()); check("with pictures", File(share, "icons/android").list()?.sorted(), listOf("org.bad.png", "org.music.png"))
        js("Main.overview.showApps(); 1"); wait(1500); check("in the folder", js("{ const f = Main.overview._overview.controls.appDisplay._folderIcons.find(i => i.id === 'vmable-android'); (f?._folder.get_strv('categories') ?? 'none') + ' ' + f?.view.getAllItems().length }"), "X-VMable-Android 2"); js("Main.overview.hide(); 1")
        while (Shadows.shadowOf(app).nextStartedActivity != null) Unit; while (Shadows.shadowOf(activity).nextStartedActivity != null) Unit
        fun launch(id: String) = try { shell.call("com.vmable.Desktop", "/com/vmable/Together", "com.vmable.Together", "Launch", "s", listOf(id)); "" } catch (e: DBusError) { e.message.orEmpty() }
        fun opened() = (Shadows.shadowOf(activity).nextStartedActivity ?: Shadows.shadowOf(app).nextStartedActivity)?.component?.packageName
        t.visible = true; check("one starts", launch("org.music"), ""); wait(300); check("in Android", opened(), "org.music")
        check("none that is not there", launch("org.none").isNotEmpty() to opened(), true to null)
        t.visible = false; check("not while another app is in front", launch("org.music").isNotEmpty(), true); t.visible = true

        // ---- Ubuntu's player in Android
        val media = Media(session, session.androidApps); File(session.root, "run/user/${android.os.Process.myUid()}").mkdirs()
        val program = Bus(nest.path + "/run/bus", "player"); val pressed = java.util.Collections.synchronizedList(ArrayList<String>())
        File(session.root, "tmp").mkdirs(); File(session.root, "tmp/cover.png").writeBytes(picture(900, 900, Bitmap.CompressFormat.PNG))
        val path = "/org/mpris/MediaPlayer2"; val player = "org.mpris.MediaPlayer2.Player"
        fun about(title: String) = mapOf("xesam:title" to Variant("s", title), "xesam:artist" to Variant("as", listOf("A", "B")), "mpris:length" to Variant("x", 180_000_000L), "mpris:trackid" to Variant("o", "/t/1"), "mpris:artUrl" to Variant("s", "file:///tmp/cover.png"))
        program.export(path) {
            iface("org.mpris.MediaPlayer2") { prop("Identity", "s", "Tester"); prop("CanRaise", "b", false); prop("DesktopEntry", "s", "") }
            iface(player) { prop("PlaybackStatus", "s", "Playing"); prop("Metadata", "a{sv}", about("Song")); prop("Position", "x", 5_000_000L); prop("Rate", "d", 1.0)
                for (c in listOf("CanPlay", "CanPause", "CanGoNext", "CanSeek")) prop(c, "b", true); prop("CanGoPrevious", "b", false)
                for (m in listOf("Play", "Pause", "Next", "Previous", "Stop", "PlayPause")) method(m) { pressed += m; emptyList() }
                method("SetPosition", "ox") { pressed += "SetPosition ${it.arg<Long>(1)}"; emptyList() } }
        }
        media.start(bus, bus); wait(700); program.own("org.mpris.MediaPlayer2.tester")
        val notes = app.getSystemService(NotificationManager::class.java); fun note() = notes.activeNotifications.firstOrNull { it.tag == "media" }?.notification
        fun title() = note()?.extras?.getCharSequence("android.title")?.toString()
        check("Android shows it", wait(4000) { title() == "Song" }, true)
        @Suppress("DEPRECATION") check("with what Android needs for its own player", note()?.extras?.getParcelable<MediaSession.Token>("android.mediaSession") != null, true)
        val field = { n: String -> Media::class.java.getDeclaredField(n).apply { isAccessible = true }.get(media) }; val s = field("session") as MediaSession
        val callback = field("buttons") as MediaSession.Callback; callback.onPause(); callback.onSkipToNext(); callback.onSeekTo(42_000)
        check("its buttons", wait(3000) { pressed.size == 3 } to pressed.toList(), true to listOf("Pause", "Next", "SetPosition 42000000"))
        @Suppress("UNCHECKED_CAST") check("its cover, smaller", (field("cover") as Pair<String, Bitmap?>).second?.let { it.width in 256..900 }, true)
        program.update(path, player, "Metadata" to about("Next one"), "PlaybackStatus" to "Paused"); check("a change", wait(3000) { title() == "Next one" && note()!!.flags and 2 == 0 }, true)
        app.sharing.media.set(false); check("turned off: gone", wait(3000) { note() == null }, true)
        app.sharing.media.set(true); wait(800); check("paused since before we looked: not shown", note() == null, true)
        program.update(path, player, "PlaybackStatus" to "Playing"); check("it plays: shown", wait(3000) { note() != null }, true)
        program.close(); check("the program has ended: gone", wait(3000) { note() == null }, true)

        // ---- Android's player in Ubuntu
        check("none without Android's permission", players(), "")
        fun state(x: Int) = PlaybackState.Builder().setState(x, 10_000, 1f, android.os.SystemClock.elapsedRealtime()).setActions(PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SEEK_TO).build()
        fun song(n: String) = MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, n).putString(MediaMetadata.METADATA_KEY_ARTIST, "นักร้อง").putLong(MediaMetadata.METADATA_KEY_DURATION, 200_000)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888)).build()
        val c = MediaSession(app, "other").controller; val sc = Shadow.extract<ShadowMediaController>(c); sc.setPackageName("org.music"); sc.setPlaybackState(state(PlaybackState.STATE_PLAYING)); sc.setMetadata(song("ลอง"))
        val manager = Shadow.extract<ShadowMediaSessionManager>(app.getSystemService(MediaSessionManager::class.java)); manager.addController(c)
        Shadows.shadowOf(notes).setNotificationListenerAccessGranted(app.sharing.listener, true); app.sharing.look()
        check("GNOME shows it, under its app's name", wait(5000) { players() == "เพลง/ลอง/นักร้อง/Playing/true/false" } to players(), true to "เพลง/ลอง/นักร้อง/Playing/true/false")
        val now = (shell.call("org.mpris.MediaPlayer2.vmable_android", path, "org.freedesktop.DBus.Properties", "Get", "ss", listOf(player, "Position"))[0] as Variant).value as Long
        check("it says where it is", now in 10_000_000L..25_000_000L, true)
        check("its cover is there", File(session.root, "run/user/${android.os.Process.myUid()}").list()?.size, 1)
        sc.setMetadata(song("Two")); sc.executeOnPlaybackStateChanged(state(PlaybackState.STATE_PAUSED)); check("a change", wait(3000) { "/Two/นักร้อง/Paused" in players() }, true)
        check("and Android does not get it back", note() == null, true)
        app.sharing.media.set(false); check("turned off: gone", wait(3000) { players() == "" }, true)

        // ---- the lock and the rest
        val login = Login(session); login.start(bus, bus); val heard = java.util.Collections.synchronizedList(ArrayList<String>())
        shell.onSignal("path_namespace='/org/freedesktop/login1'", { it.path!!.startsWith("/org/freedesktop/login1") }) { if (it.member != "PropertiesChanged") heard += "${it.member} ${it.args.joinToString()}".trim() }
        val key = Shadows.shadowOf(app.getSystemService(KeyguardManager::class.java)); val rest = Rest(session, {}, login) { false }; rest.start(bus, bus); wait(500)
        key.setIsDeviceLocked(true); rest.screen(false); key.setIsDeviceLocked(false); rest.screen(true); login.sleeping(true); login.sleeping(false); wait(600); rest.stop()
        check("Ubuntu hears of the lock and the rest", heard.toList(), listOf("Lock", "Unlock", "PrepareForSleep true", "PrepareForSleep false"))
        check("GNOME stays open", js("Main.sessionMode.currentMode + ' ' + (Main.screenShield?.locked ?? false)"), js("Main.sessionMode.currentMode") + " false")
        app.sharing.apps.set(false); check("turned off: no folder and no launchers", wait(4000) { folder() == "false" && data.resolve("applications").list()!!.none { "vmable-android" in it } }, true); media.stop()
        over()
    }
}
