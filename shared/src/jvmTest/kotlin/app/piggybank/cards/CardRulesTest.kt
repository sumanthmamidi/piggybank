package app.piggybank.cards

import app.piggybank.data.DriverFactory
import app.piggybank.data.createDatabase
import app.piggybank.db.PiggyDatabase
import app.piggybank.sms.IncomingSms
import app.piggybank.sms.SmsIngestor
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The user's card rules: new cards wait to be confirmed, and the senders read for card bills are theirs to change. */
class CardRulesTest {
    private val tz = TimeZone.of("Asia/Kolkata")
    private lateinit var db: PiggyDatabase
    private lateinit var bills: CardBillService
    private var nextId = 1L
    private val today = LocalDate(2026, 11, 24)

    @BeforeTest fun open() {
        db = createDatabase(DriverFactory().create())
        bills = CardBillService(db, tz)
    }

    private fun receive(sender: String, body: String, on: LocalDate) {
        val at = on.atStartOfDayIn(tz).toEpochMilliseconds() + 10 * 3_600_000L
        SmsIngestor(db, tz).ingest(listOf(IncomingSms(nextId++, sender, body, at, at)))
    }

    private val statement = "E-statement of SBI Credit Card ending XX12 dated 04/11/2026 has been mailed. Total Amt Due Rs 11820; Min Amt Due Rs 236; Payable by 24/11/2026."

    @Test fun aNewCardWaitsForTheUserBeforeItIsTrackedOrRings() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val b = bills.bills(today).single()
        assertEquals(CardStatus.PENDING, b.status)
        assertEquals(listOf(CardRuleRow("SBI Card|12", "SBI Card", "12", null, CardStatus.PENDING)), bills.cards())
        assertEquals(emptyList(), bills.takeReminders(today)) // due today, but not confirmed yet

        bills.decide("SBI Card|12", CardStatus.TRACKED, "  Travel card ", 1)
        val tracked = bills.bills(today).single()
        assertEquals(CardStatus.TRACKED, tracked.status)
        assertEquals("Travel card", tracked.name)
        assertEquals("Travel card", app.piggybank.ui.cardUi(tracked, app.piggybank.core.Currency.INR).card)
        assertEquals(1, bills.takeReminders(today).size)
    }

    @Test fun anIgnoredCardNeverComesBackOrRings() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        bills.bills(today)
        bills.decide("SBI Card|12", CardStatus.IGNORED, null, 1)
        // A later reminder from the same card doesn't ask again.
        receive("VM-SBICRD-S", "Dear SBI Cardholder, outstanding of Rs. 11820.00, on your credit card ending 6312 is due on 24-NOV-26. Min. Amount Due: Rs. 236.00.", LocalDate(2026, 11, 20))
        assertEquals(listOf(CardStatus.IGNORED), bills.bills(today).map { it.status })
        assertEquals("6312", bills.cards().single().digits) // the fuller digits are kept on the rule
        assertEquals(emptyList(), bills.takeReminders(today))
    }

    /** A wording PiggyBank doesn't read as a payment: the user picks it once, and it counts from then on. */
    @Test fun aPickedPaymentSmsPaysTheBillAndEveryLaterOneWordedLikeIt() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val paid = "Thank you! Rs 11,820.00 towards SBI card xx12 has been processed on 20/11/2026. Avl limit Rs 1,00,000."
        receive("VM-SBIPAY-S", paid, LocalDate(2026, 11, 20))
        receive("VM-OTHERS-S", "Rs 250.00 spent at CAFE on 21/11/2026.", LocalDate(2026, 11, 21))
        receive("VM-SBICRD-S", "Rs.499.00 spent on your SBI Credit Card ending 12 at SHOP on 22/11/26.", LocalDate(2026, 11, 22))
        receive("VM-OTHERS-S", "Rs 11,820.00 paid to SBI Card from A/c XX77 on 21/11/2026.", LocalDate(2026, 11, 21))
        receive("VM-SHOPPY-S", "Order of Rs 160.00 confirmed. Any money deducted will be refunded.", LocalDate(2026, 11, 21))
        receive("VM-OTHBNK-S", "Sent Rs.90.00 From A/C *5521 To A FRIEND On 12/11/26 Ref 100200300400", LocalDate(2026, 11, 12))
        receive("VM-HDFCBK-S", "We have received payment of Rs.500.00 towards your HDFC Bank Credit Card ending 3379.", LocalDate(2026, 11, 13))
        receive("VM-SMRTBY-S", "Congratulations! You have received an E-Voucher INR 1500 on your Credit Card.", LocalDate(2026, 11, 14))
        receive("VM-SBICRD-S", "The revised Credit Limit of your SBI Credit Card xx12 has been increased to Rs. 2,00,000.00.", LocalDate(2026, 11, 23))
        receive("VM-SBICRD-S", "Rs 806.00 debited from SBI Credit Card 12 on 23-Nov-26. Info- FOODS.", LocalDate(2026, 11, 23))
        receive("VM-SBICRD-S", "Access Loan of INR 2,00,000.00 on your SBI Credit Card 12 by providing consent here.", LocalDate(2026, 11, 23))
        receive("VM-SBICRD-S", "Dear User, your SBI Credit Card xx12 bill of Rs. 11820 is OVERDUE. Pay now.", LocalDate(2026, 11, 23))
        val due = LocalDate(2026, 11, 24)
        assertEquals(BillState.OPEN, bills.bills(today).single { it.key == "SBI Card|12" }.state)

        val picks = bills.smsCandidates("SBI Card|12", due, today, SmsKind.PAYMENT)
        assertFalse(picks.any { it.body == statement }) // the bill's own SMS isn't offered
        assertFalse(picks.any { "spent" in it.body }) // purchases are never offered
        assertFalse(picks.any { "Order" in it.body }) // nothing ties it to a card
        assertFalse(picks.any { "A FRIEND" in it.body }) // "12/11/26" is a date, not the card's digits
        assertFalse(picks.any { "3379" in it.body || "Voucher" in it.body }) // another card's payment; a voucher
        assertFalse(picks.any { "OVERDUE" in it.body }) // a reminder isn't a payment
        assertFalse(picks.any { "Limit" in it.body }) // a limit change isn't a payment
        assertFalse(picks.any { "debited from SBI Credit Card" in it.body || "Loan" in it.body })
        assertTrue(picks.any { "paid to SBI Card from A/c" in it.body }) // paying from the bank account stays
        assertEquals(paid, picks.first().body) // payment words and the card's bank first, then newest
        assertEquals(listOf(1182000L, 10000000L), picks.first().amounts)
        assertTrue(picks.first().sameBank)
        assertTrue(bills.learnPayment("SBI Card|12", picks.first().smsId, 1))

        val nov = bills.bills(today).single { it.key == "SBI Card|12" }
        assertEquals(BillState.PAID, nov.state)
        assertEquals(1182000L, nov.paidMinor)
        assertTrue(nov.messages.any { it.payment && it.body == paid })

        // Next month's payment in the same wording is read without asking; the limit isn't taken as the amount.
        receive("VM-MYSBIC-S", "E-statement of SBI Credit Card ending XX12 dated 04/12/2026 has been mailed. Total Amt Due Rs 9000; Min Amt Due Rs 180; Payable by 24/12/2026.", LocalDate(2026, 12, 4))
        receive("VM-SBIPAY-S", "Thank you! Rs 9,000.00 towards SBI card xx12 has been processed on 19/12/2026. Avl limit Rs 91,000.", LocalDate(2026, 12, 19))
        val dec = bills.bills(LocalDate(2026, 12, 24)).single { it.key == "SBI Card|12" }
        assertEquals(BillState.PAID, dec.state)
        assertEquals(900000L, dec.paidMinor)

        val rule = bills.paymentRules().single()
        assertEquals("SBI Card|12", rule.cardKey)
        bills.forgetPayment(rule.signature)
        assertEquals(BillState.OPEN, bills.bills(LocalDate(2026, 12, 24)).single { it.key == "SBI Card|12" }.state)
    }

    @Test fun anSmsThatIsGoneCantBePicked() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val id = db.smsQueries.selectCardSms().executeAsList().single().id
        receive("VM-SBIPAY-S", "Your SBI card xx12 payment is being processed. Rs 0 fee.", LocalDate(2026, 11, 20))
        assertFalse(bills.learnPayment("SBI Card|12", id + 999, 1)) // no such SMS
    }

    /** A bill in wording PiggyBank misses: the user finds it by searching, says which amount and date, and later ones are read too. */
    @Test fun aPickedBillSmsGivesTheDueAmountAndDateFromThenOn() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        val odd = "SBI Card xx12 summary 04/12/2026: Rs 9,400.00 to clear, least Rs 470.00, last day 24/12/2026."
        receive("VM-SBICRD-S", odd, LocalDate(2026, 12, 4))
        assertEquals(LocalDate(2026, 11, 24), bills.bills(LocalDate(2026, 12, 5)).single().dueDate) // not read on its own

        // Searching finds it; it carries every amount and date to choose from.
        val found = bills.smsCandidates("SBI Card|12", LocalDate(2026, 11, 24), LocalDate(2026, 12, 5), SmsKind.BILL, "summary")
        val sms = found.single()
        assertEquals(listOf(940000L, 47000L), sms.amounts)
        assertEquals(listOf(LocalDate(2026, 12, 4), LocalDate(2026, 12, 24)), sms.dates)
        assertTrue(bills.learnBill("SBI Card|12", sms.smsId, amountAt = 0, dateAt = 1, at = 1))
        assertFalse(bills.learnBill("SBI Card|12", sms.smsId, amountAt = 5, dateAt = 1, at = 1)) // no such amount

        val dec = bills.bills(LocalDate(2026, 12, 5)).single()
        assertEquals(LocalDate(2026, 12, 24), dec.dueDate)
        assertEquals(940000L, dec.totalMinor)
        assertTrue(dec.messages.any { it.body == odd })

        // January's SMS in the same wording is read without asking.
        receive("VM-SBICRD-S", "SBI Card xx12 summary 04/01/2027: Rs 5,150.00 to clear, least Rs 258.00, last day 24/01/2027.", LocalDate(2027, 1, 4))
        val jan = bills.bills(LocalDate(2027, 1, 5)).single()
        assertEquals(LocalDate(2027, 1, 24), jan.dueDate)
        assertEquals(515000L, jan.totalMinor)

        bills.forgetBill(bills.billRules().single().signature)
        assertEquals(LocalDate(2026, 11, 24), bills.bills(LocalDate(2027, 1, 5)).single().dueDate)
    }

    @Test fun billSearchWithoutWordsOffersLikelyBillsNotPurchases() {
        receive("VM-MYSBIC-S", statement, LocalDate(2026, 11, 4))
        receive("VM-SBICRD-S", "Rs.499.00 spent on your SBI Credit Card ending 12 at SHOP on 10/11/26.", LocalDate(2026, 11, 10))
        val likely = bills.smsCandidates("SBI Card|12", LocalDate(2026, 11, 24), today, SmsKind.BILL)
        assertEquals(listOf(statement), likely.map { it.body })
    }

    /** A bill SMS PiggyBank doesn't read: picked once, it's the card's bill, and next month's SMS (another month name) too. */
    @Test fun aPickedBillIsReadEveryMonthEvenWhenItNamesTheMonth() {
        val odd = "HDFC Bank Card 3379: Rs.8,450.00 owed for Nov. Least Rs.420.00. Clear by 20/12/2026."
        receive("AD-HDFCBK-S", odd, LocalDate(2026, 11, 29))
        val id = db.smsQueries.searchSms("owed for Nov").executeAsList().single().id
        val key = "HDFC Bank|79"
        val now = LocalDate(2026, 12, 1)
        assertEquals(emptyList(), bills.bills(now).filter { it.key == key }) // not read on its own

        assertTrue(bills.learnBill(key, id, amountAt = 0, dateAt = 0, at = 1))
        val card = bills.bills(now).single { it.key == key }
        assertEquals(BillState.OPEN, card.state)
        assertEquals(CardStatus.TRACKED, card.status) // picking its bill is confirming the card
        assertEquals(845000L, card.totalMinor)
        assertEquals(LocalDate(2026, 12, 20), card.dueDate)

        receive("AD-HDFCBK-S", "HDFC Bank Card 3379: Rs.3,120.00 owed for Dec. Least Rs.160.00. Clear by 20/01/2027.", LocalDate(2026, 12, 29))
        val jan = bills.bills(LocalDate(2027, 1, 2)).single { it.key == key }
        assertEquals(LocalDate(2027, 1, 20), jan.dueDate)
        assertEquals(312000L, jan.totalMinor)
    }
}
