package com.vmable.dev.linux

import android.Manifest
import android.database.ContentObserver
import android.media.AudioManager
import android.provider.Settings
import android.util.Log
import com.vmable.dev.engine.NativeBridge
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * The device's speaker and microphone in Ubuntu. The sound itself goes through cpp/sound.cpp; this makes
 * GNOME's volume slider and Android's media volume the same thing.
 */
class Sound(private val linux: LinuxSession) : Service {
    private val audio = linux.context.getSystemService(AudioManager::class.java)
    private val top = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    @Volatile private var step = -1          // the volume that both sides show
    private val observer = object : ContentObserver(linux.handler) {
        override fun onChange(selfChange: Boolean) = show()
    }

    override fun start(system: Bus, session: Bus) {
        check(NativeBridge.startSound(linux.root.path)) { "no socket for the sound" }
        permissionsChanged()
        show()
        linux.context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        thread(name = "sound-events") {
            while (true) when (val e = NativeBridge.nextSoundEvent()) {
                NativeBridge.SOUND_OVER -> break
                NativeBridge.SOUND_MICROPHONE_WANTED -> linux.ask(Manifest.permission.RECORD_AUDIO)
                else -> {
                    step = (e * top / 65536f).roundToInt()
                    runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0) }.onFailure { Log.w("VMableSound", "volume", it) }
                }
            }
        }
    }

    override fun stop() {
        linux.context.contentResolver.unregisterContentObserver(observer)
        NativeBridge.stopSound()
    }

    fun permissionsChanged() { if (linux.allowed(Manifest.permission.RECORD_AUDIO)) NativeBridge.allowMicrophone() }

    /** Android's volume changed: the buttons, or another app. */
    private fun show() {
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (now == step) return
        step = now
        NativeBridge.showVolume(now * 65536 / top)
    }
}
