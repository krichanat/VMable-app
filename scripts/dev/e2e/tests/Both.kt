package com.vmable.dev

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.*
import android.net.Uri
import android.os.PersistableBundle
import com.vmable.dev.linux.DBusError
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.linux.Notices
import com.vmable.dev.ui.ShareActivity
import org.junit.*
import org.robolectric.*
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Duration

/** What Android and Ubuntu share (linux/Together.kt, Notices.kt, ui/ShareActivity.kt, together.js). */
class Both : Desktop() {
    private val clip get() = app.getSystemService(ClipboardManager::class.java)
    private val notes get() = Shadows.shadowOf(app.getSystemService(NotificationManager::class.java))
    private val ubuntus get() = app.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag == "ubuntu" }
    private fun clipThere(): String { js("imports.gi.St.Clipboard.get_default().get_text(1, (_, t) => { globalThis.now = t ?? ''; }); 1"); wait(80); return js("globalThis.now") }
    private fun copyThere(t: String) = js("imports.gi.St.Clipboard.get_default().set_text(1, ${quoted(t)}); 1")
    private fun quoted(t: String) = "'" + t.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"
    private fun list() = js("Main.messageTray.getSources().flatMap(s => s.notifications.map(n => [s.title, n.title, n.body, n.actions.map(a => a.label).join('+')].join('/'))).join(';')")
    private fun note(title: String, more: Notification.Builder.() -> Unit = {}) = Notification.Builder(app, "x").setSmallIcon(R.drawable.ic_stat_vm).setContentTitle(title).setContentText("body of $title").apply(more).build()
    private fun opened(): Intent? = Shadows.shadowOf(app).nextStartedActivity ?: Shadows.shadowOf(activity).nextStartedActivity

    @Test fun both() {
        val t = session.together
        wait(1500)
        // ---- the clipboard
        clip.setPrimaryClip(ClipData.newPlainText("x", "สวัสดี 👋 it's\nme")); t.focus(true)
        check("Android's text is on Ubuntu's clipboard", wait(3000) { clipThere().let { "สวัสดี 👋" in it && "me" in it } }, true)
        var changes = 0; clip.addPrimaryClipChangedListener { changes++ }; wait(800); check("and does not come back", changes, 0)
        copyThere("จาก Ubuntu"); check("Ubuntu's text is on Android's clipboard", wait(3000) { clip.primaryClip?.getItemAt(0)?.text == "จาก Ubuntu" }, true)
        wait(800); check("once", changes, 1)
        clip.setPrimaryClip(ClipData.newPlainText("x", "secret").apply { description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) } })
        wait(800); check("a password of Android's stays there", clipThere(), "จาก Ubuntu")
        // A program that marks its text as a password, as KeePassXC does
        val keeper = run(12, "python3 $repo/scripts/dev/e2e/secret.py"); wait(6000) { js("imports.gi.St.Clipboard.get_default().get_mimetypes(1).includes('x-kde-passwordManagerHint')") == "true" }
        check("a password is on Ubuntu's clipboard", js("imports.gi.St.Clipboard.get_default().get_mimetypes(1).includes('x-kde-passwordManagerHint')"), "true")
        wait(800); check("and stays there", clip.primaryClip?.getItemAt(0)?.text.toString(), "secret"); keeper.destroy()
        app.sharing.clipboard.set(false); copyThere("not this"); wait(600); check("turned off: nothing", clip.primaryClip?.getItemAt(0)?.text.toString(), "secret"); app.sharing.clipboard.set(true)
        clip.setPrimaryClip(ClipData.newPlainText("x", "a".repeat(200_001))); wait(500); check("too long: not sent", clipThere(), "not this")

        // ---- Ubuntu's notifications
        fun send(title: String, vararg buttons: String) = shell.call("org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications", "Notify", "susssasa{sv}i",
            listOf("Tester", 0, "", title, "a &lt;b&gt; <b>c</b>", buttons.flatMap { listOf(it.lowercase(), it) }, emptyMap<String, Any>(), -1))
        t.visible = true; send("seen"); wait(2500) { "seen" in list() }; wait(500); check("the desktop is to be seen: Android says nothing", ubuntus.size, 0)
        t.visible = false; send("Mail", "One", "Two"); check("else it does", wait(3000) { ubuntus.size == 1 }, true)
        ubuntus.firstOrNull()?.notification?.let { n ->
            println("     ${n.extras.getString(Notification.EXTRA_TITLE)} / ${n.extras.getCharSequence(Notification.EXTRA_TEXT)} / ${n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)}")
            check("its words", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString() + "|" + n.extras.getCharSequence(Notification.EXTRA_TEXT), "Mail|a <b> c")
            check("its buttons", n.actions?.joinToString("+") { it.title }, "One+Two")
            check("private on a locked screen", n.visibility to (n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT) == null), Notification.VISIBILITY_PRIVATE to true)
            n.deleteIntent.send(); check("swiped away in Android: gone in GNOME", wait(3000) { "Mail" !in list() }, true)
        }
        check("and here", wait(2000) { ubuntus.isEmpty() }, true)
        send("Chat", "One"); wait(3000) { ubuntus.size == 1 }
        js("Main.messageTray.getSources().flatMap(s => s.notifications).find(n => n.title === 'Chat').destroy(); 1"); check("closed in GNOME: gone in Android", wait(3000) { ubuntus.isEmpty() }, true)
        send("Press", "One"); wait(3000) { ubuntus.size == 1 }
        ubuntus.firstOrNull()?.let { t.pressed(Shadows.shadowOf(it.notification.actions[0].actionIntent).savedIntent) }; check("its button pressed in Android", wait(3000) { "Press" !in list() }, true)
        send("Later"); wait(3000) { ubuntus.size == 1 }; t.visible = true; check("back at the desktop: Android's copy goes, GNOME's stays", ubuntus.size to ("Later" in list()), 0 to true)
        js("Main.messageTray.getSources().forEach(s => s.destroy()); 1")

        // ---- Android's notifications
        app.sharing.fromAndroid.set(true)
        val notices = Robolectric.buildService(Notices::class.java).create().get(); val shadow = Shadows.shadowOf(notices)
        notices.onListenerConnected(); check("the listener is in use", Notices.current === notices, true)
        fun post(id: Int, n: Notification, from: String = "org.other") = shadow.addActiveNotification(from, id, n).also { k -> notices.activeNotifications.first { it.key == k }.let(notices::onNotificationPosted) }
        val go = PendingIntent.getActivity(app, 7, Intent("GO"), PendingIntent.FLAG_IMMUTABLE)
        val answer = Notification.Action.Builder(null, "Reply", go).addRemoteInput(android.app.RemoteInput.Builder("r").build()).build()
        val k = post(1, note("Hello") { setContentIntent(go).addAction(answer).addAction(Notification.Action.Builder(null, "Mark", go).build()) })
        check("Android's notification is in GNOME's list", wait(3000) { list().endsWith("/Hello/body of Hello/Mark") }, true); println("     " + list())
        post(2, note("own"), app.packageName); post(3, note("runs") { setOngoing(true) }); post(4, note("group") { setGroup("g").setGroupSummary(true) }); wait(1200)
        check("not our own, not what only runs, no headings", list().split(';').size, 1)
        repeat(5) { notices.cancelNotification(k); post(1, note("Hello $it") { setContentIntent(go) }) }; check("a change changes it", wait(3000) { "Hello 4" in list() } to list().split(';').size, true to 1)
        while (opened() != null) Unit
        js("Main.messageTray.getSources().flatMap(s => s.notifications)[0].activate(); 1"); check("a click opens Android's page", wait(3000) { opened()?.action == "GO" }, true)
        js("Main.messageTray.getSources().flatMap(s => s.notifications)[0].destroy(); 1"); check("closed in GNOME: gone in Android", wait(3000) { notices.activeNotifications.none { it.key == k } }, true)
        val k2 = post(5, note("Two")); wait(3000) { "Two" in list() }; val two = notices.activeNotifications.first { it.key == k2 }; notices.onNotificationRemoved(two); check("closed in Android: gone in GNOME", wait(3000) { "Two" !in list() }, true)
        post(6, note("Three")); wait(3000) { "Three" in list() }; app.sharing.fromAndroid.set(false); check("turned off: GNOME's list is empty", wait(3000) { "Three" !in list() }, true)

        // ---- from Ubuntu to Android
        File(session.root, "home/ubuntu").mkdirs(); File(session.root, "home/ubuntu/รูป 1.png").writeText("x"); File(app.filesDir, "own.txt").writeText("x")
        fun hand(vararg uris: String, share: Boolean = false) = try { shell.call("com.vmable.Desktop", "/com/vmable/Together", "com.vmable.Together", "Hand", "asb", listOf(uris.toList(), share)); "" } catch (e: DBusError) { e.message.orEmpty() }
        while (opened() != null) Unit
        check("a link", hand("HTTPS://example.org/a?b=c"), ""); wait(300); opened().let { check("goes to Android's browser", it?.action to it?.dataString, Intent.ACTION_VIEW to "https://example.org/a?b=c") }
        check("a file", hand("file:///home/ubuntu/" + Uri.encode("รูป 1.png")), ""); wait(300)
        opened().let { println("     ${it?.data} ${it?.type}"); check("goes to Android as one of ours, to be read only", listOf(it?.data?.scheme, it?.data?.authority, it?.type, (it?.flags ?: 0) and 3), listOf("content", "com.vmable.dev.files", "image/png", 1)) }
        check("two files, shared", hand("file:///home/ubuntu/" + Uri.encode("รูป 1.png"), "file:///home/ubuntu/" + Uri.encode("รูป 1.png"), share = true), ""); wait(300)
        opened().let { @Suppress("DEPRECATION") val i = it?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT); check("Android asks who gets them", listOf(it?.action, i?.action, i?.type, i?.clipData?.itemCount), listOf(Intent.ACTION_CHOOSER, Intent.ACTION_SEND_MULTIPLE, "image/png", 2)) }
        for (u in listOf("intent:#Intent;end", "content://x/y", "javascript:1", "file:///home/ubuntu/../../../own.txt", "file:///home/ubuntu/none")) check("refused: $u", hand(u).isNotEmpty() to opened(), true to null)
        t.visible = false; check("not while another app is in front", hand("https://example.org").isNotEmpty() to opened(), true to null); t.visible = true
        app.sharing.open.set(false); check("turned off", hand("https://example.org").isNotEmpty(), true); app.sharing.open.set(true)
        File(nest, "a b.txt").writeText("x"); val told = File(nest, "told"); told.delete()
        run(10, "$repo/native/guest/usr/local/bin/vmable-android open 'https://example.org/it' && touch $told"); check("the command for it", wait(8000) { told.exists() } to opened()?.dataString, true to "https://example.org/it")

        // ---- from Android to Ubuntu
        org.robolectric.shadows.ShadowChoreographer.setPaused(true); org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))     // or a bar that moves for ever is waited for
        File(session.root, "home/ubuntu/.config").mkdirs(); File(session.root, "home/ubuntu/.config/user-dirs.dirs").writeText("XDG_DOWNLOAD_DIR=\"\$HOME/ดาวน์โหลด\"\n")
        val u = Uri.parse("content://org.other/1"); val names = arrayOf("_display_name", "_size")
        Robolectric.setupContentProvider(Other::class.java, "org.other")
        repeat(2) { Shadows.shadowOf(app.contentResolver).registerInputStream(u, ByteArrayInputStream(ByteArray(300_000) { 7 })); val c = Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, u)).setup(); wait(4000) { c.get().isFinishing }; check("a file is taken", c.get().isFinishing, true) }
        val into = File(session.root, "home/ubuntu/ดาวน์โหลด"); println("     " + into.list()?.sorted())
        check("into Downloads, no name twice, nothing half", into.listFiles()?.associate { it.name to it.length() }, mapOf("evil.png" to 300_000L, "evil (1).png" to 300_000L))
        val own = Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://com.vmable.dev.files/ubuntu/etc/passwd"))).setup(); wait(500)
        Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, Uri.fromFile(File(app.filesDir, "own.txt")))).setup(); wait(500)
        check("not our own files", own.get().isFinishing to into.list()?.size, true to 2)
        Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "shared text")).setup(); check("text is on Ubuntu's clipboard", wait(3000) { clipThere() == "shared text" }, true)
        js("globalThis.uris = []; imports.gi.Gio.AppInfo.launch_default_for_uri_async = (u, c, x, f) => { uris.push(u); f(null, null); }; imports.gi.Gio.AppInfo.launch_default_for_uri_finish = () => true; 1")
        Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.org/x y".substringBefore(' '))).setup(); check("a link opens in Ubuntu", wait(3000) { js("uris.join(' ')") == "https://example.org/x" }, true)

        // ---- who may say what
        fun other(member: String, sig: String, vararg a: Any) = shell.call("com.vmable.Desktop", "/com/vmable/Together", "com.vmable.Together", member, sig, a.toList())
        val before = clip.primaryClip?.getItemAt(0)?.text.toString(); other("Copied", "s", "from someone else"); wait(700); check("another program cannot write Android's clipboard this way", clip.primaryClip?.getItemAt(0)?.text.toString(), before)
        js("global.context.unsafe_mode = false; setTimeout(() => { global.context.unsafe_mode = true; }, 1000); 1")     // which lets everyone in, for the tests
        check("nor GNOME's", runCatching { shell.call("org.gnome.Shell", "/com/vmable/Together", "com.vmable.Together", "Copy", "s", listOf("x")) }.isFailure, true); wait(1500)
        check("a message of 17 MB is refused", runCatching { other("Copied", "s", "a".repeat(17 shl 20)) }.exceptionOrNull().let { (it as? DBusError)?.name }, "org.freedesktop.DBus.Error.LimitsExceeded")
        copyThere("still here"); check("and all goes on", wait(3000) { clip.primaryClip?.getItemAt(0)?.text == "still here" }, true)
        over()
    }

    /** Another app that gives its file a dangerous name. */
    class Other : ContentProvider() {
        override fun onCreate() = true
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = android.database.MatrixCursor(arrayOf("_display_name", "_size")).apply { addRow(arrayOf<Any>("../../.config/evil.png", 300_000L)) }
        override fun getType(u: Uri) = "image/png"
        override fun insert(u: Uri, v: ContentValues?) = null
        override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    }
}
