package app.piggybank.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.piggybank.cards.BillState
import app.piggybank.cards.CardBill
import app.piggybank.core.Currency
import app.piggybank.core.Money
import kotlinx.datetime.toLocalDateTime

/** Credit card bills: what's due when, what's paid, and reminders on the due date and once overdue. */
@Composable
fun CardsScreen(s: UiState, c: AppController, modifier: Modifier) {
    var dueDayFor by remember { mutableStateOf<CardBillUi?>(null) }
    Column(
        modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Title("Card bills", "From your bank's statement and payment SMS")

        PiggyCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Remind me", fontWeight = FontWeight.Bold, color = Piggy.Ink)
                    Text("A notification on the due date, and again if a bill is overdue.", color = Piggy.Muted,
                        style = MaterialTheme.typography.bodySmall)
                }
                PiggySwitch(s.cardReminders, c::setCardReminders)
            }
            if (s.cardReminders && !s.notificationsAllowed) {
                Text("Notifications are off for PiggyBank, so reminders can't show.", color = Piggy.Accent,
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = c::requestNotifications) { Text("Allow notifications", color = Piggy.Accent) }
            }
        }

        if (s.cardsDue.isEmpty() && s.cardsHistory.isEmpty() && s.cardsNoBill.isEmpty()) {
            PiggyCard {
                Text("No credit cards yet", fontWeight = FontWeight.Bold, color = Piggy.Ink)
                Text("Cards show up here once PiggyBank reads a card payment or a bill SMS from your bank.", color = Piggy.Muted)
            }
        }

        // Due: every bill not yet paid, soonest (or most overdue) first.
        if (s.cardsDue.isNotEmpty() || s.cardsHistory.isNotEmpty()) Section("Due (${s.cardsDue.size})")
        if (s.cardsDue.isEmpty() && s.cardsHistory.isNotEmpty()) Text("Nothing due. Every bill is paid.", color = Piggy.Muted)
        s.cardsDue.forEach { b -> BillCard(b, c, onDueDay = { dueDayFor = b }) }

        // History: every earlier bill, paid or not, newest first, by the month it was due.
        if (s.cardsHistory.isNotEmpty()) {
            Section("History")
            var month: String? = null
            s.cardsHistory.forEach { b ->
                if (b.monthLabel != month) {
                    month = b.monthLabel
                    Text(b.monthLabel, color = Piggy.Muted, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                }
                HistoryRow(b, c)
            }
        }

        if (s.cardsNoBill.isNotEmpty()) {
            Section("No bill SMS yet")
            Text("These banks haven't sent a bill by SMS. Set the due day to track them.", color = Piggy.Muted,
                style = MaterialTheme.typography.bodySmall)
            s.cardsNoBill.forEach { b ->
                PiggyCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PiggyIcon(PiggyIcons.Card, Piggy.Muted, 22.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(b.card, fontWeight = FontWeight.Bold, color = Piggy.Ink, modifier = Modifier.weight(1f))
                        TextButton(onClick = { dueDayFor = b }) { Text("Set due day", color = Piggy.Accent) }
                    }
                    SmsToggle(b)
                }
            }
        }
    }
    dueDayFor?.let { b ->
        DueDayDialog(b, onDismiss = { dueDayFor = null }, onSave = { day -> c.setCardDueDay(b.key, day); dueDayFor = null })
    }
}

@Composable
private fun StatusChip(b: CardBillUi) {
    val toneColor = when (b.tone) {
        CardTone.OVERDUE -> Piggy.Accent
        CardTone.DUE_SOON -> Piggy.Wants
        CardTone.OK -> Piggy.Invest
        CardTone.QUIET -> Piggy.Muted
    }
    Box(Modifier.background(toneColor.copy(alpha = 0.14f), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 4.dp)) {
        Text(b.status, color = if (b.tone == CardTone.DUE_SOON) Color(0xFF9A5A10) else toneColor,
            fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun BillCard(b: CardBillUi, c: AppController, onDueDay: () -> Unit) {
    PiggyCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PiggyIcon(PiggyIcons.Card, Piggy.Ink, 22.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(b.card, fontWeight = FontWeight.Bold, color = Piggy.Ink)
                b.dueLabel?.let { Text(it, color = Piggy.Muted, style = MaterialTheme.typography.bodySmall) }
            }
            StatusChip(b)
        }
        BillDetails(b, c, onDueDay)
    }
}

/** A past bill: one line; tap to see the amounts, payments and the SMS. */
@Composable
private fun HistoryRow(b: CardBillUi, c: AppController) {
    var open by remember(b.key, b.dueDate) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().background(Piggy.Card, RoundedCornerShape(14.dp)).clickable { open = !open }.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(b.card, fontWeight = FontWeight.Bold, color = Piggy.Ink, maxLines = 1)
                Text(listOfNotNull(b.dueLabel, b.total).joinToString(" · "), color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
            }
            StatusChip(b)
        }
        if (open) BillDetails(b, c, onDueDay = {}, showAmounts = false)
    }
}

@Composable
private fun BillDetails(b: CardBillUi, c: AppController, onDueDay: () -> Unit, showAmounts: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showAmounts && (b.total != null || b.minimum != null)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                b.total?.let { Amount("Total due", it) }
                b.minimum?.let { Amount("Minimum", it) }
            }
        }
        if (!showAmounts) b.minimum?.let { Text("Minimum $it", color = Piggy.Muted, style = MaterialTheme.typography.bodySmall) }
        b.paidLine?.let { Text(it, color = Piggy.Ink, style = MaterialTheme.typography.bodySmall) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val due = b.dueDate
            if (due != null && b.canMarkPaid) {
                TextButton(onClick = { c.markBillPaid(b.key, due, true) }) { Text("Mark as paid", color = Piggy.Accent) }
            }
            if (due != null && b.markedPaid) {
                TextButton(onClick = { c.markBillPaid(b.key, due, false) }) { Text("Not paid yet", color = Piggy.Muted) }
            }
            Spacer(Modifier.weight(1f))
            if (b.manualDueDay != null) TextButton(onClick = onDueDay) { Text("Due day ${b.manualDueDay}", color = Piggy.Muted) }
        }
        SmsToggle(b)
    }
}

/** The real SMS behind a bill: the bank's statement and reminders, and its payment confirmations. */
@Composable
private fun SmsToggle(b: CardBillUi) {
    if (b.messages.isEmpty()) return
    var show by remember(b.key, b.dueDate) { mutableStateOf(false) }
    Text(
        (if (show) "Hide SMS" else "Show SMS (${b.messages.size})") + if (show) " ▲" else " ▼",
        color = Piggy.Accent, fontWeight = FontWeight.Medium,
        modifier = Modifier.clickable { show = !show }.padding(vertical = 4.dp),
    )
    if (show) b.messages.forEach { m ->
        Column(
            Modifier.fillMaxWidth().background(Piggy.Ground, RoundedCornerShape(10.dp)).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(m.label, color = if (m.payment) Piggy.Invest else Piggy.Muted, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Text(m.body, color = Piggy.Ink, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Amount(label: String, value: String) {
    Column {
        Text(label, color = Piggy.Muted, fontSize = 12.sp)
        Text(value, color = Piggy.Ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

@Composable
private fun DueDayDialog(b: CardBillUi, onDismiss: () -> Unit, onSave: (Int?) -> Unit) {
    var text by remember { mutableStateOf(b.manualDueDay?.toString() ?: "") }
    val day = text.toIntOrNull()?.takeIf { it in 1..31 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Due day for ${b.card}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The day of the month the bill is due, as on your statement. Paid is read from the bank's payment SMS.",
                    color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(text, { v -> text = v.filter { it.isDigit() }.take(2) }, label = { Text("Day (1–31)") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = { onSave(day) }, enabled = day != null) { Text("Save", color = Piggy.Ink, fontWeight = FontWeight.Bold) } },
        dismissButton = {
            Row {
                if (b.manualDueDay != null) TextButton(onClick = { onSave(null) }) { Text("Stop tracking", color = Piggy.Accent) }
                TextButton(onClick = onDismiss) { Text("Cancel", color = Piggy.Muted) }
            }
        },
        containerColor = Piggy.Card,
    )
}

/** Formats one card's bill for the page; kept apart from the UI so it can be tested. */
internal fun cardUi(b: CardBill, home: Currency, zone: kotlinx.datetime.TimeZone = kotlinx.datetime.TimeZone.currentSystemDefault()): CardBillUi {
    fun money(minor: Long) = Money(minor, home).format(compact = true)
    fun date(d: kotlinx.datetime.LocalDate) = "${d.dayOfMonth} ${AppController.MONTHS[d.monthNumber - 1]}"
    val days = b.daysLeft
    val (status, tone) = when {
        b.state == BillState.NO_BILL -> "No bill SMS yet" to CardTone.QUIET
        b.state == BillState.NOTHING_DUE -> "Nothing due" to CardTone.QUIET
        b.state == BillState.PAID -> "Paid" to CardTone.OK
        b.state == BillState.CARRIED -> "No payment seen" to CardTone.QUIET
        days == null -> "Not paid" to CardTone.DUE_SOON
        // Minimum paid after the due date: no late fee, but interest on what's left.
        days < 0 && b.minimumPaid -> "Part paid" to CardTone.DUE_SOON
        days < 0 -> "Overdue by ${-days} day${if (days == -1) "" else "s"}" to CardTone.OVERDUE
        days == 0 -> "Due today" to CardTone.OVERDUE
        days == 1 -> "Due tomorrow" to CardTone.DUE_SOON
        days <= 5 -> "Due in $days days" to CardTone.DUE_SOON
        else -> "Due in $days days" to CardTone.QUIET
    }
    val paidLine = when {
        b.markedPaid -> "You marked this bill as paid."
        b.paidMinor <= 0 -> null
        b.state == BillState.PAID -> "Paid ${money(b.paidMinor)}"
        b.totalMinor != null -> "Paid ${money(b.paidMinor)} · ${money(b.totalMinor - b.paidMinor)} left" +
            if (b.minimumPaid) " · minimum paid" else ""
        else -> "Paid ${money(b.paidMinor)}"
    }
    val previous = b.previous?.let { p ->
        val due = p.dueDate?.let { " due ${date(it)}" } ?: ""
        when (p.state) {
            BillState.PAID -> "Last bill$due: paid"
            BillState.NOTHING_DUE -> "Last bill$due: nothing due"
            else -> "Last bill$due: " + (p.totalMinor?.let { t -> "${money((t - p.paidMinor).coerceAtLeast(0))} unpaid" } ?: "not paid")
        }
    }
    return CardBillUi(
        key = b.key,
        card = b.bank + (b.digits?.let { " ••$it" } ?: ""),
        status = status, tone = tone,
        dueLabel = b.dueDate?.let { "Due ${date(it)}" + if (b.manualDueDay != null) " · due day you set" else "" },
        dueDate = b.dueDate,
        total = b.totalMinor?.takeIf { it > 0 }?.let(::money),
        minimum = b.minMinor?.takeIf { it > 0 && b.state == BillState.OPEN }?.let(::money),
        paidLine = paidLine,
        previous = previous,
        markedPaid = b.markedPaid,
        canMarkPaid = b.state == BillState.OPEN || b.state == BillState.CARRIED,
        manualDueDay = b.manualDueDay,
        needsDueDay = b.state == BillState.NO_BILL,
        monthLabel = b.dueDate?.let { "${AppController.FULL_MONTHS[it.monthNumber - 1]} ${it.year}" } ?: "",
        messages = b.messages.sortedByDescending { it.receivedAt }.map { m ->
            val d = kotlinx.datetime.Instant.fromEpochMilliseconds(m.receivedAt).toLocalDateTime(zone)
            val sender = app.piggybank.sms.Signature.senderKey(m.sender)
            BillSmsLine(
                label = "${if (m.payment) "Payment" else "Bill"} · ${d.dayOfMonth} ${AppController.MONTHS[d.monthNumber - 1]} ${d.year} · $sender",
                body = m.body, payment = m.payment,
            )
        },
    )
}
