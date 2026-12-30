package info.loveyu.mfca.m2m.util

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.service.ForwardServiceNotificationDelegate

internal object MfcaM2mNotificationHelper {

    fun updateNotification(service: MfcaM2mService) {
        if (ForwardService.isServiceAlive()) {
            ForwardService.refreshNotification()
        } else {
            ForwardServiceNotificationDelegate.ensureServiceChannel(service)
            val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(
                ForwardService.NOTIFICATION_ID,
                ForwardServiceNotificationDelegate.buildNotification(service),
            )
        }
    }

    fun startVpnForeground(service: MfcaM2mService): Boolean {
        return try {
            ForwardServiceNotificationDelegate.ensureServiceChannel(service)
            val notification = ForwardServiceNotificationDelegate.buildNotification(service)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                service.startForeground(
                    ForwardService.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                service.startForeground(ForwardService.NOTIFICATION_ID, notification)
            }
            ForwardService.refreshNotification()
            true
        } catch (e: Exception) {
            info.loveyu.mfca.util.LogManager.logWarn(
                "VPN",
                "MfcaM2mService startForeground rejected (${e::class.java.simpleName}): ${e.message}",
            )
            false
        }
    }
}
