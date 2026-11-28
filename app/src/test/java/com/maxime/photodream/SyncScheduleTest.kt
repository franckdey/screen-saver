package com.maxime.photodream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SyncScheduleTest {

    private fun photos(n: Int) = (1..n).map { RemotePhoto("Dossier${it % 7}\\IMG_$it.jpg", 10L, 1L) }

    @Test
    fun `deux appareils avec les memes photos montrent la meme photo au meme moment`() {
        val all = photos(200)
        // la télé et la tablette ont reçu la liste du NAS dans un ordre différent
        val tv = SyncSchedule(8_000, random = true)
        val tablet = SyncSchedule(8_000, random = true)
        val shuffled = all.shuffled(kotlin.random.Random(3))
        val now = 1_764_350_000_000L
        for (slot in tv.slotAt(now) until tv.slotAt(now) + 500) {
            assertEquals(tv.photoAt(slot, all), tablet.photoAt(slot, shuffled))
        }
    }

    @Test
    fun `chaque tour montre chaque photo une seule fois, dans un nouvel ordre`() {
        val all = photos(60)
        val s = SyncSchedule(5_000, random = true)
        val round1 = (60L * 10 until 60L * 11).map { s.photoAt(it, all) }
        val round2 = (60L * 11 until 60L * 12).map { s.photoAt(it, all) }
        assertEquals(all.toSet(), round1.toSet())
        assertEquals(60, round1.distinct().size)
        assertEquals(all.toSet(), round2.toSet())
        assertNotEquals(round1, round2)
    }

    @Test
    fun `en aleatoire, pas deux photos du meme dossier a la suite`() {
        val all = photos(70)
        val order = SyncSchedule.orderOf(42, all, random = true)
        // (en toute fin de tour, il peut ne rester que des photos d'un même dossier)
        for (i in 1 until 50) {
            assertNotEquals(Variety.group(order[i - 1].path), Variety.group(order[i].path))
        }
    }

    @Test
    fun `dossier par dossier, l'ordre habituel`() {
        val all = photos(30)
        val s = SyncSchedule(5_000, random = false)
        assertEquals(PhotoPlayer.ordered(all), (0L until 30L).map { s.photoAt(it, all.reversed()) })
    }

    @Test
    fun `creneaux d'apres l'heure`() {
        val s = SyncSchedule(10_000, random = true)
        assertEquals(0L, s.slotAt(9_999))
        assertEquals(1L, s.slotAt(10_000))
        assertEquals(-1L, s.slotAt(-1))
        assertEquals(20_000L, s.slotStart(2))
        assertEquals(-1L to 9, s.position(-1, 10))
        assertEquals(3L to 2, s.position(32, 10))
    }

    @Test
    fun `l'ordre d'un tour est garde en memoire, et recalcule si la liste change`() {
        val all = photos(20)
        val s = SyncSchedule(5_000, random = true)
        val first = s.order(5, all)
        s.order(6, all) // le tour suivant, préparé à l'avance
        assertSame(first, s.order(5, all))
        val more = all + RemotePhoto("Nouveau\\IMG_X.jpg", 1L, 1L)
        assertEquals(21, s.order(5, more).size)
    }

    @Test
    fun `sans photo, rien a montrer`() {
        assertNull(SyncSchedule(5_000, random = true).photoAt(12, emptyList()))
    }

    @Test
    fun `empreinte stable`() {
        // la même valeur sur tous les appareils et toutes les versions : ne pas changer le calcul
        assertEquals(SyncSchedule.hash(7, "a\\b.jpg"), SyncSchedule.hash(7, "a\\b.jpg"))
        assertNotEquals(SyncSchedule.hash(7, "a\\b.jpg"), SyncSchedule.hash(8, "a\\b.jpg"))
    }
}
