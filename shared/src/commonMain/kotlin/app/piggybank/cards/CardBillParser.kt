package app.piggybank.cards

import app.piggybank.core.Currency
import app.piggybank.core.Money
import app.piggybank.sms.Signature
import app.piggybank.sms.SmsParser
import kotlinx.datetime.LocalDate

/** A credit card bill as the bank's statement or reminder SMS states it. */
data class BillSms(
    val bank: String,
    /** The card's last digits as written: banks mask to 2 ("XX12") or 4 ("X1234"). Null if not written. */
    val digits: String?,
    /** Null on a statement notice that doesn't say ("your statement has been emailed"). */
    val dueDate: LocalDate?,
    /** Null when the SMS gives no total. Zero means nothing is due. */
    val totalMinor: Long?,
    val minMinor: Long?,
    val receivedAt: Long,
    /** The SMS as received; filled in by [CardBillService], empty from the parser. */
    val sender: String = "",
    val body: String = "",
    /** A statement notice's date ("dated 20/08/26", else the day it came): its bill's place when there's no due date. */
    val statementOn: LocalDate? = null,
) {
    /** Which bill of the card this SMS is about: its due date, or for a notice without one, the statement's date. */
    val cycleDate: LocalDate? get() = dueDate ?: statementOn
}

/** The bank confirming a payment towards a card bill. */
/** Sends card bills: [senderKey] is part of the SMS sender ID, [bank] the name the card gets. */
data class Issuer(val senderKey: String, val bank: String)

data class CardPaymentSms(
    val bank: String, val digits: String?, val amountMinor: Long, val receivedAt: Long,
    val sender: String = "", val body: String = "",
)

/**
 * Reads card bills and bill payments from the bank's own SMS. Generic wording, no per-bank
 * templates: "Total Due", "Total Amt Due", "Total of Rs", "Min due", "due on/by", "Payable by".
 */
object CardBillParser {
    private val I = RegexOption.IGNORE_CASE

    private val creditCard = Regex("""credit\s*card|\bcard\s*(?:no|ending|member|holder)|\bcardmember""", I)
    private val digitsPattern = Regex("""(?<![A-Za-z0-9])[xX*]+\s*(\d{2,4})(?!\d)|ending\s*(?:with|in)?\s*:?\s*[xX*]*\s*(\d{2,4})(?!\d)""", I)

    /** Where the due date is written: "is due on", "due by", "Due on:", "Payable by", "... by 05-Sep-26". */
    private val dueWord = Regex("""\bdue(?:\s+date)?\s*(?:on|by)?\s*:?\s*|\bpayable\s+by\s*:?\s*|\bby\s+(?=\d)""", I)

    private const val AMT = """[^0-9\n;]{0,14}?(?:INR|Rs\.?|₹)\s*:?\s*(\d[\d,]*(?:\.\d+)?)"""
    private val total = listOf(
        Regex("""\btotal(?:\s+(?:amount|amt))?(?:\s+due)?(?:\s+of)?$AMT""", I),
        // OneCard: "Your bill of Rs. 1,250.0 is due today"
        Regex("""\bbill\s+of$AMT""", I),
        // OneCard: "Please pay Rs.1,480.50 by 04 Jan, 2027"
        Regex("""\bpay$AMT(?=[^\n]{0,20}?\bby\b)""", I),
        // Axis reminder: "Payment of INR 5,120 for Axis Bank Credit Card ... is due on"
        Regex("""\bpayment\s+of$AMT(?=[^\n]{0,80}?\bis\s+due)""", I),
    )
    private val billWord = Regex("""\bbill\b""", I)
    /** "bill for your … Credit Card has been sent to your email", "statement … is generated", "E-statement … mailed". */
    private val statementReady = Regex("""\b(?:bill|e-?statement|statement)\b[^\n]{0,90}?\b(?:generated|sent|mailed|e-?mailed|ready|available)\b""", I)
    private val notABill = Regex("""\bOTP\b|one[ -]time password|\bspent\b|\bpurchase|\bdeclined\b|\brefund""", I)
    private val dueToday = Regex("""\bdue\s+today\b""", I)
    private val minimum = Regex("""\bmin(?:imum)?\.?(?:\s+(?:amount|amt))?(?:\s+due)?(?:\s+of)?$AMT""", I)

    /** "payment of Rs X is received", "We have received payment of", "Online Payment ... credited to your card". */
    private val paymentReceived = Regex("""\bpayment\b[^\n]{0,80}?\b(?:received|credited)\b|\breceived\s+(?:your\s+)?payment\b""", I)
    private val paymentAmount = listOf(
        Regex("""\bpayment\s+of$AMT""", I),
        // OneCard: "We have received payment against your OneCard for Rs. 1,480.50"
        Regex("""\bpayment\b[^.\n]{0,40}?\bfor$AMT""", I),
    )
    private val notAPayment = Regex("""\bis\s+due\b|\bdue\s+(?:on|by)\b|\bemi\b|reward|cashback|refund|reversal""", I)

    /** [receivedOn] dates "is due today" reminders, which carry no date of their own. */
    fun bill(sender: String, body: String, receivedOn: LocalDate? = null): BillSms? {
        val issuer = issuerOf(sender)
        // OneCard-style "Your bill of Rs. 1,250.0 is due today" never says "credit card": the card issuer's sender does.
        val aboutACard = creditCard.containsMatchIn(body) || (billWord.containsMatchIn(body) && issuer != null)
        if (!aboutACard || paymentReceived.containsMatchIn(body) && !body.contains("due", ignoreCase = true)) return null
        val due = dueDate(body) ?: receivedOn?.takeIf { dueToday.containsMatchIn(body) }
        val totalMinor = total.firstNotNullOfOrNull { p -> p.find(body)?.let { amount(it.groupValues[1]) } }
        val minMinor = minimum.find(body)?.let { amount(it.groupValues[1]) }
        if (due != null && (totalMinor != null || minMinor != null)) {
            return BillSms(bankOf(sender, body), digitsOf(body), due, totalMinor, minMinor, receivedAt = 0)
        }
        // No amount or no due date: a bill only if it says the statement is out ("sent to your email ID");
        // paid once the bank's payment SMS comes. A reminder with no amount ("Pay your outstanding in EMIs") isn't one.
        // Only from the bank itself: apps like CRED repeat the bank's bill under their own sender.
        if (issuer == null || !statementReady.containsMatchIn(body) || notABill.containsMatchIn(body)) return null
        val statementOn = receivedOn?.let { on ->
            SmsParser.findDates(body).firstOrNull { it <= on && it.toEpochDays() >= on.toEpochDays() - 10 } ?: on
        }
        return BillSms(bankOf(sender, body), digitsOf(body), due, null, null, receivedAt = 0, statementOn = statementOn)
    }

    fun payment(sender: String, body: String): CardPaymentSms? {
        if (!creditCard.containsMatchIn(body) && !body.contains("card", ignoreCase = true)) return null
        if (!paymentReceived.containsMatchIn(body) || notAPayment.containsMatchIn(body)) return null
        val minor = paymentAmount.firstNotNullOfOrNull { p -> p.find(body)?.let { amount(it.groupValues[1]) } } ?: return null
        if (minor <= 0) return null
        return CardPaymentSms(bankOf(sender, body), digitsOf(body), minor, receivedAt = 0)
    }

    private fun dueDate(body: String): LocalDate? {
        for (m in dueWord.findAll(body)) {
            val after = body.substring(m.range.last + 1).take(14)
            val d = SmsParser.findDate(after) ?: continue
            // The date must start right after the keyword, not somewhere later in the sentence.
            if (after.trimStart().firstOrNull()?.isDigit() == true) return d
        }
        return null
    }

    private fun digitsOf(body: String): String? =
        digitsPattern.find(body)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }

    private fun amount(text: String): Long? = Money.parse(text.trimEnd(',', '.'), Currency.INR)?.minor

    /**
     * The banks whose SMS PiggyBank reads for card bills.
     * Banks send from several sender IDs (SBICRD, MYSBIC): one name per bank so the card matches.
     */
    val ISSUERS: List<Issuer> = listOf(
        "SBI" to "SBI Card", "HDFC" to "HDFC Bank", "ICICI" to "ICICI Bank", "AXIS" to "Axis Bank",
        "YESB" to "YES BANK", "RBL" to "RBL Bank", "KOTAK" to "Kotak", "IDFC" to "IDFC FIRST", "INDUS" to "IndusInd",
        "AMEX" to "Amex", "AUBANK" to "AU Bank", "ONECRD" to "OneCard", "SCB" to "Standard Chartered", "HSBC" to "HSBC",
        "BOB" to "BOB Card", "CITI" to "Citi",
    ).map { (key, bank) -> Issuer(key, bank) }

    /** The issuer whose sender key is in this SMS sender ID; the longest key wins ("BOBONE" over "BOB"). */
    fun issuerOf(sender: String): Issuer? {
        val key = Signature.senderKey(sender).uppercase()
        return ISSUERS.filter { it.senderKey.isNotBlank() && key.contains(it.senderKey.uppercase()) }.maxByOrNull { it.senderKey.length }
    }

    fun bankOf(sender: String, body: String = ""): String {
        issuerOf(sender)?.let { return it.bank }
        ISSUERS.firstOrNull { it.senderKey.length >= 3 && body.contains(it.senderKey, ignoreCase = true) }?.let { return it.bank }
        return Signature.senderKey(sender)
    }
}
