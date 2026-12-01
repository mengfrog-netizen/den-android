package app.den

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar

/** Daily "time to practise" reminder (Settings → การแจ้งเตือน). */
object Reminder {
    private const val CH = "den_remind"

    private fun pending(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 11, Intent(ctx, ReminderReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    fun set(ctx: Context, on: Boolean, hour: Int, minute: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.cancel(pending(ctx))
        ctx.getSharedPreferences("den", Context.MODE_PRIVATE).edit()
            .putBoolean("remind_on", on).putInt("remind_h", hour).putInt("remind_m", minute).apply()
        if (!on) return
        val c = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP, c.timeInMillis, AlarmManager.INTERVAL_DAY, pending(ctx))
    }

    fun show(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "เตือนฝึกภาษา", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx, 12, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val lines = listOf("ถึงเวลาฝึกภาษาแล้ว คุยกับ AI สัก 5 นาทีไหม?", "วันนี้ยังไม่ได้ฝึกเลย มาคุยกับ Alex กัน", "ทำภารกิจวันนี้ให้ครบ รับ XP เพิ่ม!")
        val n = Notification.Builder(ctx, CH)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("DEN")
            .setContentText(lines[(System.currentTimeMillis() / 86_400_000L % lines.size).toInt()])
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(21, n)
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val p = ctx.getSharedPreferences("den", Context.MODE_PRIVATE)
            if (p.getBoolean("remind_on", false)) Reminder.set(ctx, true, p.getInt("remind_h", 19), p.getInt("remind_m", 0))
            return
        }
        Reminder.show(ctx)
    }
}
