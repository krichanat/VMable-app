package com.vmable.dev.linux

import com.vmable.dev.engine.NativeBridge

/**
 * The device's video chip in Ubuntu: OBS records with it (native/encoder), VLC and Chrome play with it (native/decoder). All the work is in
 * cpp/encoder.cpp and cpp/decoder.cpp.
 */
class VideoChip(private val linux: LinuxSession) : Service {
    override fun start(system: Bus, session: Bus) = check(NativeBridge.startVideo(linux.root.path)) { "no socket for the video chip" }
    override fun stop() = NativeBridge.stopVideo()
}
