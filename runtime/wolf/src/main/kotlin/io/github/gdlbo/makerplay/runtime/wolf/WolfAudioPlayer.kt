package io.github.gdlbo.makerplay.runtime.wolf

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import java.io.File

/**
 * Minimal BGM/SE playback for the WOLF runtime (milestone 7): loops BGM from
 * the deployment's media folders via MediaPlayer. Failures degrade to no-op —
 * a missing or unsupported file must never crash playback.
 */
class WolfAudioPlayer {

    private var bgm: MediaPlayer? = null
    private var bgmSource: ByteArrayMediaSource? = null
    private var currentBgmPath: String? = null

    fun playBgm(file: File, volume: Float = 1.0f) {
        if (!file.isFile) return
        if (currentBgmPath == file.canonicalPath) return // already playing
        stopBgm()
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            player.setDataSource(file.canonicalPath)
            player.isLooping = true
            player.setVolume(volume, volume)
            player.prepareAsync()
            player.setOnPreparedListener { it.start() }
            bgm = player
            currentBgmPath = file.canonicalPath
        }
    }

    fun playBgm(path: String, read: () -> ByteArray, volume: Float = 1.0f) {
        if (currentBgmPath == path) return
        stopBgm()
        val source = ByteArrayMediaSource(read())
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            player.setDataSource(source)
            player.isLooping = true
            player.setVolume(volume, volume)
            player.setOnPreparedListener { it.start() }
            player.setOnErrorListener { _, what, extra ->
                android.util.Log.w("WolfRuntime", "Archived BGM playback failed: $what/$extra")
                stopBgm()
                true
            }
            player.prepareAsync()
            bgm = player
            bgmSource = source
            currentBgmPath = path
        } catch (e: Exception) {
            player.release()
            source.close()
            throw e
        }
    }

    fun stopBgm() {
        runCatching {
            bgm?.stop()
            bgm?.release()
        }
        bgm = null
        bgmSource?.close()
        bgmSource = null
        currentBgmPath = null
    }

    /** Fire-and-forget sound effect; each call uses an isolated player. */
    fun playSe(file: File, volume: Float = 1.0f) {
        if (!file.isFile) return
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(file.canonicalPath)
            player.setVolume(volume, volume)
            player.setOnCompletionListener { it.release() }
            // start() must wait for prepare; calling it on a not-yet-prepared
            // player throws INVALID_OPERATION (-38).
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
        }
    }

    fun playSe(data: ByteArray, volume: Float = 1.0f) {
        val source = ByteArrayMediaSource(data)
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(source)
            player.setVolume(volume, volume)
            player.setOnCompletionListener { it.release(); source.close() }
            player.setOnErrorListener { _, _, _ -> player.release(); source.close(); true }
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
        } catch (e: Exception) {
            player.release()
            source.close()
            throw e
        }
    }

    fun release() = stopBgm()

    private class ByteArrayMediaSource(private var data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= data.size) return -1
            val count = minOf(size, data.size - position.toInt())
            data.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() { data = ByteArray(0) }
    }
}
