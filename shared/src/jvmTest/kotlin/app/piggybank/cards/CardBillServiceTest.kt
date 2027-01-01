package app.piggybank.cards

import app.piggybank.core.Currency
import app.piggybank.data.DriverFactory
import app.piggybank.data.createDatabase
import app.piggybank.db.PiggyDatabase
import app.piggybank.sms.IncomingSms
import app.piggybank.sms.SmsIngestor
import app.piggybank.ui.CardTone
import app.piggybank.ui.cardUi
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Card bills from statement, reminder and payment SMS. Synthetic SMS in real banks' wording. */
class CardBillServiceTest {
    private val tz = TimeZone.of("Asia/Kolkata")
    private lateinit var db: PiggyDatabase
    private lateinit var bills: CardBillService
    private var nextId = 1L

    @BeforeTest fun open() {
        db = createDatabase(DriverFactory().create())
        bills = CardBillService(db, tz)
    }

    private fun at(d: LocalDate) = d.atStartOfDayIn(tz).toEpochMilliseconds() + 10 * 3_600_000L

    private fun receive(sender: String, body: String, on: LocalDate) =
        SmsIngestor(db, tz).ingest(listOf(IncomingSms(nextId++, sender, body, at(on), at(on))))

    private fun bill(key: String, today: LocalDate) = bills.bills(today).single { it.key == key }

    /** Reminders ring only for cards the user tracks: confirm every card seen so far, as in Review. */
    private fun trackAll(today: LocalDate) = bills.bills(today).forEach { bills.decide(it.key, CardStatus.TRACKED, null, 0) }

    // ---- Reading the SMS ----

    @Test fun readsEachBanksStatementWording() {
        val cases = mapOf(
            "VM-MYSBIC-S" to "E-statement of SBI Credit Card ending XX12 dated 04/11/2026 has been mailed. Total Amt Due Rs 11820; Min Amt Due Rs 236; Payable by 24/11/2026.",
            "JD-ICICIT-S" to "ICICI Bank Credit Card XX5163 Statement is sent to a***@mail.com. Total of Rs 15,230.50 or minimum of Rs 810.00 is due by 05-NOV-26.",
            "AX-YESBNK-S" to "YES BANK Credit Card XX7405 NOV-26 statement: Total due INR 41870.40  Min due INR 837.41 Due by 02-DEC-2026. Pay full outstanding.",
            "VA-YESBNK-S" to "Payment of Credit Card X7405 is due on 01/11/26. Min due Rs.200.00. Total Due Rs.9012.35. Pay before last date to avoid charges. Ignore if paid-YES BANK",
            "VK-AXISBK-S" to "Payment of INR 4870 for Axis Bank Credit Card no. XX8847 is due on 08-10-26 with minimum amount due of INR 100. Ignore if paid.",
            "AD-RBLCRD-S" to "Hi, bill for your RBL Bank Credit Card (XX56), dated 20/08/26 has been sent.\nTotal Amount Due: Rs. 8610.00\nMinimum Amount Due: Rs. 431.00\nPayment Due Date: 09/09/26",
        )
        val expected = listOf(
            BillSms("SBI Card", "12", LocalDate(2026, 11, 24), 1182000, 23600, 0),
            BillSms("ICICI Bank", "5163", LocalDate(2026, 11, 5), 1523050, 81000, 0),
            BillSms("YES BANK", "7405", LocalDate(2026, 12, 2), 4187040, 83741, 0),
            BillSms("YES BANK", "7405", LocalDate(2026, 11, 1), 901235, 20000, 0),
            BillSms("Axis Bank", "8847", LocalDate(2026, 10, 8), 487000, 10000, 0),
            BillSms("RBL Bank", "56", LocalDate(2026, 9, 9), 861000, 43100, 0),
        )
        assertEquals(expected, cases.map { (sender, body) -> CardBillParser.bill(sender, body) })
    }

    @Test fun zeroBillMeansNothingDue() {
        val b = CardBillParser.bill("AD-AXISBK-S", "Your statement for Axis Bank Credit Card no. XX8847 is generated.\nDue on: 07-11-26\nTotal amt: INR  0.00\nMin amt due: INR  0.00")
        assertEquals(0L, b?.totalMinor)
        assertEquals(LocalDate(2026, 11, 7), b?.dueDate)
    }

    @Test fun readsEachBanksPaymentReceivedWording() {
        val cases = listOf(
            "AD-YESBNK-S" to "Dear Cardmember, payment of Rs.19,366.80 is received towards your YES BANK Credit Card ending 7405. It will reflect in your Credit Card within 1-2 working days",
            "AD-HDFCBK-S" to "DEAR HDFCBANK CARDMEMBER, PAYMENT OF Rs. 10000.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 3379 ON 1-9-2026.YOUR AVAILABLE LIMIT IS RS. 145000.11",
            "JX-ICICIT-S" to "Payment of Rs 1,622.60 has been received on your ICICI Bank Credit Card XX5163 through Bharat Bill Payment System on 01-SEP-26.",
            "AX-SBICRD-S" to "We have received payment of Rs.16,940.00 via BBPS & the same has been credited to your SBI Credit Card. Your available limit is Rs.382,900.00.",
            "AD-RBLBNK-S" to "Payment of INR 8580.00 received on RBL Bank Credit Card XX56 on 01-09-2026, Avl Limit INR 41000.80.",
        )
        assertEquals(
            listOf(
                CardPaymentSms("YES BANK", "7405", 1936680, 0), CardPaymentSms("HDFC Bank", "3379", 1000000, 0),
                CardPaymentSms("ICICI Bank", "5163", 162260, 0), CardPaymentSms("SBI Card", null, 1694000, 0),
                CardPaymentSms("RBL Bank", "56", 858000, 0),
            ),
            cases.map { (sender, body) -> CardBillParser.payment(sender, body) },
        )
    }

    @Test fun remindersRewardsAndEmiOffersAreNotPayments() {
        assertNull(CardBillParser.payment("VA-YESBNK-S", "Payment of Credit Card X7405 is due on 01/11/26. Min due Rs.200.00. Total Due Rs.9012.35."))
        assertNull(CardBillParser.payment("BT-SBICRD-S", "Congratulations! You have received 10,000 Reward Points on reaching Spend Milestone of Rs. 350,000 with your SBI Credit Card ending 0012."))
        assertNull(CardBillParser.bill("VA-YESBNK-S", "Dear Customer, Thank you for using your YES BANK Credit Card. Pay your Credit Card outstanding of INR 12,480.10 in EMIs."))
    }

    // ---- Status ----

    private val statement = "E-statement of SBI Credit Card ending XX12 dated 04/11/2026 has been mailed. Total Amt Due Rs 11820; Min Amt Due Rs 236; Payable by 24/11/2026."

    @Test fun unpaidBillCountsDownThenGoesOverdue() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val early = bill("SBI Card|12", LocalDate(2026, 11, 20))
        assertEquals(BillState.OPEN, early.state)
        assertEquals(4, early.daysLeft)
        assertTrue(bill("SBI Card|12", LocalDate(2026, 11, 24)).dueToday)
        val late = bill("SBI Card|12", LocalDate(2026, 11, 27))
        assertTrue(late.overdue)
        assertEquals("Overdue by 3 days", cardUi(late, Currency.INR).status)
        assertEquals(CardTone.OVERDUE, cardUi(late, Currency.INR).tone)
    }

    @Test fun bankConfirmedPaymentSettlesTheBill() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("AX-SBICRD-S", "We have received payment of Rs.11,820.00 via BBPS & the same has been credited to your SBI Credit Card. Your available limit is Rs.382,900.00.", LocalDate(2026, 11, 20))
        val b = bill("SBI Card|12", LocalDate(2026, 11, 27))
        assertEquals(BillState.PAID, b.state)
        assertEquals("Paid", cardUi(b, Currency.INR).status)
    }

    @Test fun partPaymentKeepsTheBillOpenAndSaysWhatsLeft() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("AX-SBICRD-S", "We have received payment of Rs.5,000.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 11, 20))
        val ui = cardUi(bill("SBI Card|12", LocalDate(2026, 11, 22)), Currency.INR)
        assertEquals("Due in 2 days", ui.status)
        assertEquals("Paid ₹5,000 · ₹6,820 left · minimum paid", ui.paidLine)
    }

    @Test fun paymentBeforeTheStatementDoesNotPayIt() {
        receive("AX-SBICRD-S", "We have received payment of Rs.11,820.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 11, 1))
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        assertEquals(BillState.OPEN, bill("SBI Card|12", LocalDate(2026, 11, 20)).state)
    }

    @Test fun markedPaidByTheUserAndUndone() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        bills.markPaid("SBI Card|12", LocalDate(2026, 11, 24), true)
        assertEquals(BillState.PAID, bill("SBI Card|12", LocalDate(2026, 11, 27)).state)
        bills.markPaid("SBI Card|12", LocalDate(2026, 11, 24), false)
        assertEquals(BillState.OPEN, bill("SBI Card|12", LocalDate(2026, 11, 27)).state)
    }

    @Test fun twoCardsOfOneBankWithoutDigitsInThePaymentGoByAmount() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("VD-MYSBIC-S", "E-statement of SBI Credit Card ending XX38 dated 04/11/2026 has been mailed. Total Amt Due Rs 76310; Min Amt Due Rs 1526; Payable by 24/11/2026.", LocalDate(2026, 11, 4))
        receive("AX-SBICRD-S", "We have received payment of Rs.76,310.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 11, 20))
        val today = LocalDate(2026, 11, 22)
        assertEquals(BillState.PAID, bill("SBI Card|38", today).state)
        assertEquals(BillState.OPEN, bill("SBI Card|12", today).state)
    }

    @Test fun paymentALittleUnderTheBillStillFindsItsCard() {
        // A credit on the card: the user paid ₹47.20 less than the statement, with no card digits in the SMS.
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("VD-MYSBIC-S", "E-statement of SBI Credit Card ending XX38 dated 04/11/2026 has been mailed. Total Amt Due Rs 76310; Min Amt Due Rs 1526; Payable by 24/11/2026.", LocalDate(2026, 11, 4))
        receive("VA-SBICRD-S", "We have received payment of Rs.11,820.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 11, 21))
        receive("VM-SBICRD-S", "We have received payment of Rs.76,262.80 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 11, 23))
        val today = LocalDate(2027, 1, 1)
        assertEquals(BillState.PAID, bill("SBI Card|12", today).state)
        val b21 = bill("SBI Card|38", today)
        assertEquals(7626280L, b21.paidMinor)
        // ₹47.20 short of ₹76,310 is within 1%: a credit on the card, the bill is settled.
        assertEquals(BillState.PAID, b21.state)
        trackAll(today)
        assertEquals(emptyList(), bills.takeReminders(today))
    }

    @Test fun minimumPaidAfterTheDueDateIsPartPaidWithoutAnAlarm() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("AX-SBICRD-S", "We have received payment of Rs.5,000.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 11, 20))
        val today = LocalDate(2026, 11, 27)
        val ui = cardUi(bill("SBI Card|12", today), Currency.INR)
        assertEquals("Part paid", ui.status)
        assertEquals(CardTone.DUE_SOON, ui.tone)
        trackAll(today)
        assertEquals(emptyList(), bills.takeReminders(today))
    }

    @Test fun billDueTodayFromAnIssuerThatNeverSaysCreditCard() {
        receive("VM-BOBONE-S", "Rs.300.00 spent on your BOBCARD ending 6671 at CAFE on 01-11-26.", LocalDate(2026, 11, 1))
        receive("VM-BOBONE-S", "Dear User,Your bill of Rs. 1034.6 is due today.Clear your dues and protect your credit score from falling.", LocalDate(2026, 12, 5))
        receive("VM-BOBONE-S", "Dear User,Your bill of Rs. 1034.6 is OVERDUE. Avoid late payment charges by paying just Rs. 100.0 today.", LocalDate(2026, 12, 7))
        val b = bills.bills(LocalDate(2026, 12, 8)).single { it.bank == "BOB Card" }
        assertEquals("6671", b.digits)
        assertEquals(LocalDate(2026, 12, 5), b.dueDate)
        assertEquals(103460L, b.totalMinor)
        assertTrue(b.overdue)
        // A phone company's bill is not a card bill.
        assertNull(CardBillParser.bill("VM-AIRTEL-S", "Your bill of Rs. 499 is due today.", LocalDate(2026, 12, 5)))
    }

    @Test fun oneCardLatePaymentSettlesTheOverdueBillAndItsNextBillIsRead() {
        receive("VM-BOBONE-S", "Rs.300.00 spent on your BOBCARD ending 6671 at CAFE on 01-11-26.", LocalDate(2026, 11, 1))
        receive("VM-BOBONE-S", "Dear User,Your bill of Rs. 1500.5 is due today.Clear your dues and protect your credit score from falling.", LocalDate(2026, 12, 5))
        // Paid late, with a penalty on top.
        receive("VA-BOBONE-S", "Hola! that was sweet. We have received payment against your OneCard for Rs.  1,850.00 on 18 Dec 2026.", LocalDate(2026, 12, 18))
        receive("VA-BOBONE-S", "New bill generated for your BOBCARD One Credit Card. Please pay Rs.640.25 by 04 Jan, 2027 via the OneCard app.", LocalDate(2026, 12, 20))

        assertEquals(CardPaymentSms("BOB Card", null, 185000, 0),
            CardBillParser.payment("VA-BOBONE-S", "Hola! that was sweet. We have received payment against your OneCard for Rs.  1,850.00 on 18 Dec 2026."))
        val b = bills.bills(LocalDate(2027, 1, 1)).single { it.bank == "BOB Card" }
        assertEquals(LocalDate(2027, 1, 4), b.dueDate)
        assertEquals(64025L, b.totalMinor)
        assertEquals(BillState.OPEN, b.state)
        val december = b.history.first()
        assertEquals(LocalDate(2026, 12, 5), december.dueDate)
        assertEquals(BillState.PAID, december.state)
        assertEquals(185000L, december.paidMinor)
        assertTrue(december.messages.any { it.payment })
    }

    @Test fun paymentsLongAfterTheDueDateDontPileOntoAnOldBill() {
        receive("AD-RBLBNK-S", "Total amt of Rs.6150 is due by 10/10/26 on RBL Bank Credit Card (xxxx56). Pls Pay at rbl", LocalDate(2026, 9, 25))
        receive("AD-RBLBNK-S", "Payment of INR 6150.00 received on RBL Bank Credit Card XX56 on 06-10-2026, Avl Limit INR 41000.40.", LocalDate(2026, 10, 6))
        receive("AD-RBLBNK-S", "Payment of INR 2875.00 received on RBL Bank Credit Card XX56 on 30-11-2026, Avl Limit INR 41000.00.", LocalDate(2026, 11, 30))
        assertEquals(615000L, bill("RBL Bank|56", LocalDate(2026, 12, 5)).paidMinor)
    }

    @Test fun newStatementShowsTheLastBill() {
        receive("VM-MYSBIC-S", "E-statement of SBI Credit Card ending XX12 dated 04/10/2026 has been mailed. Total Amt Due Rs 16940; Min Amt Due Rs 338; Payable by 24/10/2026.", LocalDate(2026, 10, 4))
        receive("AX-SBICRD-S", "We have received payment of Rs.16,940.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 10, 20))
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val ui = cardUi(bill("SBI Card|12", LocalDate(2026, 11, 10)), Currency.INR)
        assertEquals("Due 24 Nov", ui.dueLabel)
        assertEquals("Last bill due 24 Oct: paid", ui.previous)
    }

    // ---- Statement SMS with no amount or due date ----

    private val notice = "Hi, bill for your RBL Bank Credit Card (XX58), dated 20/08/26 has been sent to your email ID. View your statement here : https://example.in/x"

    @Test fun aStatementWithNoAmountOrDueDateIsStillACardsBill() {
        receive("AD-RBLCRD-S", notice, LocalDate(2026, 8, 23))
        val b = bill("RBL Bank|58", LocalDate(2026, 8, 25))
        assertEquals(CardStatus.PENDING, b.status) // new card: confirmed in Review like any other
        assertEquals(BillState.OPEN, b.state)
        assertNull(b.dueDate)
        assertNull(b.totalMinor)
        assertEquals(LocalDate(2026, 8, 20), b.cycleDate) // the date it's "dated", not the day it came
        val ui = cardUi(b, Currency.INR)
        assertEquals("Statement 20 Aug · no amount or due date in the SMS", ui.dueLabel)
        assertEquals("No payment yet", ui.status)
        bills.decide(b.key, CardStatus.TRACKED, null, 0)
        assertEquals(emptyList(), bills.takeReminders(LocalDate(2026, 9, 30))) // no due date, no alarm
    }

    @Test fun theBanksPaymentSmsMarksSuchABillPaid() {
        receive("AD-RBLCRD-S", notice, LocalDate(2026, 8, 23))
        receive("AD-RBLBNK-S", "Payment of INR 4210.00 received on RBL Bank Credit Card XX58 on 01-09-2026, Avl Limit INR 30000.00.", LocalDate(2026, 9, 1))
        val b = bill("RBL Bank|58", LocalDate(2026, 9, 2))
        assertEquals(BillState.PAID, b.state)
        assertEquals(421000L, b.paidMinor)
        assertEquals("Paid", cardUi(b, Currency.INR).status)
    }

    @Test fun aNoticeAndTheReminderWithTheDueDateAreOneBill() {
        receive("AD-RBLCRD-S", notice, LocalDate(2026, 8, 23))
        receive("AD-RBLCRD-S", "Total amt of Rs.5310 is due by 09/09/26 on RBL Bank Credit Card (xxxx58). Pls Pay at https://example.in/y", LocalDate(2026, 9, 3))
        val b = bill("RBL Bank|58", LocalDate(2026, 9, 4))
        assertEquals(LocalDate(2026, 9, 9), b.dueDate)
        assertEquals(531000L, b.totalMinor)
        assertEquals(emptyList(), b.history)
        assertEquals(2, b.messages.size)
    }

    @Test fun aNoticeWithNoAmountIsKeptButOtherSmsWithoutMoneyAreNot() {
        receive("AD-RBLCRD-S", notice, LocalDate(2026, 8, 23))
        receive("VM-POWERB-S", "Your electricity bill for August has been generated. View it in the app.", LocalDate(2026, 8, 23))
        receive("VM-FRIEND-S", "See you at 7 tonight", LocalDate(2026, 8, 23))
        assertEquals(listOf(notice), db.smsQueries.searchSms("").executeAsList().map { it.body })
        assertEquals(0L, db.smsQueries.countCandidatesBetween(0, Long.MAX_VALUE).executeAsOne()) // not a payment to tag
    }

    @Test fun onlyAStatementThatIsOutCountsWithoutAnAmount() {
        assertNotNull(CardBillParser.bill("VM-AXISBK-S", "Your Axis Bank Credit Card statement for XX58 is generated. View it in the app.", LocalDate(2026, 8, 23)))
        // From the bank only: a bill app repeating it isn't another card.
        assertNull(CardBillParser.bill("JD-CREDIN-S", "Your credit card bill for YES Bank XXXX-4458 has been generated. Tap to pay.", LocalDate(2026, 8, 23)))
        assertNotNull(CardBillParser.bill("VD-HDFCBK-S", "Statement Generated: For HDFC Bank Credit Card XX2958. View: https://example.in/s", LocalDate(2026, 12, 16)))
        assertNull(CardBillParser.bill("VM-ABCBNK-S", "OTP 123456 to view your ABC Bank Credit Card statement sent to you. Do not share.", LocalDate(2026, 8, 23)))
        assertNull(CardBillParser.bill("VM-ABCBNK-S", "Pay your ABC Bank Credit Card outstanding in easy EMIs. Apply now.", LocalDate(2026, 8, 23)))
        assertNull(CardBillParser.bill("VM-ABCBNK-S", "Rs.500 spent on ABC Bank Credit Card XX58 at SHOP. Statement will be generated on 20th.", LocalDate(2026, 8, 23)))
    }

    // ---- History and the real SMS ----

    @Test fun everyEarlierBillIsKeptWithItsStatus() {
        receive("VM-MYSBIC-S", "E-statement of SBI Credit Card ending XX12 dated 04/09/2026 has been mailed. Total Amt Due Rs 13650; Min Amt Due Rs 273; Payable by 24/09/2026.", LocalDate(2026, 9, 4))
        receive("VM-MYSBIC-S", "E-statement of SBI Credit Card ending XX12 dated 04/10/2026 has been mailed. Total Amt Due Rs 16940; Min Amt Due Rs 338; Payable by 24/10/2026.", LocalDate(2026, 10, 4))
        receive("AX-SBICRD-S", "We have received payment of Rs.16,940.00 via BBPS & the same has been credited to your SBI Credit Card.", LocalDate(2026, 10, 20))
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val b = bill("SBI Card|12", LocalDate(2026, 11, 10))
        assertEquals(LocalDate(2026, 11, 24), b.dueDate)
        assertEquals(BillState.OPEN, b.state)
        // Newest first: October paid; September had no payment before October's statement carried it.
        assertEquals(listOf(LocalDate(2026, 10, 24) to BillState.PAID, LocalDate(2026, 9, 24) to BillState.CARRIED),
            b.history.map { it.dueDate to it.state })
        assertEquals("No payment seen", cardUi(b.history[1], Currency.INR).status)
        // A later reminder gives all four digits: every bill of the card uses them.
        receive("VA-SBICRD-S", "Dear SBI Cardholder, outstanding of Rs. 11820.00, on your credit card ending 6312 is due on 24-NOV-26. Min. Amount Due: Rs. 236.00.", LocalDate(2026, 11, 20))
        val named = bill("SBI Card|12", LocalDate(2026, 11, 21))
        assertEquals(listOf("6312", "6312", "6312"), (listOf(named) + named.history).map { it.digits })
        assertTrue(cardUi(b.history[1], Currency.INR).canMarkPaid)
    }

    @Test fun eachBillCarriesTheRealSmsItCameFrom() {
        val paid = "We have received payment of Rs.11,820.00 via BBPS & the same has been credited to your SBI Credit Card."
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("AX-SBICRD-S", paid, LocalDate(2026, 11, 20))
        val b = bill("SBI Card|12", LocalDate(2026, 11, 21))
        assertEquals(listOf(statement to false, paid to true), b.messages.map { it.body to it.payment })

        val lines = cardUi(b, Currency.INR, tz).messages
        // Newest first, labelled with what it is, the date and the sender.
        assertEquals(listOf("Payment · 20 Nov 2026 · SBICRD", "Bill · 4 Nov 2026 · MYSBIC"), lines.map { it.label })
        assertEquals(paid, lines.first().body)
    }

    // ---- Reminders ----

    @Test fun remindsOnTheDueDateAndOnceOverdueEachOnlyOnce() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        trackAll(LocalDate(2026, 11, 20))
        assertEquals(emptyList(), bills.takeReminders(LocalDate(2026, 11, 20)))

        val due = bills.takeReminders(LocalDate(2026, 11, 24)).single()
        assertEquals(false, due.overdue)
        assertEquals(emptyList(), bills.takeReminders(LocalDate(2026, 11, 24)))

        val overdue = assertNotNull(bills.takeReminders(LocalDate(2026, 11, 25)).singleOrNull())
        assertTrue(overdue.overdue)
        assertEquals(emptyList(), bills.takeReminders(LocalDate(2026, 11, 26)))
    }

    @Test fun paidBillsAndRemindersOffNeverRing() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        bills.remindersOn = false
        trackAll(LocalDate(2026, 11, 24))
        assertEquals(emptyList(), bills.takeReminders(LocalDate(2026, 11, 24)))
        bills.remindersOn = true
        bills.markPaid("SBI Card|12", LocalDate(2026, 11, 24), true)
        assertEquals(emptyList(), bills.takeReminders(LocalDate(2026, 11, 25)))
    }
}
