package app.astro
import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager

// keeps the process running and the CPU awake while a task is in progress
class WorkService : Service() {
  private var lock: PowerManager.WakeLock? = null
  override fun onBind(i: Intent?): IBinder? = null
  override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("work", "Processing", NotificationManager.IMPORTANCE_LOW))
    startForeground(1, note(this, "Processing", 0))
    if (i == null || i.getBooleanExtra("stop", false)) { stopForeground(true); stopSelf() }
    else if (lock == null) lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "astro:work").apply { acquire(3 * 3600 * 1000L) }
    return START_NOT_STICKY }
  override fun onDestroy() { lock?.let { if (it.isHeld) it.release() }; lock = null }
  companion object {
    fun note(c: Context, text: String, percent: Int): Notification = Notification.Builder(c, "work")
      .setContentTitle("AstroStack").setContentText(text).setSmallIcon(android.R.drawable.stat_notify_sync)
      .setProgress(100, percent, false).setOnlyAlertOnce(true)
      .setContentIntent(PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
  }
}
