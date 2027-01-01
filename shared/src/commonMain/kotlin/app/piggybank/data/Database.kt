package app.piggybank.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.piggybank.db.PiggyDatabase

/** Each platform supplies its SQLite driver. The database file lives in app-private storage. */
expect class DriverFactory {
    fun create(): SqlDriver
}

const val DATABASE_NAME = "piggybank.db"

fun createDatabase(driver: SqlDriver): PiggyDatabase {
    driver.execute(null, "PRAGMA foreign_keys = ON", 0)
    upgradeInPlace(driver)
    return PiggyDatabase(driver)
}

/**
 * Small additive upgrades for databases created by earlier builds, applied once when opened.
 * Each step checks before changing anything, so running it again is harmless.
 */
internal fun upgradeInPlace(driver: SqlDriver) {
    val txnColumns = driver.executeQuery(null, "PRAGMA table_info(txn)", { c ->
        val names = mutableListOf<String>()
        while (c.next().value) names += c.getString(1)!!
        QueryResult.Value(names)
    }, 0).value

    // M3: suggestions live apart from the kind, so a suspected self-transfer still counts as a spend
    // until the user marks it. Self-transfers that older builds marked on their own go back to review.
    if (txnColumns.isNotEmpty() && "suggested_kind" !in txnColumns) {
        driver.execute(null, "ALTER TABLE txn ADD COLUMN suggested_kind TEXT CHECK (suggested_kind IN ('SPEND', 'INVESTMENT', 'SELF_TRANSFER', 'CC_BILL', 'WALLET_TOPUP'))", 0)
        driver.execute(null, "ALTER TABLE txn ADD COLUMN suggest_reason TEXT", 0)
        driver.execute(
            null,
            "UPDATE txn SET kind = 'SPEND', category_id = NULL, need_want = NULL, tag_source = NULL, reviewed_at = NULL " +
                "WHERE kind = 'SELF_TRANSFER' AND tag_source = 'RULE' AND rule_id IS NULL",
            0,
        )
    }

    // Saved places (opt-in): a side table, so payments stay as they were.
    if (txnColumns.isNotEmpty()) {
        driver.execute(
            null,
            "CREATE TABLE IF NOT EXISTS txn_place (txn_id INTEGER PRIMARY KEY REFERENCES txn(id) ON DELETE CASCADE, " +
                "lat REAL NOT NULL, lon REAL NOT NULL, accuracy_m REAL, fixed_at INTEGER NOT NULL)",
            0,
        )
    }

    // Card bills: which cards the user tracks, and the bill and payment SMS they picked.
    if (txnColumns.isNotEmpty()) {
        // An early build let the user edit card senders; that table is gone.
        driver.execute(null, "DROP TABLE IF EXISTS card_issuer", 0)
        driver.execute(null, "CREATE TABLE IF NOT EXISTS card_rule (card_key TEXT PRIMARY KEY, bank TEXT NOT NULL, digits TEXT, name TEXT, " +
            "status TEXT NOT NULL CHECK (status IN ('PENDING', 'TRACKED', 'IGNORED')), first_seen_at INTEGER NOT NULL, decided_at INTEGER)", 0)
        driver.execute(null, "CREATE TABLE IF NOT EXISTS card_payment_sms (signature TEXT PRIMARY KEY, card_key TEXT NOT NULL, " +
            "sender_key TEXT NOT NULL, amount_at INTEGER NOT NULL DEFAULT 0, example TEXT NOT NULL, created_at INTEGER NOT NULL)", 0)
        driver.execute(null, "CREATE TABLE IF NOT EXISTS card_bill_sms (signature TEXT PRIMARY KEY, card_key TEXT NOT NULL, sender_key TEXT NOT NULL, " +
            "amount_at INTEGER NOT NULL DEFAULT 0, date_at INTEGER NOT NULL DEFAULT 0, example TEXT NOT NULL, created_at INTEGER NOT NULL)", 0)
    }
}
