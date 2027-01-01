package app.piggybank.ui

import androidx.compose.foundation.background
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
    Column(
        modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Title("Card bills", "From your bank's statement and payment SMS")
        c.smsPicker?.let { SmsPickerDialog(it, c) }
        val openPage = LocalOpenSettingsPage.current
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (s.cardsNew.isNotEmpty()) "${s.cardsNew.size} new ${if (s.cardsNew.size == 1) "card waits" else "cards wait"} for you in Review."
                else "Only cards you track are shown.",
                color = if (s.cardsNew.isNotEmpty()) Piggy.Accent else Piggy.Muted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (openPage != null) TextButton(onClick = { openPage(SettingsPage.CARDS) }) { Text("Card rules", color = Piggy.Accent) }
        }

        if (s.cardNudge) ReminderNudge(s, c)

        if (s.cardsDue.isEmpty() && s.cardsHistory.isEmpty()) {
            PiggyCard {
                Text("No credit cards yet", fontWeight = FontWeight.Bold, color = Piggy.Ink)
                Text("A card shows up here once PiggyBank reads its bill SMS, with the amount and due date, and you confirm it in Review.", color = Piggy.Muted)
            }
        }

        // Due: every bill not yet paid, soonest (or most overdue) first.
        if (s.cardsDue.isNotEmpty() || s.cardsHistory.isNotEmpty()) Section("Due (${s.cardsDue.size})")
        if (s.cardsDue.isEmpty() && s.cardsHistory.isNotEmpty()) Text("Nothing due. Every bill is paid.", color = Piggy.Muted)
        s.cardsDue.forEach { b -> BillCard(b, c) }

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
    }
}

@Composable
internal fun StatusChip(b: CardBillUi) {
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
private fun BillCard(b: CardBillUi, c: AppController) {
    var showSms by remember(b.key, b.cycle) { mutableStateOf(false) }
    var fixing by remember(b.key, b.cycle) { mutableStateOf(false) }
    PiggyCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(b.card, fontWeight = FontWeight.Bold, color = Piggy.Ink)
                Text(listOfNotNull(b.dueLabel, b.total, b.minimum?.let { "min $it" }).joinToString(" · "),
                    color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
            }
            StatusChip(b)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(b.paidLine ?: "", color = Piggy.Ink, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            RoundButton("Fix this bill with an SMS", onClick = { fixing = true }) {
                Text("?", color = Piggy.Ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            Spacer(Modifier.width(8.dp))
            RoundButton(if (showSms) "Hide messages" else "Show messages", on = showSms, onClick = { showSms = !showSms }) {
                PiggyIcon(PiggyIcons.Message, if (showSms) Color.White else Piggy.Ink, 20.dp)
            }
        }
        if (showSms) SmsList(b)
    }
    if (fixing) FixBillDialog(b, c) { fixing = false }
}

@Composable
private fun RoundButton(label: String, on: Boolean = false, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(40.dp).background(if (on) Piggy.Ink else Piggy.Ground, CircleShape)
            .clickable(onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** The ? on a bill: find the bank's bill SMS (what's due) or its payment SMS. */
@Composable
private fun FixBillDialog(b: CardBillUi, c: AppController, onDismiss: () -> Unit) {
    val due = b.cycle
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Something off with ${b.card}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Find the right SMS once. PiggyBank reads SMS worded like it the same way from then on.",
                    color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
                if (due != null) {
                    FixOption("Due amount or date is wrong", "Search for your bank's bill SMS") {
                        onDismiss(); c.openSmsPicker(app.piggybank.cards.SmsKind.BILL, b.key, due, b.card)
                    }
                    FixOption("Paid, but it says not paid", "Search for your bank's payment SMS") {
                        onDismiss(); c.openSmsPicker(app.piggybank.cards.SmsKind.PAYMENT, b.key, due, b.card)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close", color = Piggy.Muted) } },
    )
}

@Composable
private fun FixOption(title: String, sub: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Piggy.Ground, RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(12.dp)) {
        Text(title, color = Piggy.Ink, fontWeight = FontWeight.Bold)
        Text(sub, color = Piggy.Accent, style = MaterialTheme.typography.bodySmall)
    }
}

/** A past bill: one line; tap to see the amounts, payments and the SMS. */
@Composable
private fun HistoryRow(b: CardBillUi, c: AppController) {
    var open by remember(b.key, b.cycle) { mutableStateOf(false) }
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
        if (open) BillDetails(b, c, showAmounts = false)
    }
}

@Composable
private fun BillDetails(b: CardBillUi, c: AppController, showAmounts: Boolean = true) {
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
            val due = b.cycle
            if (due != null && b.canMarkPaid) {
                TextButton(onClick = { c.markBillPaid(b.key, due, true) }) { Text("Mark as paid", color = Piggy.Accent) }
            }
            if (due != null && b.markedPaid) {
                TextButton(onClick = { c.markBillPaid(b.key, due, false) }) { Text("Not paid yet", color = Piggy.Muted) }
            }
        }
        var fixing by remember(b.key, b.cycle) { mutableStateOf(false) }
        if (b.cycle != null) TextButton(onClick = { fixing = true }) { Text("Something off? Find the right SMS", color = Piggy.Accent) }
        if (fixing) FixBillDialog(b, c) { fixing = false }
        SmsToggle(b)
    }
}

/** The real SMS behind a bill: the bank's statement and reminders, and its payment confirmations. */
@Composable
internal fun SmsToggle(b: CardBillUi) {
    if (b.messages.isEmpty()) return
    var show by remember(b.key, b.cycle) { mutableStateOf(false) }
    Text(
        (if (show) "Hide SMS" else "Show SMS (${b.messages.size})") + if (show) " ▲" else " ▼",
        color = Piggy.Accent, fontWeight = FontWeight.Medium,
        modifier = Modifier.clickable { show = !show }.padding(vertical = 4.dp),
    )
    if (show) SmsList(b)
}

/** The real SMS behind a bill, newest first. */
@Composable
internal fun SmsList(b: CardBillUi) {
    if (b.messages.isEmpty()) Text("No SMS yet.", color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
    b.messages.forEach { m ->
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

/** Formats one card's bill for the page; kept apart from the UI so it can be tested. */
internal fun cardUi(b: CardBill, home: Currency, zone: kotlinx.datetime.TimeZone = kotlinx.datetime.TimeZone.currentSystemDefault()): CardBillUi {
    fun money(minor: Long) = Money(minor, home).format(compact = true)
    fun date(d: kotlinx.datetime.LocalDate) = "${d.dayOfMonth} ${AppController.MONTHS[d.monthNumber - 1]}"
    val days = b.daysLeft
    val (status, tone) = when {
        b.state == BillState.NOTHING_DUE -> "Nothing due" to CardTone.QUIET
        b.state == BillState.PAID -> "Paid" to CardTone.OK
        b.state == BillState.CARRIED -> "No payment seen" to CardTone.QUIET
        // A statement notice: no due date to count down to.
        days == null -> "No payment yet" to CardTone.DUE_SOON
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
        val due = p.dueDate?.let { " due ${date(it)}" } ?: p.cycleDate?.let { " of ${date(it)}" } ?: ""
        when (p.state) {
            BillState.PAID -> "Last bill$due: paid"
            BillState.NOTHING_DUE -> "Last bill$due: nothing due"
            else -> "Last bill$due: " + (p.totalMinor?.let { t -> "${money((t - p.paidMinor).coerceAtLeast(0))} unpaid" } ?: "not paid")
        }
    }
    return CardBillUi(
        key = b.key,
        card = b.name ?: (b.bank + (b.digits?.let { " ••$it" } ?: "")),
        status = status, tone = tone,
        dueLabel = b.dueDate?.let { "Due ${date(it)}" }
            ?: b.cycleDate?.let { "Statement ${date(it)} · no amount or due date in the SMS" },
        dueDate = b.dueDate,
        cycle = b.cycleDate,
        total = b.totalMinor?.takeIf { it > 0 }?.let(::money),
        minimum = b.minMinor?.takeIf { it > 0 && b.state == BillState.OPEN }?.let(::money),
        paidLine = paidLine,
        previous = previous,
        markedPaid = b.markedPaid,
        canMarkPaid = b.state == BillState.OPEN || b.state == BillState.CARRIED,
        monthLabel = b.cycleDate?.let { "${AppController.FULL_MONTHS[it.monthNumber - 1]} ${it.year}" } ?: "",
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

/** Search for a bill's SMS: the statement (with which amount and date to read) or the payment. */
@Composable
internal fun SmsPickerDialog(p: SmsPickerUi, c: AppController) {
    val bill = p.kind == app.piggybank.cards.SmsKind.BILL
    var chosen by remember(p.key, p.due, p.kind) { mutableStateOf<Long?>(null) }
    var amountAt by remember(chosen) { mutableStateOf(0) }
    var dateAt by remember(chosen) { mutableStateOf(0) }
    val pick = p.items.firstOrNull { it.smsId == chosen }
    AlertDialog(
        onDismissRequest = c::closeSmsPicker,
        title = { Text(if (bill) "Find the bill SMS" else "Find the payment SMS") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (bill) "Pick your bank's SMS with ${p.card}'s due amount and date. SMS worded like it are read the same way from now on."
                    else "Pick your bank's SMS confirming ${p.card}'s payment. SMS worded like it count as payments from now on.",
                    color = Piggy.Muted, style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(p.query, c::searchSms, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search: bank, card digits, words") })
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        p.loading && p.items.isEmpty() -> Text("Searching…", color = Piggy.Muted)
                        p.items.isEmpty() -> Text(if (p.query.isBlank()) "No likely SMS near this bill. Search for it." else "No SMS with an amount matches.", color = Piggy.Muted)
                    }
                    p.items.forEach { i ->
                        val on = chosen == i.smsId
                        Column(
                            Modifier.fillMaxWidth().background(if (on) Piggy.Ink else Piggy.Ground, RoundedCornerShape(12.dp))
                                .clickable { chosen = i.smsId }.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(i.label + if (i.sameBank) "" else " · other sender", color = if (on) Color.White else Piggy.Muted,
                                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Text(i.body, color = if (on) Color.White else Piggy.Ink, style = MaterialTheme.typography.bodySmall, maxLines = if (on) 12 else 4)
                            if (on && (bill || i.amounts.size > 1)) {
                                ChoiceRow(if (bill) "Amount due" else "Amount paid", i.amounts, amountAt) { amountAt = it }
                            }
                            if (on && bill) {
                                ChoiceRow("Due date", i.dates + "Day it arrived", if (dateAt < 0) i.dates.size else dateAt) {
                                    dateAt = if (it == i.dates.size) -1 else it
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = pick != null, onClick = { pick?.let { c.pickSms(it.smsId, amountAt, dateAt) } }) {
                Text("Use this SMS", color = if (pick != null) Piggy.Ink else Piggy.Muted, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { TextButton(onClick = c::closeSmsPicker) { Text("Cancel", color = Piggy.Muted) } },
    )
}

/** One choice among an SMS's amounts or dates, on the picked (dark) SMS. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceRow(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Text(label, color = Color(0xFFB5B9C3), style = MaterialTheme.typography.labelSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { n, o ->
            val on = n == selected
            Text(o, color = if (on) Piggy.Ink else Color.White, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.background(if (on) Color.White else Color(0x33FFFFFF), RoundedCornerShape(50)).clickable { onSelect(n) }
                    .padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
}

/** Shown once, the first time Cards has a bill due and reminders can't reach the user. */
@Composable
private fun ReminderNudge(s: UiState, c: AppController) {
    PiggyCard(dark = true) {
        Text("Get reminded before a bill is due?", color = Color.White, fontWeight = FontWeight.Bold)
        Text("${s.cardsDue.size} ${if (s.cardsDue.size == 1) "bill is" else "bills are"} due. PiggyBank can notify you on the due date, " +
            "and again if a bill is overdue. Change this any time in Settings → Card bill rules.",
            color = Color(0xFFB5B9C3), style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            PrimaryButton("Turn on reminders", Modifier.weight(1f)) { c.turnOnCardReminders() }
            TextButton(onClick = c::dismissCardNudge) { Text("Not now", color = Color(0xFFB5B9C3)) }
        }
    }
}
