package app.piggybank.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.piggybank.cards.CardStatus

/** Settings → Card bill rules: reminders, your cards, and the bill and payment SMS you picked. */
@Composable
internal fun CardRulesCard(s: UiState, c: AppController) {
    var renaming by remember { mutableStateOf<CardRuleUi?>(null) }

    BillRemindersCard(s, c)
    Text("Saved on your phone and in your backups.", color = Piggy.Muted)

    Section("Your cards (${s.cardRules.size})")
    if (s.cardRules.isEmpty()) Text("None yet. A card shows up here when its first bill SMS arrives.", color = Piggy.Muted)
    s.cardRules.forEach { r ->
        Row(Modifier.fillMaxWidth().background(Piggy.Card, RoundedCornerShape(16.dp)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.name ?: r.card, fontWeight = FontWeight.Bold, color = Piggy.Ink)
                val status = when (r.status) {
                    CardStatus.TRACKED -> "Tracked"
                    CardStatus.IGNORED -> "Not tracked: its SMS are left out"
                    CardStatus.PENDING -> "Waiting for you in Review"
                }
                Text((if (r.name != null) "${r.card} · " else "") + status, color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { renaming = r }) { Text("Rename", color = Piggy.Accent) }
        }
    }

    if (s.cardPaymentRules.isNotEmpty()) {
        Section("SMS you picked (${s.cardPaymentRules.size})")
        Text("SMS worded like these are read as the card's bill or payment.", color = Piggy.Muted, style = MaterialTheme.typography.bodySmall)
        s.cardPaymentRules.forEach { r ->
            Row(Modifier.fillMaxWidth().background(Piggy.Card, RoundedCornerShape(16.dp)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.card + if (r.bill) " · bill" else " · payment", fontWeight = FontWeight.Bold, color = Piggy.Ink)
                    Text(r.example, color = Piggy.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                }
                TextButton(onClick = { if (r.bill) c.forgetBillSms(r.signature) else c.forgetPaymentSms(r.signature) }) { Text("Forget", color = Piggy.Accent) }
            }
        }
    }

    renaming?.let { r -> RenameCardDialog(r, onDismiss = { renaming = null }) { name -> c.renameCard(r.key, name); renaming = null } }
}

@Composable
private fun RenameCardDialog(r: CardRuleUi, onDismiss: () -> Unit, onSave: (String?) -> Unit) {
    var name by remember(r.key) { mutableStateOf(r.name ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Name this card") },
        text = {
            OutlinedTextField(name, { if (it.length <= 30) name = it }, label = { Text("Name") }, placeholder = { Text(r.card) },
                singleLine = true, modifier = Modifier.fillMaxWidth())
        },
        confirmButton = { TextButton(onClick = { onSave(name) }) { Text("Save", color = Piggy.Ink, fontWeight = FontWeight.Bold) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Piggy.Muted) } },
    )
}

/** Due date notifications for tracked cards: on the due date, and again once overdue. */
@Composable
internal fun BillRemindersCard(s: UiState, c: AppController) {
    PiggyCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Bill reminders", fontWeight = FontWeight.Bold, color = Piggy.Ink)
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
}
