package com.avilevi.settingssync.wear

import android.service.notification.NotificationListenerService

/**
 * Keeps a process alive so the mode listeners keep firing when the app is closed, and
 * receives DND changes made in the watch's own quick settings. It never reads a
 * notification.
 */
class DndListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        val controller = WearSync.get(this)
        WearModeWatcher.start(this, controller)
        WearSync.publishCaps(this)
        controller.refreshFromSystem()
    }

    override fun onInterruptionFilterChanged(interruptionFilter: Int) {
        WearSync.get(this).refreshFromSystem()
    }
}
