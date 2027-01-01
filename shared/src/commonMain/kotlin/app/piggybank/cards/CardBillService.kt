package app.piggybank.cards

import app.piggybank.db.PiggyDatabase
import app.piggybank.sms.Amounts
import app.piggybank.sms.Signature
import app.piggybank.sms.SmsParser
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
    /** An older bill with no payment seen before the next statement came (its balance moved to that one). */
    CARRIED,
}

/** Whether the user tracks a card: new cards wait in Review until they say. */
enum class CardStatus { PENDING, TRACKED, IGNORED }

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
    /** Earlier bills of this card, newest first. Empty on those earlier bills themselves. */
    val history: List<CardBill> = emptyList(),
    /** The SMS this bill was read from, oldest first. */
    val messages: List<BillMessage> = emptyList(),
    /** New cards are [CardStatus.PENDING] until confirmed in Review; only tracked cards show and ring. */
    val status: CardStatus = CardStatus.TRACKED,
    /** The user's own name for the card. */
    val name: String? = null,
    /** When a payment SMS counts towards this bill: epoch millis, [payFrom] inclusive, [payUntil] exclusive. */
    val payFrom: Long? = null,
    val payUntil: Long? = null,
    /** Which bill of the card this is: the due date, or the statement's date when the SMS gave no due date. */
    val cycleDate: LocalDate? = dueDate,
) {
    /** The bill before this one. */
    val previous: CardBill? get() = history.firstOrNull()
    val overdue get() = state == BillState.OPEN && daysLeft != null && daysLeft < 0
    val dueToday get() = state == BillState.OPEN && daysLeft == 0
    /** Paid something, but less than the total. */
    val partlyPaid get() = state == BillState.OPEN && paidMinor > 0
    val minimumPaid get() = minMinor != null && paidMinor >= minMinor && minMinor > 0
}

/** A card the user has a rule for, as the rules page lists it. */
data class CardRuleRow(val key: String, val bank: String, val digits: String?, val name: String?, val status: CardStatus)

/** Which SMS the user looks for: the bill (what's due, by when) or the bank confirming the payment. */
enum class SmsKind { BILL, PAYMENT }

/** An SMS the user may pick for a bill, with every amount and date in it. [sameBank]: sent by the card's own bank. */
data class SmsCandidate(
    val smsId: Long, val receivedAt: Long, val sender: String, val body: String,
    val amounts: List<Long>, val dates: List<LocalDate>, val sameBank: Boolean,
)

/** A payment SMS wording the user taught for a card. */
data class PaymentRuleRow(val signature: String, val cardKey: String, val senderKey: String, val example: String)

/** A reminder the phone should show: on the due date, and once the bill is overdue. */
data class BillReminder(val bill: CardBill, val overdue: Boolean)

/**
 * Credit card bills from the bank's SMS: the statement or reminder gives the due date and the
 * amounts, and the bank's "payment received" SMS says what was paid. Computed on demand from the
 * SMS already stored; the user's cards, picked SMS and marks are saved.
 */
class CardBillService(private val db: PiggyDatabase, private val tz: TimeZone) {

    /** One bill of a card: [date] names it (the due date, or a statement notice's date when [due] is unknown). */
    private data class Cycle(val key: String, val date: LocalDate, val due: LocalDate?, val sms: List<BillSms>)
    private data class Row(val id: Long, val sender: String, val body: String, val receivedAt: Long)

    /** Every card with its status, new ones included (saved as waiting for the user). Filter on [CardBill.status]. */
    fun bills(today: LocalDate): List<CardBill> {
        val learned = db.cardRuleQueries.selectPaymentSmsRules().executeAsList().associateBy { it.signature }
        val learnedBillRules = db.cardRuleQueries.selectBillSmsRules().executeAsList().associateBy { it.signature }
        val rows = (db.smsQueries.selectCardSms().executeAsList().map { Row(it.id, it.sender, it.body, it.received_at) } +
            (learned.values.map { it.sender_key } + learnedBillRules.values.map { it.sender_key }).distinct().flatMap { key ->
                db.smsQueries.selectSmsFromSender(key).executeAsList().map { Row(it.id, it.sender, it.body, it.received_at) }
            }).distinctBy { it.id }.sortedBy { it.receivedAt }
        // SMS the user picked as a card's payment, and every later one in the same wording.
        val signatures = rows.associate { it.id to wording(it.sender, it.body) }
        // SMS the user picked as a card's bill, and every later one in the same wording.
        val learnedBills = rows.mapNotNull { r ->
            val rule = learnedBillRules[signatures.getValue(r.id)] ?: return@mapNotNull null
            val total = Amounts.find(r.body).getOrNull(rule.amount_at.toInt())?.money?.minor ?: return@mapNotNull null
            val due = if (rule.date_at < 0) Instant.fromEpochMilliseconds(r.receivedAt).toLocalDateTime(tz).date
                else SmsParser.findDates(r.body).getOrNull(rule.date_at.toInt()) ?: return@mapNotNull null
            val (bank, digits) = rule.card_key.split('|', limit = 2)
            r.id to BillSms(bank, digits.takeIf { it != "?" }, due, total, null, r.receivedAt, r.sender, r.body)
        }.toMap()
        val learnedPayments = rows.filter { it.id !in learnedBills }.mapNotNull { r ->
            val rule = learned[signatures.getValue(r.id)] ?: return@mapNotNull null
            val minor = Amounts.find(r.body).getOrNull(rule.amount_at.toInt())?.money?.minor?.takeIf { it > 0 } ?: return@mapNotNull null
            val (bank, digits) = rule.card_key.split('|', limit = 2)
            r.id to CardPaymentSms(bank, digits.takeIf { it != "?" }, minor, r.receivedAt, r.sender, r.body)
        }.toMap()
        val ownCards = db.accountQueries.selectAll().executeAsList()
            .filter { it.kind == "CARD" && it.is_own == 1L && it.last4 != null }
            .map { CardBillParser.bankOf(it.institution) to it.last4!! }
            .distinctBy { keyOf(it.first, it.second) }
        // A bill SMS without card digits belongs to your only card from that bank, when there is just one.
        fun onlyCard(bank: String) = ownCards.filter { it.first == bank }.singleOrNull()?.second
        val billSms = learnedBills.values.toList() + rows.filter { it.id !in learnedPayments && it.id !in learnedBills }.mapNotNull { r ->
            val on = Instant.fromEpochMilliseconds(r.receivedAt).toLocalDateTime(tz).date
            CardBillParser.bill(r.sender, r.body, on)?.let { b ->
                b.copy(receivedAt = r.receivedAt, digits = b.digits ?: onlyCard(b.bank), sender = r.sender, body = r.body)
            }
        }
        val payments = rows.mapNotNull { r ->
            learnedPayments[r.id] ?: CardBillParser.payment(r.sender, r.body)?.copy(receivedAt = r.receivedAt, sender = r.sender, body = r.body)
        }

        // A picked bill's wording may not carry the digits: the card's full number from your accounts.
        val billSmsAll = billSms.map { b ->
            if (b.receivedAt.let { t -> learnedBills.values.any { it.receivedAt == t && it.body == b.body } } && b.digits != null)
                b.copy(digits = ownCards.firstOrNull { it.first == b.bank && it.second.endsWith(b.digits) }?.second ?: b.digits)
            else b
        }
        // One cycle per card and due date; a card's reminders repeat the statement, later ones may update the total.
        val cycles = billSmsAll.groupBy { keyOf(it.bank, it.digits) }.mapValues { (key, list) -> cyclesOf(key, list) }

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
                    val left = total - (paidTo[k to c.date] ?: 0)
                    if (left <= TOLERANCE) return@mapNotNull null
                    val gap = kotlin.math.abs(left - p.amountMinor)
                    (k to gap).takeIf { gap <= maxOf(TOLERANCE, left / 20) }
                }.minByOrNull { it.second }?.first
            } ?: continue
            val cycle = cycleFor(cycles.getValue(card), p.receivedAt) ?: continue
            paidTo[card to cycle.date] = (paidTo[card to cycle.date] ?: 0) + p.amountMinor
            paymentsOf.getOrPut(card to cycle.date) { mutableListOf() } += p
        }

        val fromSms = cycles.map { (key, list) ->
            val each = list.mapIndexed { i, c ->
                // The same window cycleFor uses: from this statement until the next one, at most PAY_WINDOW_DAYS past the due date.
                val until = minOf(payEnd(c), list.getOrNull(i + 1)?.sms?.first()?.receivedAt ?: Long.MAX_VALUE)
                build(key, c, paidTo[key to c.date] ?: 0, paymentsOf[key to c.date].orEmpty(), today)
                    .copy(payFrom = c.sms.first().receivedAt, payUntil = until)
            }
            // One name per card on every bill: the fullest digits any of its SMS gave ("6312" over "12").
            val digits = each.mapNotNull { it.digits }.maxByOrNull { it.length }
            val built = each.map { it.copy(digits = digits) }
            // A newer statement carries an older unpaid balance forward: the old bill is no longer due.
            val older = built.dropLast(1).map { if (it.state == BillState.OPEN) it.copy(state = BillState.CARRIED) else it }
            built.last().copy(history = older.reversed())
        }

        // The user's rules: a card seen in a bill SMS for the first time waits for them in Review.
        val rules = db.cardRuleQueries.selectCardRules().executeAsList().associateBy { it.card_key }
        val ruled = fromSms.map { b ->
            val rule = rules[b.key]
            if (rule == null) {
                db.cardRuleQueries.addPendingCard(b.key, b.bank, b.digits, (b.history.lastOrNull() ?: b).messages.firstOrNull()?.receivedAt ?: 0)
            } else if ((b.digits?.length ?: 0) > (rule.digits?.length ?: 0)) {
                db.cardRuleQueries.updateCardDigits(b.digits, b.key)
            }
            val status = rule?.let { CardStatus.valueOf(it.status) } ?: CardStatus.PENDING
            b.copy(status = status, name = rule?.name, history = b.history.map { it.copy(status = status, name = rule?.name) })
        }

        return ruled.sortedWith(
            compareBy<CardBill> { if (it.state == BillState.OPEN) 0 else 1 }
                .thenBy { it.daysLeft ?: Int.MAX_VALUE },
        )
    }

    /** Bills that should ring today and haven't yet; each is remembered so it rings once. */
    fun takeReminders(today: LocalDate): List<BillReminder> {
        if (!remindersOn) return emptyList()
        return bills(today).filter { it.status == CardStatus.TRACKED }.mapNotNull { b ->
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

    /** The user's answer for a card: track it (with their name for it, or none) or ignore its SMS. */
    fun decide(key: String, status: CardStatus, name: String?, at: Long) {
        val card = db.cardRuleQueries.selectCardRules().executeAsList().firstOrNull { it.card_key == key }
        if (card == null) {
            val (bank, digits) = key.split('|', limit = 2)
            db.cardRuleQueries.addPendingCard(key, bank, digits.takeIf { it != "?" }, at)
        }
        db.cardRuleQueries.decideCard(status.name, name?.trim()?.ifEmpty { null }, at, key)
    }

    fun rename(key: String, name: String?) = db.cardRuleQueries.renameCard(name?.trim()?.ifEmpty { null }, key)

    fun cards(): List<CardRuleRow> = db.cardRuleQueries.selectCardRules().executeAsList().map {
        CardRuleRow(it.card_key, it.bank, it.digits, it.name, CardStatus.valueOf(it.status))
    }

    /**
     * SMS the user may pick for a bill: its statement ([SmsKind.BILL]) or the bank confirming its
     * payment ([SmsKind.PAYMENT]). With no [query], the likely ones near the bill, the surest first;
     * with a query, every stored SMS containing it, newest first.
     */
    fun smsCandidates(key: String, due: LocalDate, today: LocalDate, kind: SmsKind, query: String = ""): List<SmsCandidate> {
        val all = bills(today).flatMap { listOf(it) + it.history }
        // [due] names the bill: its due date, or its statement's date when the SMS gave none.
        val bill = all.firstOrNull { it.key == key && it.cycleDate == due } ?: return emptyList()
        fun candidate(r: Row, score: Int): Pair<Int, SmsCandidate>? {
            val amounts = Amounts.find(r.body).map { it.money.minor }
            if (amounts.isEmpty()) return null
            return score to SmsCandidate(r.id, r.receivedAt, r.sender, r.body, amounts, SmsParser.findDates(r.body),
                sameBank = CardBillParser.issuerOf(r.sender)?.bank == bill.bank)
        }
        if (query.isNotBlank()) {
            return db.smsQueries.searchSms(query.trim()).executeAsList()
                .mapNotNull { candidate(Row(it.id, it.sender, it.body, it.received_at), 0)?.second }
                .filter { kind == SmsKind.PAYMENT || it.dates.isNotEmpty() || DUE_TODAY.containsMatchIn(it.body) }
                .take(50)
        }
        // The card's digits as banks write them: all of them ("5837"), or masked ("x37", "ending 37"); never a bare date's "37".
        val cardDigits = bill.digits?.let { d ->
            val two = d.takeLast(2)
            // With all four digits known, a masked number must match them too: "XX1437" isn't card 5837.
            val before = if (d.length >= 4) "(?:${d.takeLast(4).take(2)})?" else "\\d{0,2}"
            Regex((if (d.length >= 4) """(?<!\d)${d.takeLast(4)}(?!\d)|""" else "") + """[xX*•]+\s*$before$two(?!\d)|\bending\s+(?:in\s+|with\s+)?$before$two(?!\d)""")
        }
        fun score(r: Row, words: Regex): Int = (if (cardDigits?.containsMatchIn(r.body) == true) 4 else 0) +
            (if (CardBillParser.issuerOf(r.sender)?.bank == bill.bank) 3 else 0) +
            (if (CARD_WORD.containsMatchIn(r.body)) 2 else 0) + (if (words.containsMatchIn(r.body)) 1 else 0)

        val picked = when (kind) {
            SmsKind.PAYMENT -> {
                val from = bill.payFrom ?: return emptyList()
                val until = bill.payUntil ?: return emptyList()
                // Already counted as a payment to some card, or part of this bill: not offered again.
                val known = bill.messages.map { it.receivedAt to it.body }.toSet() +
                    all.flatMap { it.messages }.filter { it.payment }.map { it.receivedAt to it.body }
                db.smsQueries.selectSmsInRange(from, until).executeAsList().map { Row(it.id, it.sender, it.body, it.received_at) }
                    .filter { (it.receivedAt to it.body) !in known && !NOT_A_PAYMENT.containsMatchIn(it.body) }
                    // Statements and reminders are bills, not payments.
                    .filter { CardBillParser.bill(it.sender, it.body, null) == null }
                    // A payment the app reads as another card's (another bank, other digits) isn't this one.
                    .filter { r ->
                        val p = CardBillParser.payment(r.sender, r.body) ?: return@filter true
                        p.bank == bill.bank && (p.digits == null || bill.digits == null || p.digits.takeLast(2) == bill.digits.takeLast(2))
                    }
                    .mapNotNull { r -> score(r, PAYMENT_WORDS).takeIf { it >= 2 }?.let { candidate(r, it) } }
            }
            SmsKind.BILL -> {
                // Statements come up to about 50 days before the due date; reminders until it.
                val around = bill.dueDate ?: due.plus(DatePeriod(days = NOTICE_TO_DUE_DAYS))
                val from = startOf(around.minus(DatePeriod(days = 50)))
                val until = startOf(around.plus(DatePeriod(days = 1)))
                // Already another card's bill: not this one's.
                val othersBills = all.filter { it.key != key }.flatMap { it.messages }.filter { !it.payment }.map { it.receivedAt to it.body }.toSet()
                db.smsQueries.selectSmsInRange(from, until).executeAsList().map { Row(it.id, it.sender, it.body, it.received_at) }
                    .filter { !NOT_A_BILL.containsMatchIn(it.body) && CardBillParser.payment(it.sender, it.body) == null }
                    .filter { (it.receivedAt to it.body) !in othersBills }
                    .mapNotNull { r ->
                        if (SmsParser.findDates(r.body).isEmpty() && !DUE_TODAY.containsMatchIn(r.body)) return@mapNotNull null
                        // A bill says so: bill, statement, due, outstanding, payable or minimum.
                        if (!BILL_WORDS.containsMatchIn(r.body)) return@mapNotNull null
                        score(r, BILL_WORDS).takeIf { it >= 2 }?.let { candidate(r, it) }
                    }
            }
        }
        return picked.sortedWith(compareByDescending<Pair<Int, SmsCandidate>> { it.first }.thenByDescending { it.second.receivedAt })
            .map { it.second }.take(50)
    }

    /**
     * The user says this SMS is [key]'s bill: the amount at [amountAt] is what's due, on the date at
     * [dateAt] (-1: the day the SMS arrived). SMS in the same wording are read the same way from now on.
     */
    fun learnBill(key: String, smsId: Long, amountAt: Int, dateAt: Int, at: Long): Boolean {
        val sms = db.smsQueries.selectSmsById(smsId).executeAsOneOrNull() ?: return false
        if (Amounts.find(sms.body).getOrNull(amountAt) == null) return false
        if (dateAt >= 0 && SmsParser.findDates(sms.body).getOrNull(dateAt) == null) return false
        val sender = Signature.senderKey(sms.sender)
        db.cardRuleQueries.putBillSmsRule(wording(sms.sender, sms.body), key, sender, amountAt.toLong(), dateAt.toLong(), sms.body, at)
        // Picking its bill is the user tracking the card: no need to ask again in Review.
        if (cards().firstOrNull { it.key == key }?.status != CardStatus.IGNORED) decide(key, CardStatus.TRACKED, cards().firstOrNull { it.key == key }?.name, at)
        return true
    }

    fun billRules(): List<PaymentRuleRow> = db.cardRuleQueries.selectBillSmsRules().executeAsList().map {
        PaymentRuleRow(it.signature, it.card_key, it.sender_key, it.example)
    }

    fun forgetBill(signature: String) = db.cardRuleQueries.deleteBillSmsRule(signature)

    /**
     * The user says this SMS is a payment to [key]: it and every SMS in the same wording from that
     * sender count as payments to the card from now on. False if the SMS has no amount.
     */
    fun learnPayment(key: String, smsId: Long, at: Long, amountAt: Int? = null): Boolean {
        val sms = db.smsQueries.selectSmsById(smsId).executeAsOneOrNull() ?: return false
        val mentions = Amounts.find(sms.body)
        val index = (amountAt?.takeIf { it in mentions.indices } ?: mentions.indexOfFirst { !it.isBalance }).takeIf { it >= 0 } ?: return false
        val sender = Signature.senderKey(sms.sender)
        db.cardRuleQueries.putPaymentSmsRule(wording(sms.sender, sms.body), key, sender, index.toLong(), sms.body, at)
        return true
    }

    fun paymentRules(): List<PaymentRuleRow> = db.cardRuleQueries.selectPaymentSmsRules().executeAsList().map {
        PaymentRuleRow(it.signature, it.card_key, it.sender_key, it.example)
    }

    fun forgetPayment(signature: String) = db.cardRuleQueries.deletePaymentSmsRule(signature)

    private fun marked(key: String, due: LocalDate) = db.appQueries.getSetting("card_paid:$key:$due").executeAsOneOrNull() == "1"

    private fun build(key: String, c: Cycle, paid: Long, paidBy: List<CardPaymentSms>, today: LocalDate): CardBill {
        val total = totalOf(c)
        val latest = c.sms.lastOrNull { it.totalMinor != null }?.totalMinor
        val min = c.sms.lastOrNull { it.minMinor != null }?.minMinor
        val mark = marked(key, c.date)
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
            daysLeft = c.due?.let { (it.toEpochDays() - today.toEpochDays()).toInt() }, markedPaid = mark, cycleDate = c.date,
            messages = (c.sms.map { BillMessage(it.receivedAt, it.sender, it.body, payment = false) } +
                paidBy.map { BillMessage(it.receivedAt, it.sender, it.body, payment = true) }).sortedBy { it.receivedAt },
        )
    }

    /**
     * A card's bills from its SMS, oldest first. A statement notice with no due date ("sent to your
     * email") joins the bill whose reminder, within a month after it, gives the due date; else it's a
     * bill of its own, paid when the bank's payment SMS comes.
     */
    private fun cyclesOf(key: String, list: List<BillSms>): List<Cycle> {
        val dated = list.filter { it.dueDate != null }.groupBy { it.dueDate!! }
            .map { (due, l) -> Cycle(key, due, due, l.sortedBy { it.receivedAt }) }.toMutableList()
        val alone = mutableMapOf<LocalDate, MutableList<BillSms>>()
        for (n in list.filter { it.dueDate == null }.sortedBy { it.receivedAt }) {
            val on = n.statementOn ?: Instant.fromEpochMilliseconds(n.receivedAt).toLocalDateTime(tz).date
            val i = dated.indexOfFirst { c ->
                val first = c.sms.first { it.dueDate != null }.receivedAt
                first >= n.receivedAt && first - n.receivedAt <= 31 * DAY_MS && c.due!! >= on
            }
            if (i >= 0) dated[i] = dated[i].copy(sms = (dated[i].sms + n).sortedBy { it.receivedAt })
            else alone.getOrPut(on) { mutableListOf() } += n
        }
        return (dated + alone.map { (on, l) -> Cycle(key, on, null, l) }).sortedBy { it.sms.first().receivedAt }
    }

    /** Payments count towards a bill until PAY_WINDOW_DAYS past its due date (a notice's: about NOTICE_TO_DUE_DAYS after it). */
    private fun payEnd(c: Cycle) = startOf((c.due ?: c.date.plus(DatePeriod(days = NOTICE_TO_DUE_DAYS))).plus(DatePeriod(days = PAY_WINDOW_DAYS)))

    /** A payment pays the latest statement before it; one made before any statement we have is left out. */
    private fun cycleFor(list: List<Cycle>, at: Long): Cycle? =
        list.lastOrNull { it.sms.first().receivedAt <= at }
            // Months later it's paying a bill the bank didn't SMS, not this one.
            ?.takeIf { at < payEnd(it) }

    /** The statement's total; a later SMS only fills it in when the statement had none. */
    private fun totalOf(c: Cycle): Long? = c.sms.firstNotNullOfOrNull { it.totalMinor }

    private fun startOf(d: LocalDate) = d.atStartOfDayIn(tz).toEpochMilliseconds()

    companion object {
        private const val REMINDERS = "card_reminders"
        /** Purchases on the card and one-time passwords: never a payment to it, so not offered to pick. */
        private val NOT_A_PAYMENT = Regex(
            """\bspent\b|\bpurchase|\bwithdrawn\b|\bOTP\b|one[ -]time password|credit\s+limit|limit\s+(?:has\s+been\s+|is\s+)?(?:increased|enhanced|revised)|\breward|cashback|\bEMI\b|\bloan\b|\bconsent\b|voucher|congratulations|\bdeclined\b|will\s+be\s+debited|\boverdue\b|\bis\s+due\b|\bdue\s+(?:on|by|date)\b|pay\s+now|increas\w*\s+(?:the\s+)?limit|\bloaded\b|debited\s+from\s+[^.\n]{0,40}?\bcard\b""",
            RegexOption.IGNORE_CASE,
        )
        private val CARD_WORD = Regex("""\bcard\b""", RegexOption.IGNORE_CASE)
        /** Not a bill: purchases, OTPs, offers. */
        private val NOT_A_BILL = Regex(
            """\bspent\b|\bpurchase|\bwithdrawn\b|\bOTP\b|one[ -]time password|\bdeclined\b|voucher|congratulations|\breward|cashback|\bloan\b|\bconsent\b|limit\s+(?:has\s+been\s+|is\s+)?(?:increased|enhanced|revised)|will\s+be\s+debited|autopay|mandate|refund|\bcredited\b|\breceived\b|\bsent\s+(?:rs|inr)|\bdebited\b|\brepayment\b|\bpaid\b""",
            RegexOption.IGNORE_CASE,
        )
        private val BILL_WORDS = Regex("""\bbill\b|\bstatement\b|\bdue\b|\boutstanding\b|\bpayable\b|\bminimum\b|\bowed?\b|amount\s+to\s+pay|\b(?:pay|clear)\s+(?:it\s+)?by\b|\blast\s+(?:date|day)\b""", RegexOption.IGNORE_CASE)
        private val DUE_TODAY = Regex("""\bdue\s+today\b""", RegexOption.IGNORE_CASE)
        private val PAYMENT_WORDS = Regex("""\bpayment\b|\bpaid\b|\breceived\b|\bcredited\b|\bthank\b|\brepayment\b|\bbill\b""", RegexOption.IGNORE_CASE)
        /** ₹1: banks round the total on some SMS and not others. */
        private const val TOLERANCE = 100L
        /** A payment counts towards a bill until this many days after its due date. */
        private const val PAY_WINDOW_DAYS = 20
        /** Banks give about three weeks from the statement to the due date. */
        private const val NOTICE_TO_DUE_DAYS = 20
        private const val DAY_MS = 86_400_000L

        /**
         * How far under the bill a payment can be and still settle it: 1%, between ₹1 and ₹500.
         * Fee reversals and small credits mean people often pay a few rupees less than the statement.
         */
        private fun slack(total: Long) = (total / 100).coerceIn(TOLERANCE, 50_000L)

        private val MONTH_NAME = Regex("""\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\b""", RegexOption.IGNORE_CASE)

        /**
         * An SMS's wording for the rules the user picks: [Signature] (amounts, dates, numbers masked) with
         * month names masked too, so "your bill for Nov" and next month's "for Dec" are one wording.
         */
        fun wording(sender: String, body: String): String =
            MONTH_NAME.replace(Signature.of(Signature.senderKey(sender), body, null), "{mon}")

        fun keyOf(bank: String, digits: String?) = "$bank|${digits?.takeLast(2) ?: "?"}"

        private fun matches(key: String, bank: String, digits: String?): Boolean {
            val (kBank, kDigits) = key.split('|', limit = 2)
            return kBank == bank && (digits == null || kDigits == "?" || digits.takeLast(2) == kDigits)
        }
    }
}
