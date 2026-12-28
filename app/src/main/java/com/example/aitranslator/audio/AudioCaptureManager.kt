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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quản lý thu âm nội bộ từ hệ thống (Internal Audio Capture)
 * Tối ưu hóa cho Vosk Speech-to-Text: 16kHz, 16-bit Mono PCM, 100ms chunk latency.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class AudioCaptureManager(
    private val config: AudioPlaybackCaptureConfiguration,
    val sampleRate: Int = 16000
) {
    private val lifecycleLock = Any()
    private val releaseLock = Any()
    private var recorder: AudioRecord? = null
    private var recorderReleased: AtomicBoolean? = null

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

    private fun releaseRecorderOnce(target: AudioRecord?, releasedFlag: AtomicBoolean?) {
        if (target == null || releasedFlag == null) return
        synchronized(releaseLock) {
            if (!releasedFlag.compareAndSet(false, true)) return
            if (recorder === target) {
                recorder = null
                recorderReleased = null
                isRecording = false
            }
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
        val jobToStart: Job = synchronized(lifecycleLock) {
            synchronized(releaseLock) {
                if (isRecording || !scope.isActive) return
            }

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

            val releasedFlag = AtomicBoolean(false)

            if (createdRecorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("AudioCapture", "Failed to initialize AudioRecord with 16kHz Mono 16-bit PCM")
                releaseRecorderOnce(createdRecorder, releasedFlag)
                onError("AudioRecord chưa sẵn sàng (kiểm tra quyền RECORD_AUDIO hoặc thiết bị).")
                return
            }

            val createdJob = synchronized(releaseLock) {
                if (isRecording || !scope.isActive) {
                    null
                } else {
                    recorder = createdRecorder
                    recorderReleased = releasedFlag
                    isRecording = true
                    val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                        val buffer = ShortArray(chunkSize)
                        try {
                            val started = synchronized(releaseLock) {
                                if (recorder !== createdRecorder || !isRecording || !isActive || releasedFlag.get()) {
                                    false
                                } else {
                                    createdRecorder.startRecording()
                                    true
                                }
                            }
                            if (!started) return@launch
                            Log.d("AITranslator", "AudioRecord started: $sampleRate Hz, Chunk: $chunkSize samples (${chunkDurationMs}ms)")

                            while (isActive && isRecording) {
                                val readSize = createdRecorder.read(buffer, 0, buffer.size)
                                if (readSize > 0) {
                                    if (isActive && isRecording) {
                                        onAudioData(buffer, readSize)
                                    }
                                } else if (readSize == 0) {
                                    delay(10L)
                                } else {
                                    val shouldReport = synchronized(releaseLock) {
                                        if (recorder === createdRecorder && isRecording && isActive) {
                                            isRecording = false
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    if (shouldReport) {
                                        Log.e("AudioCapture", "AudioRecord.read error code=$readSize")
                                        onError("Thu âm nội bộ bị gián đoạn (mã lỗi $readSize).")
                                    }
                                    break
                                }
                            }
                        } catch (e: CancellationException) {
                            Log.d("AITranslator", "Audio capture coroutine cancelled cleanly")
                            throw e
                        } catch (e: Exception) {
                            val shouldReport = synchronized(releaseLock) {
                                if (recorder === createdRecorder && isRecording) {
                                    isRecording = false
                                    true
                                } else {
                                    false
                                }
                            }
                            if (shouldReport) {
                                Log.e("AudioCapture", "Error in AudioCapture coroutine", e)
                                onError("Lỗi luồng thu âm: ${e.message}")
                            }
                        } finally {
                            releaseRecorderOnce(createdRecorder, releasedFlag)
                            Log.d("AITranslator", "Audio capture coroutine finished")
                        }
                    }
                    captureJob = job
                    job
                }
            }

            if (createdJob == null) {
                releaseRecorderOnce(createdRecorder, releasedFlag)
                return
            }

            createdJob.invokeOnCompletion {
                releaseRecorderOnce(createdRecorder, releasedFlag)
            }
            createdJob
        }

        jobToStart.start()
    }

    fun stopCapturing() {
        val activeJob: Job?
        val activeRecorder: AudioRecord?
        val activeReleased: AtomicBoolean?
        synchronized(releaseLock) {
            isRecording = false
            activeJob = captureJob
            captureJob = null
            activeRecorder = recorder
            activeReleased = recorderReleased
            if (activeRecorder != null && activeReleased?.get() == false) {
                try {
                    if (activeRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        activeRecorder.stop()
                    }
                } catch (e: Exception) {
                    Log.w("AudioCapture", "Error stopping AudioRecord: ${e.message}")
                }
            }
        }

        activeJob?.cancel()
        if (activeJob == null || activeJob.isCompleted) {
            releaseRecorderOnce(activeRecorder, activeReleased)
        }
    }
}
