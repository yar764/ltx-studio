package app.yars.launcher

import android.service.notification.NotificationListenerService

/** Exists only so the launcher may read the active media sessions (Now playing widget). */
class MediaListener : NotificationListenerService()
