// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45), MIT License.
// Copyright (c) 2026 Atsushi Nakamura. Adapted for hogo-panel.
package io.github.ysogabe.hogo.panel.muse

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class GatedMuseAudio : MuseCallAudio {
    private val micLock = Any()
    private val micGen = AtomicLong()
    @Volatile private var micOpen = false
    private var recorder: AudioRecord? = null
    @Volatile private var closed = false

    @SuppressLint("MissingPermission")
    override fun openMic(onFrame: (ByteArray) -> Unit) {
        synchronized(micLock) {
            check(!closed)
            closeMicNow()
            val generation = micGen.get()
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val buffer = maxOf(minimum, RealtimeVoiceCall.FRAME_BYTES * 8) * 2
            val input = sequenceOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
                .firstNotNullOfOrNull { source ->
                    runCatching {
                        AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer)
                            .let { candidate ->
                                try {
                                    check(candidate.state == AudioRecord.STATE_INITIALIZED)
                                    candidate.startRecording()
                                    check(candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                                    candidate
                                } catch (failure: Exception) {
                                    releaseMic(candidate)
                                    throw failure
                                }
                            }
                    }.getOrNull()
                } ?: error("Muse microphone unavailable")
            recorder = input
            micOpen = true
            Thread({
                try {
                    val frame = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES)
                    var offset = 0
                    var errors = 0
                    while (micOpen && micGen.get() == generation) {
                        val read = input.read(frame, offset, frame.size - offset)
                        if (read <= 0) {
                            if (read == AudioRecord.ERROR_DEAD_OBJECT || ++errors >= 5) break
                            continue
                        }
                        errors = 0
                        offset += read
                        if (offset == frame.size) {
                            val bytes = ByteArray(frame.size * 2)
                            frame.forEachIndexed { i, sample ->
                                bytes[i * 2] = sample.toByte()
                                bytes[i * 2 + 1] = (sample.toInt() shr 8).toByte()
                            }
                            if (micOpen && micGen.get() == generation) onFrame(bytes)
                            offset = 0
                        }
                    }
                } catch (_: Exception) {
                    // The recorder may be released while a read is in flight.
                } finally {
                    synchronized(micLock) {
                        if (recorder === input) closeMicNow()
                    }
                }
            }, "muse-mic-capture").apply { isDaemon = true }.start()
        }
    }

    override fun closeMicNow() {
        micOpen = false
        micGen.incrementAndGet()
        synchronized(micLock) {
            micOpen = false
            recorder?.let(::releaseMic)
            recorder = null
        }
    }

    private fun releaseMic(input: AudioRecord) {
        runCatching { input.stop() }
        runCatching { input.release() }
    }

    private class Playback(val pcm: ByteArray, val done: () -> Unit)
    private val playback = Executors.newSingleThreadExecutor { Thread(it, "muse-audio-play").apply { isDaemon = true } }
    private val cleanup = Executors.newSingleThreadExecutor { Thread(it, "muse-audio-release").apply { isDaemon = true } }
    private val chimes = Executors.newSingleThreadExecutor { Thread(it, "muse-chime").apply { isDaemon = true } }
    private val queueLock = Any()
    private val writeLock = Any()
    private val queue = ArrayDeque<Playback>()
    private val pending = ArrayDeque<Playback>()
    private var playGen = 0L
    private var running = false
    private var bytes = 0
    private var writtenSamples = 0L
    private var track: AudioTrack? = null

    val queuedPlaybackBytes: Int get() = synchronized(queueLock) { if (track == null) 0 else bytes }

    override fun playPcm(chunk: VoicePcmChunk, onPlayed: () -> Unit) {
        val accepted = synchronized(queueLock) {
            if (closed || chunk.pcm.size > RealtimeVoiceCall.MAX_PLAYBACK_BYTES - bytes) false
            else {
                queue.addLast(Playback(chunk.pcm, onPlayed))
                bytes += chunk.pcm.size
                if (!running) {
                    running = true
                    val generation = playGen
                    playback.execute { drain(generation) }
                }
                true
            }
        }
        if (!accepted) onPlayed()
    }

    private fun drain(generation: Long) {
        try {
            while (true) {
                val item = synchronized(queueLock) {
                    if (playGen != generation) return
                    queue.removeFirstOrNull()
                }
                if (item != null) {
                    val samples = runCatching {
                        synchronized(writeLock) {
                            val output = synchronized(queueLock) {
                                if (playGen != generation) return
                                track ?: buildTrack(AudioTrack.MODE_STREAM, AudioAttributes.CONTENT_TYPE_SPEECH,
                                    maxOf(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO,
                                        AudioFormat.ENCODING_PCM_16BIT), RealtimeVoiceCall.FRAME_BYTES * 4))
                                    .also { track = it; it.play() }
                            }
                            var offset = 0
                            while (offset < item.pcm.size && synchronized(queueLock) { playGen == generation }) {
                                val length = minOf(RealtimeVoiceCall.FRAME_BYTES, item.pcm.size - offset)
                                val size = output.write(item.pcm, offset, length, AudioTrack.WRITE_BLOCKING)
                                if (size <= 0) break
                                offset += size
                            }
                            offset / 2
                        }
                    }.getOrDefault(0)
                    synchronized(queueLock) {
                        if (playGen != generation) return
                        if (samples > 0) writtenSamples += samples
                        pending.addLast(item)
                    }
                    continue
                }

                val initialRemaining = remainingSamples(generation) ?: continue
                val minDeadline = SystemClock.elapsedRealtime() + initialRemaining * 1000 / RATE + 250
                var lastRemaining = initialRemaining
                var lastAdvanceAt = SystemClock.elapsedRealtime()
                while (true) {
                    val rem = remainingSamples(generation) ?: break
                    if (rem <= HAL_TAIL_TOLERANCE_SAMPLES) break
                    val now = SystemClock.elapsedRealtime()
                    if (rem < lastRemaining) {
                        lastRemaining = rem
                        lastAdvanceAt = now
                    }
                    if (now >= minDeadline && now - lastAdvanceAt >= HEAD_STALL_TIMEOUT_MS) break
                    Thread.sleep(15)
                }
                val completed = synchronized(queueLock) {
                    if (playGen != generation) return
                    if (queue.isNotEmpty()) null else pending.toList().also {
                        pending.clear()
                        bytes = 0
                        running = false
                    }
                } ?: continue
                completed.forEach { runCatching(it.done) }
                return
            }
        } catch (_: Exception) {
            stopPlaybackAndFlush()
        }
    }

    private fun remainingSamples(generation: Long): Long? = synchronized(queueLock) {
        if (playGen != generation || queue.isNotEmpty()) return@synchronized null
        val head = runCatching { track?.playbackHeadPosition }.getOrNull() ?: return@synchronized 0
        (writtenSamples - (head.toLong() and 0xffffffffL)).coerceAtLeast(0L)
    }

    override fun stopPlaybackAndFlush() {
        val output = synchronized(queueLock) {
            playGen++
            queue.clear()
            pending.clear()
            bytes = 0
            writtenSamples = 0
            running = false
            track.also { track = null }
        } ?: return
        runCatching { output.pause() }
        runCatching { output.flush() }
        val scheduled = runCatching {
            cleanup.execute {
                synchronized(writeLock) {
                    runCatching { output.stop() }
                    runCatching { output.release() }
                }
            }
        }.isSuccess
        if (!scheduled) {
            runCatching { output.stop() }
            runCatching { output.release() }
        }
    }

    override fun playChime(onComplete: () -> Unit) {
        if (runCatching {
            chimes.execute {
                var output: AudioTrack? = null
                try {
                    val pcm = ShortArray(RATE * 135 / 1000) { i ->
                        val time = i.toDouble() / RATE
                        (6500 * sin(2 * PI * 1046.5 * time) * exp(-30 * time) * minOf(1.0, i / 80.0)).toInt().toShort()
                    }
                    output = buildTrack(AudioTrack.MODE_STATIC, AudioAttributes.CONTENT_TYPE_SONIFICATION, pcm.size * 2)
                    if (output.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) > 0 && !closed) {
                        output.play()
                        Thread.sleep(135)
                    }
                } catch (_: Exception) {
                    // The timing callback still runs if audio output is unavailable.
                } finally {
                    runCatching { output?.release() }
                    onComplete()
                }
            }
        }.isFailure) onComplete()
    }

    fun shutdown() {
        synchronized(queueLock) { closed = true }
        closeMicNow()
        stopPlaybackAndFlush()
        playback.shutdown()
        cleanup.shutdown()
        chimes.shutdown()
    }

    private fun buildTrack(mode: Int, content: Int, buffer: Int): AudioTrack =
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(content).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(mode)
            .setBufferSizeInBytes(buffer)
            .build()

    private companion object {
        const val RATE = RealtimeVoiceCall.SAMPLE_RATE
        const val HAL_TAIL_TOLERANCE_SAMPLES = 240L // 10 ms at 24 kHz
        const val HEAD_STALL_TIMEOUT_MS = 1_500L
    }
}
