package com.vmable.dev.linux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.ui.display.VmDisplayActivity
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.launch

/**
 * What plays, and its buttons, on the other side as well. Ubuntu's programs say it over MPRIS (org.mpris.MediaPlayer2.*), Android's
 * over MediaSession. One player goes each way: the one that plays, or the last one that did.
 * Android lets an app see other apps' sessions only with the right to read notifications ([Sharing.mayListen]).
 * All of this runs on the services' thread. What plays is never put into a log.
 */
class Media(private val linux: LinuxSession, private val apps: AndroidApps) : Service {
    private val context = linux.context
    private val sharing = (context.applicationContext as VmableApp).sharing
    private val handler get() = linux.handler
    private lateinit var bus: Bus
    private var watch: List<Job> = emptyList()

    override fun start(system: Bus, session: Bus) {
        bus = session
        session.onSignal("sender='org.freedesktop.DBus',member='NameOwnerChanged',arg0namespace='org.mpris.MediaPlayer2'",
            { it.member == "NameOwnerChanged" && (it.args.firstOrNull() as? String)?.startsWith(PREFIX) == true }) { m ->
            handler.post { owner(m.args[0] as String, m.args[2] as String) }
        }
        session.onSignal("path='$PATH',interface='${Bus.PROPERTIES}',member='PropertiesChanged'", { it.path == PATH && it.member == "PropertiesChanged" }) { m ->
            handler.post { changed(m.sender.orEmpty(), m.args) }
        }
        session.onSignal("path='$PATH',interface='$PLAYER',member='Seeked'", { it.path == PATH && it.member == "Seeked" }) { m -> handler.post { players[m.sender]?.let(::moved) } }
        session.export(PATH) { iface(ROOT) { root() }; iface(PLAYER) { player() } }
        val scope = (context.applicationContext as VmableApp).controller.scope
        val here = handler.asCoroutineDispatcher()
        watch = listOf(scope.launch(here) { sharing.media.on.collect { on -> if (on) begin() else end() } },
            scope.launch(here) { sharing.allowed.collect { if (sharing.media.on.value) listen() } })
    }

    override fun stop() { watch.forEach(Job::cancel); end(); bus.unexport(PATH) }

    private fun begin() {
        @Suppress("UNCHECKED_CAST") val names = runCatching { bus.call(DBUS, "/org/freedesktop/DBus", DBUS, "ListNames")[0] as List<String> }.getOrDefault(emptyList())
        for (n in names) if (n.startsWith(PREFIX)) runCatching { owner(n, bus.call(DBUS, "/org/freedesktop/DBus", DBUS, "GetNameOwner", "s", listOf(n))[0] as String) }
        listen()
    }

    private fun end() {
        players.clear(); show()
        if (listening) manager.removeOnActiveSessionsChangedListener(sessions)
        listening = false
        follow(null)
    }

    // ---------------------------------------------------------------- Ubuntu's players in Android

    private class Player(val owner: String, val name: String) { val props = HashMap<String, Any>(); var last = 0L; var position = 0L; var at = 0L }
    private val players = HashMap<String, Player>()         // by the program's own number on the bus

    private fun owner(name: String, now: String) {
        players.values.removeAll { it.name == name }
        if (now.isNotEmpty() && name != OURS && sharing.media.on.value) {
            val p = Player(now, name)
            for (i in listOf(ROOT, PLAYER)) runCatching { take(p, bus.call(now, PATH, Bus.PROPERTIES, "GetAll", "s", listOf(i), 2000)[0] as Map<*, *>) }
            players[now] = p
            if (p.playing) p.last = SystemClock.elapsedRealtime()
            where(p)
        }
        show()
    }

    private fun take(p: Player, values: Map<*, *>) { for ((k, v) in values) if (v is Variant) p.props[k as String] = v.value }

    private fun changed(sender: String, args: List<Any>) {
        val p = players[sender] ?: return
        val was = p.playing
        take(p, args[1] as Map<*, *>)
        if (p.playing && !was) p.last = SystemClock.elapsedRealtime()
        moved(p)
    }

    private fun moved(p: Player) { where(p); show() }

    /** MPRIS never announces the position: it has to be asked for. */
    private fun where(p: Player) {
        p.position = runCatching { ((bus.call(p.owner, PATH, Bus.PROPERTIES, "Get", "ss", listOf(PLAYER, "Position"), 2000)[0] as Variant).value as Long) / 1000 }.getOrDefault(0)
        p.at = SystemClock.elapsedRealtime()
    }

    private val Player.playing get() = props["PlaybackStatus"] == "Playing"
    private fun Player.can(what: String) = props[what] == true

    private var session: MediaSession? = null
    private var shown: Player? = null
    private var cover: Pair<String, Bitmap?>? = null
    private val notifications = context.getSystemService(NotificationManager::class.java)

    private fun show() {
        // One that stopped has nothing to show. A page in a browser counts once it has played.
        val p = players.values.filter { it.last > 0 && it.props["PlaybackStatus"] != "Stopped" }.maxWithOrNull(compareBy({ it.playing }, { it.last }))
        shown = p
        if (p == null) { session?.release(); session = null; notifications.cancel(TAG_MEDIA, 0); return }
        val s = session ?: MediaSession(context, "Ubuntu").also {
            it.setCallback(buttons, handler)
            it.setSessionActivity(PendingIntent.getActivity(context, 0, Intent(context, VmDisplayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
            it.isActive = true
            session = it
        }
        val about = p.props["Metadata"] as? Map<*, *> ?: emptyMap<Any, Any>()
        fun value(key: String) = (about[key] as? Variant)?.value
        val name = p.props["Identity"] as? String ?: "Ubuntu"
        val title = (value("xesam:title") as? String)?.take(LONGEST).orEmpty().ifEmpty { name }
        val artist = (value("xesam:artist") as? List<*>)?.joinToString(", ")?.take(LONGEST).orEmpty()
        val art = picture(value("mpris:artUrl") as? String ?: "")
        s.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title).putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, (value("xesam:album") as? String)?.take(LONGEST).orEmpty())
            .putLong(MediaMetadata.METADATA_KEY_DURATION, (value("mpris:length") as? Number)?.let { it.toLong() / 1000 } ?: -1)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art).build())
        var can = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
        if (p.can("CanPlay")) can = can or PlaybackState.ACTION_PLAY
        if (p.can("CanPause")) can = can or PlaybackState.ACTION_PAUSE
        if (p.can("CanGoNext")) can = can or PlaybackState.ACTION_SKIP_TO_NEXT
        if (p.can("CanGoPrevious")) can = can or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (p.can("CanSeek")) can = can or PlaybackState.ACTION_SEEK_TO
        s.setPlaybackState(PlaybackState.Builder().setActions(can)
            .setState(if (p.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, p.position, ((p.props["Rate"] as? Double) ?: 1.0).toFloat(), p.at).build())
        // Android draws its own player from the session; the notification is what makes it do so.
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_media), NotificationManager.IMPORTANCE_LOW))
        notifications.notify(TAG_MEDIA, 0, Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_vm).setContentTitle(title).setContentText(artist).setSubText(name)
            .setLargeIcon(art).setOngoing(p.playing).setCategory(Notification.CATEGORY_TRANSPORT).setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(s.controller.sessionActivity).setStyle(Notification.MediaStyle().setMediaSession(s.sessionToken)).build())
    }

    /** The cover, from a file of Ubuntu's. One on the web is left out: the app does not go there for it. */
    private fun picture(uri: String): Bitmap? {
        cover?.let { if (it.first == uri) return it.second }
        val made = runCatching {
            val file = File(linux.root, Uri.parse(uri).takeIf { it.scheme == "file" }?.path ?: return@runCatching null).canonicalFile
            if (!file.startsWith(linux.root.canonicalFile) || !file.isFile || file.length() > MOST) null
            else ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / COVER))
            }
        }.getOrNull()
        cover = uri to made
        return made
    }

    private val buttons = object : MediaSession.Callback() {
        private fun press(what: String, sig: String = "", args: List<Any> = emptyList()) { shown?.let { p -> runCatching { bus.tell(p.owner, PATH, PLAYER, what, sig, args) } } }
        override fun onPlay() = press("Play")
        override fun onPause() = press("Pause")
        override fun onStop() = press("Stop")
        override fun onSkipToNext() = press("Next")
        override fun onSkipToPrevious() = press("Previous")
        override fun onSeekTo(ms: Long) {
            val p = shown ?: return
            val track = ((p.props["Metadata"] as? Map<*, *>)?.get("mpris:trackid") as? Variant)?.value as? String
            // Some programs give no name for the track, or one that is no path: those only move by a distance.
            if (track != null && track.startsWith("/")) press("SetPosition", "ox", listOf(track, ms * 1000))
            else press("Seek", "x", listOf((ms - (p.position + if (p.playing) SystemClock.elapsedRealtime() - p.at else 0)) * 1000))
        }
    }

    // ---------------------------------------------------------------- Android's player in Ubuntu

    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { choose(it.orEmpty()) }
    private var listening = false
    private var all: List<MediaController> = emptyList()
    private var now: MediaController? = null
    private var named = false

    private fun listen() {
        if (!sharing.mayListen()) { if (listening) { manager.removeOnActiveSessionsChangedListener(sessions); listening = false }; return follow(null) }
        if (listening) return
        runCatching { manager.addOnActiveSessionsChangedListener(sessions, sharing.listener, handler); listening = true; choose(manager.getActiveSessions(sharing.listener)) }
            .onFailure { Log.w(TAG, "Android's players: ${it.javaClass.simpleName}") }
    }

    /** Android puts the one that matters most first. */
    private fun choose(list: List<MediaController>) {
        all = list.filter { it.packageName != context.packageName && it.playbackState?.let(::alive) == true }
        follow(all.firstOrNull { it.playbackState?.state in PLAYS } ?: all.firstOrNull())
    }

    private fun alive(s: PlaybackState) = s.state !in listOf(PlaybackState.STATE_NONE, PlaybackState.STATE_STOPPED, PlaybackState.STATE_ERROR)

    private fun follow(c: MediaController?) {
        if (c?.sessionToken == now?.sessionToken) { if (c != null) tell(); return }
        now?.unregisterCallback(changes)
        now = c
        if (named) runCatching { bus.call(DBUS, "/org/freedesktop/DBus", DBUS, "ReleaseName", "s", listOf(OURS)) }
        named = false
        if (c == null) return
        c.registerCallback(changes, handler)
        tell()
        // Under a new name each time, GNOME reads all of it again.
        runCatching { bus.own(OURS); named = true }
    }

    private val changes = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { again() }
        override fun onMetadataChanged(metadata: MediaMetadata?) { again() }
        override fun onSessionDestroyed() { again() }
        private fun again() { if (sharing.mayListen()) runCatching { choose(manager.getActiveSessions(sharing.listener)) } else follow(null) }
    }

    private fun tell() {
        val c = now ?: return
        val state = c.playbackState; val about = c.metadata
        val app = runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(c.packageName, 0)).toString() } }.getOrDefault("Android")
        val can = state?.actions ?: 0
        fun text(vararg keys: String) = keys.firstNotNullOfOrNull { about?.getText(it)?.toString()?.takeIf(String::isNotBlank) }?.take(LONGEST).orEmpty()
        val metadata = LinkedHashMap<String, Variant>()
        metadata["mpris:trackid"] = Variant("o", "/com/vmable/track")
        metadata["xesam:title"] = Variant("s", text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE).ifEmpty { app })
        metadata["xesam:artist"] = Variant("as", listOf(text(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)))
        metadata["xesam:album"] = Variant("s", text(MediaMetadata.METADATA_KEY_ALBUM))
        val length = about?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0
        if (length > 0) metadata["mpris:length"] = Variant("x", length * 1000)
        art(about)?.let { metadata["mpris:artUrl"] = Variant("s", it) }
        bus.update(PATH, ROOT, "Identity" to app, "DesktopEntry" to apps.entry(c.packageName))
        bus.update(PATH, PLAYER, "Metadata" to metadata,
            "PlaybackStatus" to if (state?.state in PLAYS) "Playing" else "Paused",
            "CanGoNext" to (can and PlaybackState.ACTION_SKIP_TO_NEXT != 0L), "CanGoPrevious" to (can and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L),
            "CanSeek" to (can and PlaybackState.ACTION_SEEK_TO != 0L && length > 0), "CanPlay" to true, "CanPause" to true)
    }

    private var drawn: Pair<Int, String?>? = null
    private var number = 0

    /** Where Ubuntu finds the cover. A new name for each: programs keep what they read under the old one. */
    private fun art(about: MediaMetadata?): String? {
        val b = about?.run { getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: getBitmap(MediaMetadata.METADATA_KEY_ART) ?: getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) } ?: return null
        val id = b.generationId * 31 + b.width
        drawn?.let { if (it.first == id) return it.second }
        val dir = "/run/user/${android.os.Process.myUid()}"
        val made = runCatching {
            val scale = minOf(1f, COVER.toFloat() / maxOf(b.width, b.height))
            val small = Bitmap.createScaledBitmap(if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b,
                (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true)
            File(linux.root, "$dir/vmable-cover-${number}.jpg").delete()
            val name = "$dir/vmable-cover-${++number}.jpg"
            File(linux.root, name).outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            "file://$name"
        }.getOrNull()
        drawn = id to made
        return made
    }

    private fun Interface.root() {
        prop("Identity", "s", "Android"); prop("DesktopEntry", "s", "")
        prop("CanQuit", "b", false); prop("CanRaise", "b", true); prop("HasTrackList", "b", false)
        prop("SupportedUriSchemes", "as", emptyList<String>()); prop("SupportedMimeTypes", "as", emptyList<String>())
        method("Raise") { now?.packageName?.let(apps::launch); emptyList() }
        method("Quit") { emptyList() }
    }

    private fun Interface.player() {
        fun button(name: String, input: String = "", what: MediaController.TransportControls.(Call) -> Unit) =
            method(name, input) { call -> handler.post { runCatching { now?.transportControls?.what(call) } }; emptyList() }
        prop("PlaybackStatus", "s", "Stopped"); prop("Metadata", "a{sv}", emptyMap<String, Variant>())
        prop("Rate", "d", 1.0); prop("MinimumRate", "d", 1.0); prop("MaximumRate", "d", 1.0); prop("Volume", "d", 1.0)
        for (c in listOf("CanGoNext", "CanGoPrevious", "CanPlay", "CanPause", "CanSeek")) prop(c, "b", false)
        prop("CanControl", "b", true)
        live("Position", "x") { position() * 1000 }
        button("Play") { play() }; button("Pause") { pause() }; button("Stop") { stop() }
        button("PlayPause") { if (now?.playbackState?.state in PLAYS) pause() else play() }
        button("Next") { skipToNext() }; button("Previous") { skipToPrevious() }
        button("Seek", "x") { seekTo((position() + it.arg<Long>(0) / 1000).coerceAtLeast(0)) }
        button("SetPosition", "ox") { seekTo((it.arg<Long>(1) / 1000).coerceAtLeast(0)) }
        method("OpenUri", "s") { throw DBusError.notSupported("OpenUri") }
        signal("Seeked", "x")
    }

    private fun position(): Long {
        val s = now?.playbackState ?: return 0
        if (s.position < 0) return 0
        return if (s.state == PlaybackState.STATE_PLAYING) s.position + ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong() else s.position
    }

    private companion object {
        const val TAG = "VMableMedia"
        const val DBUS = "org.freedesktop.DBus"
        const val PREFIX = "org.mpris.MediaPlayer2."
        const val OURS = "org.mpris.MediaPlayer2.vmable_android"
        const val PATH = "/org/mpris/MediaPlayer2"
        const val ROOT = "org.mpris.MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"
        const val CHANNEL = "media"
        const val TAG_MEDIA = "media"
        const val LONGEST = 500
        const val COVER = 512
        const val MOST = 10L shl 20
        val PLAYS = listOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING,
            PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS)
    }
}
