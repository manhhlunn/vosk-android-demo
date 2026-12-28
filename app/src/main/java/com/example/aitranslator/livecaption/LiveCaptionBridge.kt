package com.example.aitranslator.livecaption

import android.graphics.Rect
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class CaptionData(
    val text: String,
    val bounds: Rect,
    val isVisible: Boolean = true
)

object LiveCaptionBridge {
    private val _captionFlow = MutableSharedFlow<CaptionData>(
        replay = 1,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val captionFlow: SharedFlow<CaptionData> = _captionFlow.asSharedFlow()

    @Volatile
    var isActive: Boolean = false

    @Volatile
    var lastCaptionData: CaptionData? = null
        private set

    fun emitCaption(text: String, bounds: Rect, isVisible: Boolean = true) {
        val data = CaptionData(text, Rect(bounds), isVisible)
        lastCaptionData = data
        _captionFlow.tryEmit(data)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun clear() {
        lastCaptionData = null
        _captionFlow.resetReplayCache()
    }
}
