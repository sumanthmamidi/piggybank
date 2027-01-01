package app.piggybank.cards

import app.piggybank.db.PiggyDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.Instant
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus

enum class BillState {
    /** Paid in full, by the bank's SMS or marked by the user. */
    PAID,
    /** The statement says nothing is due. */
    NOTHING_DUE,
    /** Not yet paid in full: upcoming, due today or overdue, see [CardBill.daysLeft]. */
    OPEN,
    /** A card with no bill SMS and no due day set. */
    NO_BILL,
    /** An older bill with no payment seen before the next statement came (its balance moved to that one). */
    CARRIED,
}

/** A real SMS behind a bill: the statement or reminder, or the bank confirming a payment. */
data class BillMessage(val receivedAt: Long, val sender: String, val body: String, val payment: Boolean)

/** One card's bill: the latest one, with the card's earlier bills in [history]. */
data class CardBill(
    /** "SBI Card|12": the bank plus the card's last two digits, the most every bank writes. */
    val key: String,
    val bank: String,
    val digits: String?,
    val dueDate: LocalDate?,
    val totalMinor: Long?,
    val minMinor: Long?,
    /** Payments the bank confirmed towards this bill. */
    val paidMinor: Long,
    val state: BillState,
    /** Negative when overdue. Null without a due date. */
    val daysLeft: Int?,
    val markedPaid: Boolean,
    /** Set by the user for cards whose bank sends no bill SMS. */
    val manualDueDay: Int?,
    /** Earlier bills of this card, newest first. Empty on those earlier bills themselves. */
    val history: List<CardBill> = emptyList(),
    /** The SMS this bill was read from, oldest first. */
    val messages: List<BillMessage> = emptyList(),
) {
    /** The bill before this one. */
    val previous: CardBill? get() = history.firstOrNull()
    val overdue get() = state == BillState.OPEN && daysLeft != null && daysLeft < 0
    val dueToday get() = state == BillState.OPEN && daysLeft == 0
    /** Paid something, but less than the total. */
    val partlyPaid get() = state == BillState.OPEN && paidMinor > 0
    val minimumPaid get() = minMinor != null && paidMinor >= minMinor && minMinor > 0
}

/** A reminder the phone should show: on the due date, and once the bill is overdue. */
data class BillReminder(val bill: CardBill, val overdue: Boolean)

/**
 * Credit card bills from the bank's SMS: the statement or reminder gives the due date and the
 * amounts, and the bank's "payment received" SMS says what was paid. Computed on demand from the
 * SMS already stored; only the user's marks and due days are saved, as settings.
 */
class CardBillService(private val db: PiggyDatabase, private val tz: TimeZone) {

    private data class Cycle(val key: String, val due: LocalDate, val sms: List<BillSms>)

    fun bills(today: LocalDate): List<CardBill> {
        val rows = db.smsQueries.selectCardSms().executeAsList()
        val ownCards = db.accountQueries.selectAll().executeAsList()
            .filter { it.kind == "CARD" && it.is_own == 1L && it.last4 != null }
            .map { CardBillParser.bankOf(it.institution) to it.last4!! }
            .distinctBy { keyOf(it.first, it.second) }
        // A bill SMS without card digits belongs to your only card from that bank, when there is just one.
        fun onlyCard(bank: String) = ownCards.filter { it.first == bank }.singleOrNull()?.second
        val billSms = rows.mapNotNull { r ->
            val on = Instant.fromEpochMilliseconds(r.received_at).toLocalDateTime(tz).date
            CardBillParser.bill(r.sender, r.body, on)?.let { b ->
                b.copy(receivedAt = r.received_at, digits = b.digits ?: onlyCard(b.bank), sender = r.sender, body = r.body)
            }
        }
        val payments = rows.mapNotNull { r ->
            CardBillParser.payment(r.sender, r.body)?.copy(receivedAt = r.received_at, sender = r.sender, body = r.body)
        }

        // One cycle per card and due date; a card's reminders repeat the statement, later ones may update the total.
        val cycles = billSms.groupBy { keyOf(it.bank, it.digits) to it.dueDate }
            .map { (k, list) -> Cycle(k.first, k.second, list.sortedBy { it.receivedAt }) }
            .groupBy { it.key }
            .mapValues { (_, list) -> list.sortedBy { it.due } }

        // Each payment goes to the latest bill of that card that arrived before it.
        val paidTo = mutableMapOf<Pair<String, LocalDate>, Long>()
        val paymentsOf = mutableMapOf<Pair<String, LocalDate>, MutableList<CardPaymentSms>>()
        for (p in payments) {
            val cards = cycles.keys.filter { matches(it, p.bank, p.digits) }
            val card = when {
                cards.size == 1 -> cards.single()
                cards.isEmpty() -> null
                // "We have received payment of Rs X … your SBI Credit Card": no digits, several cards.
                // Pick the card whose unpaid amount is closest to it, within 5% (credits and refunds
                // shift the amount people pay).
                else -> cards.mapNotNull { k ->
                    val c = cycleFor(cycles.getValue(k), p.receivedAt) ?: return@mapNotNull null
                    val total = totalOf(c) ?: return@mapNotNull null
                    val left = total - (paidTo[k to c.due] ?: 0)
                    if (left <= TOLERANCE) return@mapNotNull null
                    val gap = kotlin.math.abs(left - p.amountMinor)
                    (k to gap).takeIf { gap <= maxOf(TOLERANCE, left / 20) }
                }.minByOrNull { it.second }?.first
            } ?: continue
            val cycle = cycleFor(cycles.getValue(card), p.receivedAt) ?: continue
            paidTo[card to cycle.due] = (paidTo[card to cycle.due] ?: 0) + p.amountMinor
            paymentsOf.getOrPut(card to cycle.due) { mutableListOf() } += p
        }

        val fromSms = cycles.map { (key, list) ->
            val each = list.map { c -> build(key, c, paidTo[key to c.due] ?: 0, paymentsOf[key to c.due].orEmpty(), today) }
            // One name per card on every bill: the fullest digits any of its SMS gave ("6312" over "12").
            val digits = each.mapNotNull { it.digits }.maxByOrNull { it.length }
            val built = each.map { it.copy(digits = digits) }
            // A newer statement carries an older unpaid balance forward: the old bill is no longer due.
            val older = built.dropLast(1).map { if (it.state == BillState.OPEN) it.copy(state = BillState.CARRIED) else it }
            built.last().copy(history = older.reversed())
        }

        // Cards seen in spend SMS but never in a bill SMS: tracked only with a due day the user sets.
        val known = fromSms.map { it.key }.toSet()
        val others = ownCards
            .filter { (bank, digits) -> keyOf(bank, digits) !in known }
            .map { (bank, digits) -> manual(bank, digits, payments, today) }

        return (fromSms + others).sortedWith(
            compareBy<CardBill> { if (it.state == BillState.OPEN) 0 else if (it.state == BillState.NO_BILL) 2 else 1 }
                .thenBy { it.daysLeft ?: Int.MAX_VALUE },
        )
    }

    /** Bills that should ring today and haven't yet; each is remembered so it rings once. */
    fun takeReminders(today: LocalDate): List<BillReminder> {
        if (!remindersOn) return emptyList()
        return bills(today).mapNotNull { b ->
            val due = b.dueDate ?: return@mapNotNull null
            val stage = when {
                b.dueToday -> "due"
                // With the minimum paid there's no late fee: no overdue alarm, the page still shows what's left.
                b.overdue && !b.minimumPaid -> "overdue"
                else -> return@mapNotNull null
            }
            val flag = "card_notified:${b.key}:$due:$stage"
            if (db.appQueries.getSetting(flag).executeAsOneOrNull() == "1") return@mapNotNull null
            db.appQueries.putSetting(flag, "1")
            BillReminder(b, overdue = stage == "overdue")
        }
    }

    var remindersOn: Boolean
        get() = db.appQueries.getSetting(REMINDERS).executeAsOneOrNull() != "0"
        set(on) = db.appQueries.putSetting(REMINDERS, if (on) "1" else "0")

    fun markPaid(key: String, due: LocalDate, paid: Boolean) =
        db.appQueries.putSetting("card_paid:$key:$due", if (paid) "1" else "0")

    /** 1–31, or null to stop tracking a card with no bill SMS. */
    fun setDueDay(key: String, day: Int?) =
        db.appQueries.putSetting("card_due_day:$key", day?.coerceIn(1, 31)?.toString() ?: "")

    private fun marked(key: String, due: LocalDate) = db.appQueries.getSetting("card_paid:$key:$due").executeAsOneOrNull() == "1"

    private fun build(key: String, c: Cycle, paid: Long, paidBy: List<CardPaymentSms>, today: LocalDate): CardBill {
        val total = totalOf(c)
        val latest = c.sms.lastOrNull { it.totalMinor != null }?.totalMinor
        val min = c.sms.lastOrNull { it.minMinor != null }?.minMinor
        val mark = marked(key, c.due)
        val state = when {
            mark -> BillState.PAID
            total != null && total <= 0 -> BillState.NOTHING_DUE
            total != null && paid > 0 && paid >= total - slack(total) -> BillState.PAID
            // A refund lowers what's due: paying the latest amount the bank asked for settles the bill.
            latest != null && paid > 0 && paid >= latest - slack(latest) -> BillState.PAID
            total == null && paid > 0 -> BillState.PAID
            // The latest reminder shows the balance after payments: nothing left means paid.
            c.sms.last().totalMinor?.let { it <= 0 } == true -> BillState.PAID
            else -> BillState.OPEN
        }
        val first = c.sms.first()
        return CardBill(
            key = key, bank = first.bank, digits = c.sms.mapNotNull { it.digits }.maxByOrNull { it.length },
            dueDate = c.due, totalMinor = total, minMinor = min, paidMinor = paid, state = state,
            daysLeft = (c.due.toEpochDays() - today.toEpochDays()).toInt(), markedPaid = mark, manualDueDay = null,
            messages = (c.sms.map { BillMessage(it.receivedAt, it.sender, it.body, payment = false) } +
                paidBy.map { BillMessage(it.receivedAt, it.sender, it.body, payment = true) }).sortedBy { it.receivedAt },
        )
    }

    /** A card whose bank sends no bill SMS: the user's due day, paid if the bank confirmed a payment that cycle. */
    private fun manual(bank: String, digits: String, payments: List<CardPaymentSms>, today: LocalDate): CardBill {
        val key = keyOf(bank, digits)
        val day = db.appQueries.getSetting("card_due_day:$key").executeAsOneOrNull()?.toIntOrNull()
            ?: return CardBill(key, bank, digits, null, null, null, 0, BillState.NO_BILL, null, false, null)
        // The cycle runs until 10 days past the due date; after that the next month's bill is shown.
        var due = dueIn(today.year, today.monthNumber, day)
        if (today > due.plus(DatePeriod(days = GRACE_DAYS))) due = due.plus(DatePeriod(months = 1)).let { dueIn(it.year, it.monthNumber, day) }
        val from = startOf(due.minus(DatePeriod(days = 25)))
        val until = startOf(due.plus(DatePeriod(days = GRACE_DAYS + 1)))
        val paidBy = payments.filter { matches(key, it.bank, it.digits) && it.receivedAt in from until until }
        val paid = paidBy.sumOf { it.amountMinor }
        val mark = marked(key, due)
        return CardBill(
            key, bank, digits, due, null, null, paid,
            state = if (mark || paid > 0) BillState.PAID else BillState.OPEN,
            daysLeft = (due.toEpochDays() - today.toEpochDays()).toInt(), markedPaid = mark, manualDueDay = day,
            messages = paidBy.map { BillMessage(it.receivedAt, it.sender, it.body, payment = true) },
        )
    }

    /** A payment pays the latest statement before it; one made before any statement we have is left out. */
    private fun cycleFor(list: List<Cycle>, at: Long): Cycle? =
        list.lastOrNull { it.sms.first().receivedAt <= at }
            // Months later it's paying a bill the bank didn't SMS, not this one.
            ?.takeIf { at < startOf(it.due.plus(DatePeriod(days = PAY_WINDOW_DAYS))) }

    /** The statement's total; a later SMS only fills it in when the statement had none. */
    private fun totalOf(c: Cycle): Long? = c.sms.firstNotNullOfOrNull { it.totalMinor }

    private fun startOf(d: LocalDate) = d.atStartOfDayIn(tz).toEpochMilliseconds()

    companion object {
        private const val REMINDERS = "card_reminders"
        /** ₹1: banks round the total on some SMS and not others. */
        private const val TOLERANCE = 100L
        private const val GRACE_DAYS = 10
        /** A payment counts towards a bill until this many days after its due date. */
        private const val PAY_WINDOW_DAYS = 20

        /**
         * How far under the bill a payment can be and still settle it: 1%, between ₹1 and ₹500.
         * Fee reversals and small credits mean people often pay a few rupees less than the statement.
         */
        private fun slack(total: Long) = (total / 100).coerceIn(TOLERANCE, 50_000L)

        fun keyOf(bank: String, digits: String?) = "$bank|${digits?.takeLast(2) ?: "?"}"

        private fun matches(key: String, bank: String, digits: String?): Boolean {
            val (kBank, kDigits) = key.split('|', limit = 2)
            return kBank == bank && (digits == null || kDigits == "?" || digits.takeLast(2) == kDigits)
        }

        /** The due day in that month, or its last day ("31" in February is the 28th or 29th). */
        private fun dueIn(year: Int, month: Int, day: Int): LocalDate {
            var d = day
            while (d > 28) {
                runCatching { return LocalDate(year, month, d) }
                d--
            }
            return LocalDate(year, month, d)
        }
    }
}
