package com.maxime.photodream

/**
 * Synchronisation entre appareils (la télé et la tablette…), sans les relier entre eux : chacun
 * calcule, d'après l'heure (réglée automatiquement par Internet sur Android), quelle photo montrer.
 * Avec les mêmes dossiers et les mêmes réglages, tous montrent la même photo au même moment.
 *
 * Le temps est découpé en créneaux de [periodMs] comptés depuis le 1er janvier 1970. Un tour
 * fait passer chaque photo une fois ; en aléatoire, l'ordre de chaque tour est tiré de son
 * numéro, et ne dépend donc pas de l'ordre dans lequel le NAS a donné les photos.
 * Sans dessin, pour pouvoir être testé.
 */
class SyncSchedule(val periodMs: Long, private val random: Boolean) {

    init {
        require(periodMs > 0)
    }

    private class Cached(val photos: List<RemotePhoto>, val round: Long, val order: List<RemotePhoto>)

    /** Les deux derniers tours calculés (le tour en cours et le suivant, qu'on prépare à l'avance). */
    @Volatile private var cached: List<Cached> = emptyList()

    /** Numéro du créneau à l'heure [wallMs] (heure de l'horloge, en ms depuis 1970). */
    fun slotAt(wallMs: Long): Long = Math.floorDiv(wallMs, periodMs)

    /** Heure de début du créneau [slot]. */
    fun slotStart(slot: Long): Long = slot * periodMs

    /** Le tour du créneau [slot] et la place de sa photo dans ce tour. */
    fun position(slot: Long, count: Int): Pair<Long, Int> =
        Math.floorDiv(slot, count.toLong()) to Math.floorMod(slot, count.toLong()).toInt()

    /** La photo à montrer pendant le créneau [slot], ou null sans photo. */
    fun photoAt(slot: Long, photos: List<RemotePhoto>): RemotePhoto? {
        if (photos.isEmpty()) return null
        val (round, pos) = position(slot, photos.size)
        return order(round, photos)[pos]
    }

    /** L'ordre des photos pendant le tour [round] (gardé en mémoire : un tour dure longtemps). */
    fun order(round: Long, photos: List<RemotePhoto>): List<RemotePhoto> {
        cached.firstOrNull { it.photos === photos && it.round == round }?.let { return it.order }
        // calculé hors de tout verrou : au pire deux fils le calculent en même temps, avec le même résultat
        val order = orderOf(round, photos, random)
        cached = (listOf(Cached(photos, round, order)) + cached.filter { it.photos === photos }).take(2)
        return order
    }

    companion object {
        /**
         * Ordre d'un tour, identique sur tous les appareils qui ont les mêmes photos : dossier par
         * dossier, ou mélangé d'après le numéro du tour (sans deux photos du même dossier à la suite).
         */
        fun orderOf(round: Long, photos: List<RemotePhoto>, random: Boolean): List<RemotePhoto> {
            // d'abord par chemin exact : deux appareils qui ont reçu la liste dans un autre ordre tombent pareil
            val base = photos.sortedBy { it.path }
            if (!random) return PhotoPlayer.ordered(base)
            val mixed = base.sortedWith(compareBy<RemotePhoto> { hash(round, it.path) }.thenBy { it.path })
            return Variety.spreadPhotos(mixed)
        }

        /** Empreinte FNV-1a sur 64 bits : la même partout, contrairement à hashCode() qui peut changer. */
        fun hash(round: Long, path: String): Long {
            var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            fun mix(b: Int) {
                h = (h xor (b.toLong() and 0xFF)) * 0x100000001b3L
            }
            for (i in 0 until 8) mix((round ushr (8 * i)).toInt())
            for (c in path) {
                mix(c.code)
                mix(c.code ushr 8)
            }
            // dernier brassage, pour que des chemins voisins ne restent pas voisins
            h = h xor (h ushr 33)
            h *= -0xae502812aa7333L
            h = h xor (h ushr 33)
            return h
        }
    }
}
