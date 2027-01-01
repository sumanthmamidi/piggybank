package app.piggybank.ui

import app.piggybank.sms.IngestSummary

/** Stands in for the phone: SMS already set up, location allowed, and records maps requests. */
internal class FakePlatform : Platform {
    val mapsOpened = mutableListOf<Triple<Double, Double, String>>()
    override fun hasSmsPermission() = true
    override val smsDenied = false
    override fun requestSmsAccess() {}
    override fun openAppSettings() {}
    override fun importDone() = true
    override fun importHistory(months: Int) = IngestSummary()
    override fun catchUp(): IngestSummary? = null
    override val placeAccess = PlaceAccess.ALWAYS
    override fun requestPlaceAccess() {}
    override val notificationsAllowed = true
    override fun requestNotifications() {}
    override fun openMap(lat: Double, lon: Double, label: String) { mapsOpened += Triple(lat, lon, label) }
    override fun backUpNow() = "test"
    override fun pickRestore(fromFile: Boolean) {}
    override fun confirmRestore() {}
    override fun connectDrive() {}
    override fun restoreFromDrive() {}
}
