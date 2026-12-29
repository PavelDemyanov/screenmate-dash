package app.smdash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that (re)applies the system patch. [BootReceiver] starts it on boot /
 * MY_PACKAGE_REPLACED because [Patcher.apply]'s ~28 MB push + bind-mount can take well over a minute
 * — past a BroadcastReceiver's ~60 s budget even with `goAsync()`. Running it in the receiver ANR-
 * killed it mid-upload and left the new patch un-mounted (the app updated, but the mount stayed on
 * the previous build). A foreground service has no such deadline, so the long push+mount finishes.
 * Boot/replaced broadcasts are exempt from the FGS-from-background rule, so the start is allowed; we
 * call startForeground immediately, then do the work off-thread and stop.
 *
 * The app's own "Update" button runs here too ([startUpdate]). It used to broadcast ACTION_DO_UPDATE,
 * which only a running [OverlayService] hears — and after a firmware update there is none: the reboot
 * finds a newer Screenmate, [Patcher.apply] refuses, the overlay never starts, and the button did
 * nothing at all, exactly when the user needed it (confirmed on a box, Dec 2026, v0.46).
 */
class PatchService : Service() {
    /** Jobs in flight: LOCKED_BOOT + BOOT (and an update tap) overlap, and the first one to finish must
     *  not take the service — and with it the process's foreground status — away from the others. */
    private val jobs = AtomicInteger(0)
    @Volatile private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val update = intent?.getBooleanExtra(EXTRA_UPDATE, false) ?: false
        val ch = "smdash"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(ch, "SM Dash", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, ch)
            .setContentTitle("SM Dash")
            .setContentText(if (update) "Updating…" else "Applying patch…")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        val app = applicationContext
        jobs.incrementAndGet()
        Thread {
            try {
                if (update) {
                    UpdateChecker.performUpdate(app)
                    return@Thread
                }
                val s = Strings.of(Strings.isRu(app))
                var ok = false
                var attempt = 0
                // adbd may not be listening the instant we boot — retry briefly.
                while (!ok && attempt < 10) {
                    ok = Patcher.apply(app, s) { Log.d("SMPATCH", it) }
                    if (!ok) Thread.sleep(3000)
                    attempt++
                }
                Log.d("SMPATCH", "PatchService apply ok=$ok")
            } catch (e: Exception) {
                Log.e("SMPATCH", "PatchService", e)
            } finally {
                // with the id: a start already on its way (a tap this very moment) keeps the service alive
                if (jobs.decrementAndGet() == 0) stopSelf(lastStart)
            }
        }.start()
        return START_NOT_STICKY
    }

    companion object {
        private const val EXTRA_UPDATE = "update"

        /** Download + install the newest release this box can run. Call from the foreground (our UI). */
        fun startUpdate(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, PatchService::class.java).putExtra(EXTRA_UPDATE, true))
        }
    }
}
