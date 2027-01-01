package app.piggybank.ui

import app.piggybank.data.DriverFactory
import app.piggybank.data.createDatabase
import app.piggybank.db.PiggyDatabase
import app.piggybank.sms.IncomingSms
import app.piggybank.sms.SmsIngestor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Cards page: unpaid bills in Due at the top, every other bill in History. Phone mocked, SMS synthetic. */
class CardsPageTest {
    private val tz = TimeZone.of("Asia/Kolkata")
    private lateinit var db: PiggyDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var controller: AppController
    private val platform = FakePlatform()
    private var nextId = 1L
    private val today = Clock.System.now().toLocalDateTime(tz).date

    @BeforeTest fun open() {
        db = createDatabase(DriverFactory().create())
        scope = CoroutineScope(SupervisorJob())
        controller = AppController(db, platform, scope, tz = { tz })
    }

    @AfterTest fun close() { scope.coroutineContext.job.cancel() }

    private fun receive(sender: String, body: String, on: LocalDate) {
        val at = on.atStartOfDayIn(tz).toEpochMilliseconds() + 10 * 3_600_000L
        SmsIngestor(db, tz).ingest(listOf(IncomingSms(nextId++, sender, body, at, at)))
    }

    private fun d(date: LocalDate) = "${date.dayOfMonth.toString().padStart(2, '0')}/${date.monthNumber.toString().padStart(2, '0')}/${date.year}"

    private fun statement(digits: String, total: Int, due: LocalDate, on: LocalDate) = receive(
        "VM-MYSBIC-S",
        "E-statement of SBI Credit Card ending XX$digits dated ${d(on)} has been mailed. Total Amt Due Rs $total; Min Amt Due Rs 100; Payable by ${d(due)}.",
        on,
    )

    private fun page(): UiState {
        controller.refresh()
        runBlocking { scope.coroutineContext.job.children.toList().joinAll() }
        return assertNotNull(controller.state)
    }

    @Test fun unpaidBillsAreDueAndEveryOtherBillIsHistory() {
        val lastMonth = today.minus(DatePeriod(months = 1))
        // Card 12: last month's bill paid, this month's due in 5 days.
        statement("12", 5000, lastMonth, lastMonth.minus(DatePeriod(days = 20)))
        receive("AX-SBICRD-S", "We have received payment of Rs.5,000.00 via BBPS & the same has been credited to your SBI Credit Card ending 12.", lastMonth.minus(DatePeriod(days = 2)))
        statement("12", 8000, today.plus(DatePeriod(days = 5)), today.minus(DatePeriod(days = 15)))
        // Card 38: this month's bill already paid.
        statement("38", 3000, today.plus(DatePeriod(days = 3)), today.minus(DatePeriod(days = 15)))
        receive("AX-SBICRD-S", "We have received payment of Rs.3,000.00 via BBPS & the same has been credited to your SBI Credit Card ending 38.", today.minus(DatePeriod(days = 1)))

        // New cards wait in Review first: nothing on the Cards page until the user tracks them.
        val waiting = page()
        assertEquals(listOf("SBI Card ••12", "SBI Card ••38"), waiting.cardsNew.map { it.card }.sorted())
        assertTrue(waiting.cardsDue.isEmpty() && waiting.cardsHistory.isEmpty())
        waiting.cardsNew.forEach { controller.trackCard(it.key) }

        val s = page()
        assertTrue(s.cardsNew.isEmpty())
        assertEquals(listOf("SBI Card ••12" to "Due in 5 days"), s.cardsDue.map { it.card to it.status })
        assertEquals(listOf("SBI Card ••38" to "Paid", "SBI Card ••12" to "Paid"), s.cardsHistory.map { it.card to it.status })
        // History is newest first, labelled by the month each bill was due.
        val dues = s.cardsHistory.map { assertNotNull(it.dueDate) }
        assertEquals(dues.sortedDescending(), dues)
        assertEquals(s.cardsHistory.map { "${AppController.FULL_MONTHS[it.dueDate!!.monthNumber - 1]} ${it.dueDate!!.year}" },
            s.cardsHistory.map { it.monthLabel })
        assertTrue(s.cardsHistory.all { it.messages.isNotEmpty() }, "each bill can show its SMS")
        assertEquals(0, s.cardsAttention)
    }

    /** The first time Cards has a bill due and notifications are off, the user is asked once to turn reminders on. */
    @Test fun nudgesOnceToTurnOnRemindersWhenABillIsDue() {
        platform.notificationsAllowed = false
        statement("12", 8000, today.plus(DatePeriod(days = 5)), today.minus(DatePeriod(days = 15)))
        assertFalse(page().cardNudge) // not tracked yet: nothing due on Cards
        controller.trackCard("SBI Card|12")
        assertTrue(page().cardNudge)

        controller.turnOnCardReminders()
        assertTrue(platform.notificationsRequested)
        assertFalse(page().cardNudge) // asked once; Settings has the switch from here on
    }

    @Test fun noNudgeWhenRemindersCanAlreadyShow() {
        statement("12", 8000, today.plus(DatePeriod(days = 5)), today.minus(DatePeriod(days = 15)))
        controller.trackCard("SBI Card|12")
        assertFalse(page().cardNudge)
    }
}
