package com.maxime.photodream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * L'heure exacte, lue sur un serveur de temps d'Internet (protocole NTP), pour la synchronisation
 * entre appareils : l'horloge d'une télé ou d'une tablette peut avoir quelques secondes d'écart,
 * ce qui suffit à décaler les photos. Sans réponse, on garde l'horloge de l'appareil.
 */
object NetTime {

    private val SERVERS = listOf("time.google.com", "time.cloudflare.com", "pool.ntp.org")
    private const val PORT = 123
    private const val TIMEOUT_MS = 2_000
    /** Mesures par serveur : on garde celle qui a voyagé le plus vite, donc la plus juste. */
    private const val SAMPLES = 4
    /** Secondes entre le 1er janvier 1900 (départ de NTP) et le 1er janvier 1970. */
    private const val EPOCH_1900 = 2_208_988_800L

    /** Écart à ajouter à l'horloge de l'appareil, en ms ; null tant qu'aucun serveur n'a répondu. */
    @Volatile var offsetMs: Long? = null
        private set

    /** L'heure exacte en ms depuis 1970 (celle de l'appareil tant qu'on ne la connaît pas mieux). */
    fun now(): Long = System.currentTimeMillis() + (offsetMs ?: 0L)

    /** Interroge les serveurs de temps ; renvoie l'écart trouvé, ou null si aucun ne répond. */
    suspend fun sync(): Long? = withContext(Dispatchers.IO) {
        for (host in SERVERS) {
            val offset = try {
                measure(host)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (offset != null) {
                offsetMs = offset
                return@withContext offset
            }
        }
        null
    }

    private fun measure(host: String): Long? {
        val address = InetAddress.getByName(host)
        var best: Pair<Long, Long>? = null // (aller-retour, écart)
        DatagramSocket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            repeat(SAMPLES) {
                val request = request()
                val sentAt = System.currentTimeMillis()
                val sentNs = System.nanoTime()
                socket.send(DatagramPacket(request, request.size, address, PORT))
                val buf = ByteArray(48)
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: java.net.SocketTimeoutException) {
                    return@repeat
                }
                val travelMs = (System.nanoTime() - sentNs) / 1_000_000
                val result = parse(buf, packet.length, sentAt, sentAt + travelMs) ?: return@repeat
                if (best == null || result.first < best!!.first) best = result
            }
        }
        return best?.second
    }

    /** Une demande NTP : version 3, mode client, le reste à zéro. */
    fun request(): ByteArray = ByteArray(48).also { it[0] = 0x1B }

    /**
     * Lit la réponse d'un serveur. [sentAt] et [receivedAt] : heure de l'appareil à l'envoi et à la
     * réception. Renvoie (durée de l'aller-retour, écart de l'horloge), ou null si la réponse ne va pas.
     */
    fun parse(buf: ByteArray, length: Int, sentAt: Long, receivedAt: Long): Pair<Long, Long>? {
        if (length < 48) return null
        val mode = buf[0].toInt() and 0x07
        val stratum = buf[1].toInt() and 0xFF
        // 4 = réponse d'un serveur ; strate 0 = serveur qui refuse de répondre
        if (mode != 4 || stratum == 0 || stratum > 15) return null
        val serverReceived = timestamp(buf, 32)
        val serverSent = timestamp(buf, 40)
        if (serverReceived <= 0 || serverSent <= 0) return null
        val travel = (receivedAt - sentAt) - (serverSent - serverReceived)
        val offset = ((serverReceived - sentAt) + (serverSent - receivedAt)) / 2
        return travel.coerceAtLeast(0) to offset
    }

    /** Heure NTP (secondes et fraction depuis 1900) en ms depuis 1970. */
    private fun timestamp(buf: ByteArray, at: Int): Long {
        var seconds = 0L
        var fraction = 0L
        for (i in 0 until 4) seconds = (seconds shl 8) or (buf[at + i].toLong() and 0xFF)
        for (i in 4 until 8) fraction = (fraction shl 8) or (buf[at + i].toLong() and 0xFF)
        if (seconds == 0L) return 0L
        return (seconds - EPOCH_1900) * 1000 + (fraction * 1000 + 0x8000_0000L) / 0x1_0000_0000L
    }

    /** Pour les tests : écrit une heure (ms depuis 1970) au format NTP. */
    fun writeTimestamp(buf: ByteArray, at: Int, ms: Long) {
        val seconds = ms / 1000 + EPOCH_1900
        val fraction = (ms % 1000) * 0x1_0000_0000L / 1000
        for (i in 0 until 4) buf[at + i] = (seconds ushr (8 * (3 - i))).toByte()
        for (i in 0 until 4) buf[at + 4 + i] = (fraction ushr (8 * (3 - i))).toByte()
    }
}
