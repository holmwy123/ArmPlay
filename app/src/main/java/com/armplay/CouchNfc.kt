package com.armplay

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

/**
 * Phone-to-phone NFC the way Android allows it (Android Beam is gone): this phone acts as a card (Host Card Emulation) and the
 * joining phone reads it in reader mode (see [CouchJoinActivity]). It answers only while the Party screen is open, so pocket
 * bumps do nothing. The answer is a small JSON note: the host's address, the party code and the party Wi-Fi.
 */
class CouchNfcService : HostApduService() {
    companion object {
        /** F0 + "PALPASS": a private 8-byte application id */
        val AID = byteArrayOf(0xF0.toByte(), 0x50, 0x41, 0x4C, 0x50, 0x41, 0x53, 0x53)
        val SELECT = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, AID.size.toByte()) + AID + byteArrayOf(0x00)
    }
    private val ok = byteArrayOf(0x90.toByte(), 0x00)
    private val notNow = byteArrayOf(0x69, 0x85.toByte())            // "conditions not satisfied": the party screen is closed
    private val unknown = byteArrayOf(0x6A, 0x82.toByte())

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    override fun processCommandApdu(a: ByteArray, extras: Bundle?): ByteArray {
        if (a.size < 5 + AID.size || a[0].toInt() != 0 || (a[1].toInt() and 255) != 0xA4) return unknown
        if (!a.copyOfRange(5, 5 + AID.size).contentEquals(AID)) return unknown
        val i = Couch.info
        if (!Couch.lobbyOpen || !i.running || i.ip == null) return notNow
        val j = "{\"h\":\"${i.ip}\",\"t\":\"${i.token}\"" + (i.ssid?.let { ",\"s\":\"${esc(it)}\",\"p\":\"${esc(i.pass ?: "")}\"" } ?: "") + "}"
        val b = j.toByteArray()
        return if (b.size > 240) notNow else b + ok
    }
    override fun onDeactivated(reason: Int) {}
}
