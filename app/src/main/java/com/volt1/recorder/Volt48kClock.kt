package com.volt1.recorder

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build

/**
 * Asks Android to run the Volt 1 at 48 kHz.
 *
 * The Volt 1 has one clock for input and output, so when Android opens its
 * playback side at 96 kHz the capture side runs at 96 kHz too, and a 48 kHz
 * recording would be resampled (which this app refuses). On Android 14+ an
 * app may choose the mixer format of a USB output
 * (setPreferredMixerAttributes); it takes effect while the app plays, so a
 * silent looping track keeps the output - and the shared clock - at 48 kHz
 * for the duration of the take. Nothing is audible.
 *
 * Returns null when this is not possible (older Android, no Volt output,
 * no 48 kHz mixer format); the capture-path validation stays the judge.
 */
class Volt48kClock private constructor(
    private val audioManager: AudioManager,
    private val output: AudioDeviceInfo,
    private val attributes: AudioAttributes,
    private val track: AudioTrack
) {
    @android.annotation.TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun release() {
        runCatching { track.stop() }
        runCatching { track.release() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { audioManager.clearPreferredMixerAttributes(attributes, output) }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val FRAMES = 4_800

        @android.annotation.TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        fun acquire(audioManager: AudioManager): Volt48kClock? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null

            val output = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                (it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET) &&
                    Volt1Device.isVolt1Name(it.productName)
            } ?: return null

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            val mixer = runCatching { audioManager.getSupportedMixerAttributes(output) }
                .getOrNull()
                .orEmpty()
                .filter { it.format.sampleRate == SAMPLE_RATE }
                .maxByOrNull { encodingRank(it.format.encoding) }
                ?: return null

            val applied = runCatching {
                audioManager.setPreferredMixerAttributes(attributes, output, mixer)
            }.getOrDefault(false)
            if (!applied) return null

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(FRAMES * 4)
                    .build()
                    .apply {
                        write(ShortArray(FRAMES * 2), 0, FRAMES * 2)
                        setLoopPoints(0, FRAMES, -1)
                        setPreferredDevice(output)
                        play()
                    }
            }.getOrNull()

            if (track == null) {
                runCatching { audioManager.clearPreferredMixerAttributes(attributes, output) }
                return null
            }
            return Volt48kClock(audioManager, output, attributes, track)
        }

        /** Prefer formats that carry 24-bit audio unchanged. */
        private fun encodingRank(encoding: Int): Int = when (encoding) {
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 4
            AudioFormat.ENCODING_PCM_32BIT -> 3
            AudioFormat.ENCODING_PCM_FLOAT -> 2
            else -> 1
        }

    }
}
