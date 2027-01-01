package app.piggybank.ui

import app.piggybank.data.DriverFactory
import app.piggybank.data.createDatabase
import app.piggybank.db.PiggyDatabase
import app.piggybank.place.Place
import app.piggybank.place.PlaceService
import app.piggybank.review.Classifier
import app.piggybank.sms.IncomingSms
import app.piggybank.sms.SmsIngestor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The Review tagging card shows where a payment happened and opens it in the maps app.
 * The phone is mocked by [FakePlatform]; SMS are synthetic.
 */
class ReviewLocationTest {
    private val tz = TimeZone.of("Asia/Kolkata")
    private lateinit var db: PiggyDatabase
    private lateinit var platform: FakePlatform
    private lateinit var scope: CoroutineScope
    private lateinit var controller: AppController
    private var nextId = 1L

    @BeforeTest fun open() {
        db = createDatabase(DriverFactory().create())
        platform = FakePlatform()
        scope = CoroutineScope(SupervisorJob())
        controller = AppController(db, platform, scope, tz = { tz })
    }

    @AfterTest fun close() { scope.coroutineContext.job.cancel() }

    /** A payment SMS that arrived [agoMs] ago, as the receiver would store it. */
    private fun receive(body: String, agoMs: Long = 20_000): Long {
        val at = System.currentTimeMillis() - agoMs
        SmsIngestor(db, tz).ingest(listOf(IncomingSms(nextId++, "VM-HDFCBK", body, at, at)))
        Classifier(db, tz = tz).run()
        return db.txnQueries.selectWithDetailsBetween(0, Long.MAX_VALUE).executeAsList().maxBy { it.id }.id
    }

    /** Reloads the controller's state and waits for it, like the screen after SmsSync.onChange. */
    private fun refreshed(): UiState {
        controller.refresh()
        runBlocking { scope.coroutineContext.job.children.toList().joinAll() }
        return assertNotNull(controller.state)
    }

    private fun here() = Place(12.97160, 77.59460, 15.0, System.currentTimeMillis() - 5_000)

    @Test fun reviewCardCarriesThePlaceSavedForThePayment() {
        val cafe = receive("Rs.180.00 spent on HDFC Bank Card x4421 at BLUE TOKAI CAFE on 21-11-26.")
        assertEquals(listOf(cafe), PlaceService(db).attach(here(), System.currentTimeMillis(), "INR"))

        val card = refreshed().queue.single { g -> g.txns.any { it.id == cafe } }
        val place = assertNotNull(card.txns.single().place, "Review card should carry the saved place")
        assertEquals(12.97160, place.lat)
        assertEquals(77.59460, place.lon)
    }

    @Test fun seeTheLocationOpensTheMapsAppAtThatSpot() {
        val cafe = receive("Rs.180.00 spent on HDFC Bank Card x4421 at BLUE TOKAI CAFE on 21-11-26.")
        PlaceService(db).attach(here(), System.currentTimeMillis(), "INR")
        val card = refreshed().queue.single { g -> g.txns.any { it.id == cafe } }

        // What the "See the location" button does.
        controller.openMap(card.txns.single().place!!, card.title)

        assertEquals(listOf(Triple(12.97160, 77.59460, card.title)), platform.mapsOpened)
    }

    @Test fun placeSavedAfterTheFirstRefreshShowsOnTheNextOne() {
        // The receiver stores the payment (screen refreshes), and only then saves the place.
        val cafe = receive("Rs.180.00 spent on HDFC Bank Card x4421 at BLUE TOKAI CAFE on 21-11-26.")
        assertNull(refreshed().queue.single { g -> g.txns.any { it.id == cafe } }.txns.single().place)

        PlaceService(db).attach(here(), System.currentTimeMillis(), "INR")
        assertNotNull(refreshed().queue.single { g -> g.txns.any { it.id == cafe } }.txns.single().place)
    }

    @Test fun paymentWithoutAPlaceHasNoLocationButton() {
        val cafe = receive("Rs.180.00 spent on HDFC Bank Card x4421 at BLUE TOKAI CAFE on 21-11-26.")
        assertNull(refreshed().queue.single { g -> g.txns.any { it.id == cafe } }.txns.single().place)
        assertEquals(emptyList(), platform.mapsOpened)
    }
}
