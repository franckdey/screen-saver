package com.maxime.photodream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetTimeTest {

    /** Réponse d'un serveur qui a reçu la demande à [received] et répondu à [sent] (heure exacte). */
    private fun reply(received: Long, sent: Long, mode: Int = 4, stratum: Int = 1) = ByteArray(48).also {
        it[0] = (0x18 or mode).toByte()
        it[1] = stratum.toByte()
        NetTime.writeTimestamp(it, 32, received)
        NetTime.writeTimestamp(it, 40, sent)
    }

    @Test
    fun `horloge de l'appareil en retard de 3 secondes`() {
        // l'appareil envoie à 1 000 000 (son heure), 40 ms d'aller, 2 ms chez le serveur, 40 ms de retour
        val device = 1_764_350_000_000L
        val exact = device + 3_000
        val buf = reply(received = exact + 40, sent = exact + 42)
        val (travel, offset) = NetTime.parse(buf, 48, device, device + 82)!!
        assertEquals(80L, travel)
        assertEquals(3_000L, offset)
    }

    @Test
    fun `horloge de l'appareil en avance`() {
        val device = 1_764_350_000_000L
        val exact = device - 2_500
        val buf = reply(received = exact + 10, sent = exact + 10)
        assertEquals(-2_500L, NetTime.parse(buf, 48, device, device + 20)!!.second)
    }

    @Test
    fun `reponses refusees`() {
        val t = 1_764_350_000_000L
        assertNull(NetTime.parse(reply(t, t, mode = 3), 48, t, t))
        assertNull(NetTime.parse(reply(t, t, stratum = 0), 48, t, t))
        assertNull(NetTime.parse(reply(t, t), 40, t, t))
        assertNull(NetTime.parse(ByteArray(48).also { it[0] = 0x1C; it[1] = 1 }, 48, t, t))
    }

    @Test
    fun `demande au format NTP`() {
        val r = NetTime.request()
        assertEquals(48, r.size)
        assertEquals(0x1B.toByte(), r[0])
    }
}
