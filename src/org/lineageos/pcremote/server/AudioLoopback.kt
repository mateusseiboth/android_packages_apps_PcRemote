package org.lineageos.pcremote.server

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.audiopolicy.AudioMix
import android.media.audiopolicy.AudioMixingRule
import android.media.audiopolicy.AudioPolicy
import android.util.Log

/**
 * A copy of what apps play, for the clients: an audio policy mix that loops media, game and
 * unspecified playback back to a recorder while it keeps playing here (MODIFY_AUDIO_ROUTING,
 * CAPTURE_AUDIO_OUTPUT). 44.1 kHz stereo 16 bit, the format the server offers.
 */
class AudioLoopback(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var policy: AudioPolicy? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    fun start() {
        if (running) return
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            // A mix is defined for playback; the recorder gets the matching input mask.
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val rule = AudioMixingRule.Builder().apply {
            CAPTURED_USAGES.forEach { usage ->
                addRule(AudioAttributes.Builder().setUsage(usage).build(), AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE)
            }
            // No allowPrivilegedPlaybackCapture: a privileged mix is limited to 16 kHz mono
            // (AudioMix.canBeUsedForPrivilegedMediaCapture). Apps that opt out of capture stay
            // silent for clients, everything else comes through at full quality.
        }.build()
        val mix = AudioMix.Builder(rule)
            .setFormat(format)
            .setRouteFlags(AudioMix.ROUTE_FLAG_LOOP_BACK_RENDER)
            .build()
        val built = AudioPolicy.Builder(context).addMix(mix).build()
        val registered = audio.registerAudioPolicy(built)
        if (registered != AudioManager.SUCCESS) {
            Log.w(TAG, "audio policy not registered (error $registered); no sound for clients")
            return
        }
        val recorder = runCatching { built.createAudioRecordSink(mix) }
            .onFailure { Log.w(TAG, "no loopback recorder: ${it.javaClass.simpleName}: ${it.message}", it) }
            .getOrNull()
        if (recorder == null) {
            audio.unregisterAudioPolicy(built)
            return
        }
        policy = built
        running = true
        thread = Thread({ pump(recorder) }, "pcremote-audio").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(JOIN_MS)
        thread = null
        policy?.let(audio::unregisterAudioPolicy)
        policy = null
    }

    private fun pump(recorder: AudioRecord) {
        val chunk = ByteArray(CHUNK_BYTES)
        recorder.startRecording()
        try {
            while (running) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) RemoteNative.pushAudio(chunk, read)
            }
        } finally {
            recorder.stop()
            recorder.release()
        }
    }

    private companion object {
        const val TAG = "PcRemote"
        const val RATE = 44100

        /** 20 ms of stereo 16 bit samples: small enough for low latency. */
        const val CHUNK_BYTES = RATE / 50 * 4
        const val JOIN_MS = 500L

        val CAPTURED_USAGES = listOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN,
        )
    }
}
