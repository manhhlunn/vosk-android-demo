package com.example.aitranslator

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

class AudioCaptureManager(
    private val config: AudioPlaybackCaptureConfiguration,
    private val sampleRate: Int = 16000
) {
    private var recorder: AudioRecord? = null
    private val bufferSize: Int = AudioRecord.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    ).let { if (it < sampleRate / 5) sampleRate / 5 else it } // At least 200ms
    private var isRecording = false
    private var thread: Thread? = null

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    fun startCapturing(onAudioData: (ShortArray, Int) -> Unit) {
        if (isRecording) return

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        recorder = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize * 2)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        if (recorder?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e("AudioCapture", "Failed to initialize AudioRecord")
            return
        }

        isRecording = true
        recorder?.startRecording()
        Log.d("AITranslator", "AudioRecord started successfully!")

        thread = Thread {
            val buffer = ShortArray(bufferSize)
            var logCounter = 0
            while (isRecording && !Thread.interrupted()) {
                val readSize = recorder?.read(buffer, 0, buffer.size) ?: -1
                if (logCounter++ % 50 == 0) {
                    Log.d("AITranslator", "Reading audio chunk... readSize: $readSize")
                }
                if (readSize > 0) {
                    onAudioData(buffer, readSize)
                }
            }
            Log.d("AITranslator", "Audio capture thread stopped.")
        }.apply { start() }
    }

    fun stopCapturing() {
        isRecording = false
        thread?.interrupt()
        thread = null
        recorder?.stop()
        recorder?.release()
        recorder = null
    }
}
