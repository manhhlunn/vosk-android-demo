package com.example.aitranslator.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode

internal class OverlayNotificationHelper(private val context: Context) {
    companion object {
        const val CHANNEL_ID = "CHANNEL_ID"
        const val NOTIFICATION_ID = 1
    }

    fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Translate Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    fun build(
        mode: TranslationMode,
        isLiveCaptionPinned: Boolean = false,
        isTouchLocked: Boolean = false,
        sourceLanguage: SourceLanguage = SettingsRepository.settings.value.sourceLanguage
    ): Notification {
        val stopIntent = Intent(context, SubtitleOverlayService::class.java).apply {
            action = SubtitleOverlayService.ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            context,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val lockIntent = Intent(context, SubtitleOverlayService::class.java).apply {
            action = SubtitleOverlayService.ACTION_TOGGLE_TOUCH_LOCK
        }
        val lockPendingIntent = PendingIntent.getService(
            context,
            2,
            lockIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val lockStatusText = if (isTouchLocked) " · Đang khóa xuyên chạm" else ""
        val contentText = if (mode == TranslationMode.LIVE_TRANSLATE) {
            "Đang dịch Live (Tự nhận diện → Việt)$lockStatusText"
        } else {
            "Đang dịch (${sourceLanguage.displayName} → Việt)$lockStatusText"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("AI Translator (${mode.displayName})")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addAction(android.R.drawable.ic_delete, "Dừng", stopPendingIntent)
            .addAction(
                android.R.drawable.ic_lock_idle_lock,
                if (isTouchLocked) "Mở khóa chạm" else "Khóa chạm",
                lockPendingIntent
            )

        if (mode == TranslationMode.LIVE_CAPTION && isLiveCaptionPinned) {
            val resnapIntent = Intent(context, SubtitleOverlayService::class.java).apply {
                action = SubtitleOverlayService.ACTION_RESNAP_LIVE_CAPTION
            }
            val resnapPendingIntent = PendingIntent.getService(
                context,
                1,
                resnapIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_mylocation, "Tự bám", resnapPendingIntent)
        }

        return builder.build()
    }

    fun notify(
        mode: TranslationMode,
        isLiveCaptionPinned: Boolean,
        isTouchLocked: Boolean,
        sourceLanguage: SourceLanguage = SettingsRepository.settings.value.sourceLanguage
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, build(mode, isLiveCaptionPinned, isTouchLocked, sourceLanguage))
    }
}
