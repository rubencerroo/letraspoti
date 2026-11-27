package com.ruben.letraspoti

import android.service.notification.NotificationListenerService

// Android mantiene vivo este servicio mientras tenga el permiso: aquí corre todo en segundo plano.
class MediaListener : NotificationListenerService() {
    override fun onListenerConnected() {
        Player.start(this)
        TvServer.ensure(this)
    }

    override fun onListenerDisconnected() {
        TvServer.shutdown()
        Player.stop()
        requestRebind(android.content.ComponentName(this, MediaListener::class.java))
    }
}
