package app.piggybank.cards

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.piggybank.MainActivity
import app.piggybank.PiggyApplication
import app.piggybank.R
import app.piggybank.core.Currency
import app.piggybank.core.Money
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Once a day, around 9 AM: a notification for each card bill due today, and again once it's
 * overdue. Each bill rings once per stage (see [CardBillService.takeReminders]). Nothing goes online.
 */
class BillReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        check(applicationContext)
        return Result.success()
    }

    companion object {
        private const val NAME = "card-bill-reminders"
        private const val CHANNEL = "card_bills"
        const val EXTRA_TAB = "open_tab"
        const val TAB_CARDS = "cards"

        fun schedule(context: Context) {
            val now = Calendar.getInstance()
            val next = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 9); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
                if (!after(now)) add(Calendar.DAY_OF_MONTH, 1)
            }
            val request = PeriodicWorkRequestBuilder<BillReminderWorker>(24, TimeUnit.HOURS, 1, TimeUnit.HOURS)
                .setInitialDelay(next.timeInMillis - now.timeInMillis, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** Posts today's reminders. Also run when the app opens, so a missed 9 AM run still rings. */
        fun check(context: Context) {
            if (!allowed(context)) return
            val db = (context.applicationContext as PiggyApplication).database
            val tz = TimeZone.currentSystemDefault()
            val today = Clock.System.now().toLocalDateTime(tz).date
            val home = Currency.of(db.appQueries.getSetting("home_currency").executeAsOneOrNull() ?: "INR")
            val reminders = CardBillService(db, tz).takeReminders(today)
            if (reminders.isEmpty()) return
            channel(context)
            val nm = NotificationManagerCompat.from(context)
            for (r in reminders) {
                val b = r.bill
                val card = b.bank + (b.digits?.let { " ••$it" } ?: "")
                val left = b.totalMinor?.let { (it - b.paidMinor).coerceAtLeast(0) }?.takeIf { it > 0 }
                val amount = left?.let { " · ${Money(it, home).format(compact = true)} due" } ?: ""
                val title = if (r.overdue) "$card bill is overdue" else "$card bill is due today"
                val text = if (r.overdue) "The due date has passed$amount. Pay it to avoid late fees and interest."
                    else "Pay today$amount to avoid late fees." +
                        (b.minMinor?.takeIf { it > 0 }?.let { " Minimum ${Money(it, home).format(compact = true)}." } ?: "")
                val open = PendingIntent.getActivity(
                    context, b.key.hashCode(),
                    Intent(context, MainActivity::class.java).putExtra(EXTRA_TAB, TAB_CARDS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val n = NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_card)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()
                runCatching { nm.notify("card-bill", "${b.key}:${b.dueDate}".hashCode(), n) }
            }
        }

        fun allowed(context: Context): Boolean =
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
                NotificationManagerCompat.from(context).areNotificationsEnabled()

        private fun channel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Card bill reminders", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "On a credit card bill's due date, and when it's overdue" },
            )
        }
    }
}
