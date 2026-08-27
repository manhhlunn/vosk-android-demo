package com.example.aitranslator

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Quản lý thu âm nội bộ từ hệ thống (Internal Audio Capture)
 * Tối ưu hóa cho Vosk Speech-to-Text: 16kHz, 16-bit Mono PCM, 100ms chunk latency
 * Sử dụng Kotlin Coroutines trên Dispatchers.IO để tối đa hóa hiệu năng và tiết kiệm tài nguyên.
 */
class AudioCaptureManager(
    private val config: AudioPlaybackCaptureConfiguration,
    val sampleRate: Int = 16000
) {
    private var recorder: AudioRecord? = null
    
    // Chunk size: 100ms (1600 samples ở 16kHz) giúp nhận diện realtime cực nhạy, độ trễ thấp
    private val chunkDurationMs = 100
    private val chunkSize: Int = (sampleRate * chunkDurationMs) / 1000 // 1600 shorts

    // Buffer phần cứng nội bộ của AudioRecord: ít nhất 2 giây để tránh tràn/mất sample âm thanh
    private val minHardwareBufBytes: Int = AudioRecord.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    )
    private val hardwareBufferSizeInBytes: Int =
        minHardwareBufBytes.coerceAtLeast(sampleRate * 2 * 2)

    @Volatile
    private var isRecording = false
    private var captureJob: Job? = null

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    fun startCapturing(scope: CoroutineScope, onAudioData: (ShortArray, Int) -> Unit) {
        if (isRecording) return

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        recorder = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(hardwareBufferSizeInBytes)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        if (recorder?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e("AudioCapture", "Failed to initialize AudioRecord with 16kHz Mono 16-bit PCM")
            return
        }

        isRecording = true
        recorder?.startRecording()
        Log.d("AITranslator", "AudioRecord started: $sampleRate Hz, Chunk: $chunkSize samples (${chunkDurationMs}ms)")

        captureJob = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(chunkSize)
            var logCounter = 0
            try {
                while (isActive && isRecording) {
                    val rec = recorder ?: break
                    // Đọc chính xác từng chunk 100ms
                    val readSize = rec.read(buffer, 0, buffer.size)
                    if (logCounter++ % 100 == 0) {
                        Log.d("AITranslator", "AudioCapture: streaming chunk of $readSize shorts")
                    }
                    if (readSize > 0 && isActive && isRecording) {
                        onAudioData(buffer, readSize)
                    }
                }
            } catch (e: CancellationException) {
                Log.d("AITranslator", "Audio capture coroutine cancelled cleanly")
            } catch (e: Exception) {
                Log.e("AITranslator", "Error in AudioCapture coroutine", e)
            } finally {
                Log.d("AITranslator", "Audio capture coroutine finished")
            }
        }
    }

    fun stopCapturing() {
        isRecording = false
        captureJob?.cancel()
        captureJob = null

        try {
            if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder?.stop()
            }
            recorder?.release()
        } catch (e: Exception) {
            Log.e("AudioCapture", "Error stopping AudioRecord", e)
        } finally {
            recorder = null
        }
    }
}
