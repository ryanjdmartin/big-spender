package com.publabs.bigspender.domain.util

import java.security.MessageDigest
import java.util.UUID

/**
 * Name-based (version 5, SHA-1) UUIDs. Used wherever two phones must independently arrive at the
 * same row id: seed data ("category:EXPENSE/Food"), the merchant index ("merchant:farm boy") and
 * the bank alerts of a shared account ("alert:...", see `NotificationIngestor`).
 */
object Uuid5 {
    /** Fixed namespace for this app. Never change it: ids derived from it are already on devices. */
    val NAMESPACE: UUID = UUID.fromString("6f0e4c1a-8a39-5d5e-9d55-b16c5be9d001")

    fun of(name: String, namespace: UUID = NAMESPACE): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(toBytes(namespace))
        sha1.update(name.toByteArray(Charsets.UTF_8))
        val hash = sha1.digest()
        hash[6] = ((hash[6].toInt() and 0x0f) or 0x50).toByte()
        hash[8] = ((hash[8].toInt() and 0x3f) or 0x80).toByte()
        var msb = 0L
        var lsb = 0L
        for (i in 0 until 8) msb = (msb shl 8) or (hash[i].toLong() and 0xff)
        for (i in 8 until 16) lsb = (lsb shl 8) or (hash[i].toLong() and 0xff)
        return UUID(msb, lsb).toString()
    }

    private fun toBytes(uuid: UUID): ByteArray {
        val out = ByteArray(16)
        var msb = uuid.mostSignificantBits
        var lsb = uuid.leastSignificantBits
        for (i in 7 downTo 0) {
            out[i] = (msb and 0xff).toByte()
            msb = msb ushr 8
        }
        for (i in 15 downTo 8) {
            out[i] = (lsb and 0xff).toByte()
            lsb = lsb ushr 8
        }
        return out
    }
}
