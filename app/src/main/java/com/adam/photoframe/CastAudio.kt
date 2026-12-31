package com.adam.photoframe

import android.content.Context
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import com.adam.photoframe.airplay.AacEncoder
import java.nio.ByteBuffer

/**
 * Taps decoded PCM out of the viewer/slideshow ExoPlayer so AirPlay can send the clip's SOUND to the TV
 * alongside the frames. A [TeeAudioProcessor] in the player's audio chain forwards every PCM buffer here
 * while passing it through unchanged (the player's own volume is 0 when casting, so nothing plays on the
 * frame). Whichever [AacEncoder] is currently casting registers via [attach]; when none is attached the
 * PCM is simply dropped. Build players with [buildPlayer] instead of a bare ExoPlayer.Builder so the tap
 * is in place.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object CastAudio {

    @Volatile private var encoder: AacEncoder? = null

    fun attach(enc: AacEncoder) { encoder = enc }
    fun detach(enc: AacEncoder) { if (encoder === enc) encoder = null }

    private fun onPcm(buffer: ByteBuffer, rate: Int, ch: Int, pcmFloat: Boolean) {
        encoder?.onPcm(buffer, rate, ch, pcmFloat)
    }

    /** An ExoPlayer whose audio chain tees PCM to [onPcm]. Use everywhere a castable clip plays. */
    fun buildPlayer(context: Context): ExoPlayer {
        val audioSink = DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf(TeeAudioProcessor(Sink())))
            .build()
        val factory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = audioSink
        }
        return ExoPlayer.Builder(context, factory).build()
    }

    private class Sink : TeeAudioProcessor.AudioBufferSink {
        @Volatile private var rate = 48000
        @Volatile private var ch = 2
        @Volatile private var pcmFloat = false
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            rate = sampleRateHz; ch = channelCount; pcmFloat = encoding == C.ENCODING_PCM_FLOAT
        }
        override fun handleBuffer(buffer: ByteBuffer) = onPcm(buffer, rate, ch, pcmFloat)
    }
}
