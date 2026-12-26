package dev.dpibypass

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Cihaz acilinca otomatik baglanma izleyicisini yeniden baslatir. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null) return
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            WatcherService.sync(context)
        }
    }
}
