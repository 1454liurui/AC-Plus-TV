package com.acplus.tv.voice

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.acplus.tv.music.MusicNowPlaying

/**
 * Lightweight NotificationListenerService used to grant AC+ access to
 * MediaSessionManager.getActiveSessions() and live status-bar lyric notifications.
 */
class VoiceNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        MusicNowPlaying.onNotificationPosted(sbn)
    }
}
