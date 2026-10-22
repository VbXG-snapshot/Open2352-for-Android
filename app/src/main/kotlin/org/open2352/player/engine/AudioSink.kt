package org.open2352.player.engine

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** PCM sink boundary. CdPlayer serializes calls outside its control monitor. */
interface AudioSink {
    fun play()
    fun pause()
    fun flush()
    fun stop()
    fun release()
    fun write(data: ByteArray, offset: Int, length: Int): Int
    val playbackHeadPosition: Int
}

internal class AudioTrackSink(private val track: AudioTrack) : AudioSink {
    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun flush() = track.flush()
    override fun stop() = track.stop()
    override fun release() = track.release()
    override fun write(data: ByteArray, offset: Int, length: Int) = track.write(data, offset, length)
    override val playbackHeadPosition: Int get() = track.playbackHeadPosition

    companion object {
        fun create(): AudioSink {
            val min = AudioTrack.getMinBufferSize(44100, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            return AudioTrackSink(AudioTrack(AudioManager.STREAM_MUSIC, 44100, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 32768), AudioTrack.MODE_STREAM))
        }
    }
}
