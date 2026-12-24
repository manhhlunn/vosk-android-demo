package com.example.aitranslator.audio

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
 * Tối ưu hóa cho Vosk Speech-to-Text: 16kHz, 16-bit Mono PCM, 100ms chunk latency.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class AudioCaptureManager(
    private val config: AudioPlaybackCaptureConfiguration,
    val sampleRate: Int = 16000
) {
    private val releaseLock = Any()
    private var recorder: AudioRecord? = null

    private val chunkDurationMs = 100
    private val chunkSize: Int = (sampleRate * chunkDurationMs) / 1000 // 1600 shorts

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

    private fun releaseRecorderOnce(target: AudioRecord?) {
        if (target == null) return
        synchronized(releaseLock) {
            if (recorder !== target) return
            recorder = null
            try {
                if (target.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    target.stop()
                }
            } catch (e: Exception) {
                Log.w("AudioCapture", "Error stopping AudioRecord: ${e.message}")
            }
            try {
                target.release()
            } catch (e: Exception) {
                Log.e("AudioCapture", "Error releasing AudioRecord", e)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startCapturing(
        scope: CoroutineScope,
        onError: (String) -> Unit = {},
        onAudioData: (ShortArray, Int) -> Unit
    ) {
        if (isRecording) return

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val createdRecorder = try {
            AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(hardwareBufferSizeInBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: SecurityException) {
            Log.e("AudioCapture", "Missing RECORD_AUDIO permission", e)
            onError("Thiếu quyền Ghi âm (RECORD_AUDIO). Hãy cấp quyền và thử lại.")
            return
        } catch (e: Exception) {
            Log.e("AudioCapture", "Failed to build AudioRecord", e)
            onError("Không khởi tạo được thu âm nội bộ: ${e.message}")
            return
        }

        synchronized(releaseLock) {
            recorder = createdRecorder
        }

        if (createdRecorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e("AudioCapture", "Failed to initialize AudioRecord with 16kHz Mono 16-bit PCM")
            releaseRecorderOnce(createdRecorder)
            onError("AudioRecord chưa sẵn sàng (kiểm tra quyền RECORD_AUDIO hoặc thiết bị).")
            return
        }

        isRecording = true
        try {
            createdRecorder.startRecording()
        } catch (e: Exception) {
            isRecording = false
            releaseRecorderOnce(createdRecorder)
            Log.e("AudioCapture", "startRecording failed", e)
            onError("Không thể bắt đầu thu âm: ${e.message}")
            return
        }

        Log.d("AITranslator", "AudioRecord started: $sampleRate Hz, Chunk: $chunkSize samples (${chunkDurationMs}ms)")

        captureJob = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(chunkSize)
            try {
                while (isActive && isRecording) {
                    val readSize = createdRecorder.read(buffer, 0, buffer.size)
                    if (readSize > 0) {
                        if (isActive && isRecording) {
                            onAudioData(buffer, readSize)
                        }
                    } else if (readSize < 0) {
                        if (isRecording && isActive) {
                            Log.e("AudioCapture", "AudioRecord.read error code=$readSize")
                            isRecording = false
                            onError("Thu âm nội bộ bị gián đoạn (mã lỗi $readSize).")
                        }
                        break
                    }
                }
            } catch (e: CancellationException) {
                Log.d("AITranslator", "Audio capture coroutine cancelled cleanly")
                throw e
            } catch (e: Exception) {
                if (isRecording) {
                    Log.e("AudioCapture", "Error in AudioCapture coroutine", e)
                    isRecording = false
                    onError("Lỗi luồng thu âm: ${e.message}")
                }
            } finally {
                isRecording = false
                releaseRecorderOnce(createdRecorder)
                Log.d("AITranslator", "Audio capture coroutine finished")
            }
        }
    }

    fun stopCapturing() {
        isRecording = false
        val activeJob = captureJob
        captureJob = null

        val activeRecorder = synchronized(releaseLock) { recorder }
        if (activeRecorder != null) {
            try {
                if (activeRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    activeRecorder.stop()
                }
            } catch (e: Exception) {
                Log.w("AudioCapture", "Error stopping AudioRecord: ${e.message}")
            }
        }

        activeJob?.cancel()
        if (activeJob == null || activeJob.isCompleted) {
            releaseRecorderOnce(activeRecorder)
        }
    }
}
