package com.maxime.photodream

import com.maxime.photodream.Timeline.Companion.FADE_MS
import com.maxime.photodream.Timeline.Companion.PAUSE_MAX_MS
import com.maxime.photodream.Timeline.Companion.PAUSE_MS
import com.maxime.photodream.Timeline.Companion.RETRY_MS
import com.maxime.photodream.Timeline.Companion.ZOOM_MS
import com.maxime.photodream.Timeline.Event
import com.maxime.photodream.Timeline.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineTest {
    private val hold = 8_000L
    private val timeline = Timeline(hold)
    private var now = 0L

    /** Avance l'horloge pas à pas (comme les images de l'animation) et récupère les évènements. */
    private fun advance(ms: Long, nextReady: Boolean = true, loading: Boolean = false): List<Event> {
        val events = mutableListOf<Event>()
        val end = now + ms
        while (now < end) {
            now = minOf(end, now + 16)
            events += timeline.update(now, nextReady, loading)
        }
        return events
    }

    private fun startPhoto() {
        assertEquals(listOf(Event.START_PHOTO), advance(PAUSE_MS))
    }

    @Test
    fun `cycle complet d'une photo`() {
        startPhoto()
        assertEquals(Phase.FADE_IN, timeline.phase)
        advance(FADE_MS)
        assertEquals(Phase.ZOOM_IN, timeline.phase)
        advance(ZOOM_MS)
        assertEquals(Phase.HOLD, timeline.phase)
        advance(hold)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
        advance(ZOOM_MS)
        assertEquals(Phase.FADE_OUT, timeline.phase)
        val events = advance(FADE_MS, nextReady = false)
        assertEquals(listOf(Event.PHOTO_DONE), events)
        assertEquals(Phase.WAIT, timeline.phase)
    }

    @Test
    fun `une video reste en plein ecran jusqu'a sa fin`() {
        startPhoto()
        advance(FADE_MS)
        advance(ZOOM_MS)
        assertEquals(Phase.HOLD, timeline.phase)
        timeline.held = true
        advance(hold * 10)
        assertEquals(Phase.HOLD, timeline.phase)
        // fin de la vidéo : la vue demande la suite
        timeline.skip()
        advance(16)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
    }

    @Test
    fun `video illisible, elle part apres le reste de la duree normale`() {
        startPhoto()
        advance(FADE_MS)
        advance(ZOOM_MS)
        timeline.held = true
        advance(hold * 3)
        timeline.held = false
        advance(hold / 2 - 32)
        assertEquals(Phase.HOLD, timeline.phase)
        advance(64)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
    }

    @Test
    fun `aucune photo ne part tant que rien n'est charge`() {
        val events = advance(5_000, nextReady = false, loading = true)
        assertTrue(events.isEmpty())
        assertEquals(Phase.WAIT, timeline.phase)
    }

    @Test
    fun `nouvel essai de chargement apres 15 secondes sans photo`() {
        val events = advance(RETRY_MS + 100, nextReady = false, loading = false)
        assertEquals(listOf(Event.RETRY_LOAD), events)
    }

    @Test
    fun `pas de nouvel essai pendant un chargement`() {
        assertTrue(advance(RETRY_MS * 2, nextReady = false, loading = true).isEmpty())
    }

    @Test
    fun `photo fixee reste en plein ecran bien au-dela de la duree normale`() {
        startPhoto()
        advance(FADE_MS + ZOOM_MS + 1_000)
        timeline.togglePause(now)
        advance(hold * 5) // 40 s
        assertEquals(Phase.HOLD, timeline.phase)
        assertTrue(timeline.paused)
    }

    @Test
    fun `relance manuelle de la photo fixee`() {
        startPhoto()
        advance(FADE_MS + ZOOM_MS + 1_000)
        timeline.togglePause(now)
        advance(20_000)
        timeline.togglePause(now)
        assertFalse(timeline.paused)
        // le temps d'affichage restant (la moitié) s'écoule puis la photo repart
        advance(hold / 2 + 100)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
    }

    @Test
    fun `reprise automatique au bout d'une minute`() {
        startPhoto()
        advance(FADE_MS + ZOOM_MS + 1_000)
        timeline.togglePause(now)
        val before = advance(PAUSE_MAX_MS - 100)
        assertFalse(Event.AUTO_RESUMED in before)
        assertEquals(Phase.HOLD, timeline.phase)
        val after = advance(200)
        assertEquals(listOf(Event.AUTO_RESUMED), after)
        assertFalse(timeline.paused)
        advance(hold / 2 + 100)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
    }

    @Test
    fun `pause demandee avant le plein ecran s'applique a l'arrivee`() {
        startPhoto()
        timeline.togglePause(now)
        advance(FADE_MS + ZOOM_MS + hold * 2)
        assertEquals(Phase.HOLD, timeline.phase)
    }

    @Test
    fun `photo suivante tout de suite`() {
        startPhoto()
        advance(FADE_MS + ZOOM_MS + 500)
        timeline.togglePause(now)
        timeline.skip()
        assertFalse(timeline.paused)
        advance(32)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
    }

    @Test
    fun `valeurs dessinees a chaque etape`() {
        assertEquals(0f, timeline.frame(now).alpha, 0f)
        startPhoto()
        advance(FADE_MS / 2)
        val fading = timeline.frame(now)
        assertEquals(0f, fading.zoom, 0f)
        assertTrue(fading.alpha in 0.3f..0.7f)
        advance(FADE_MS / 2)
        var last = -1f
        repeat(10) {
            advance(ZOOM_MS / 10 - 1)
            val z = timeline.frame(now).zoom
            assertTrue("le zoom doit grandir", z >= last)
            last = z
        }
        advance(hold / 2)
        val holding = timeline.frame(now)
        assertEquals(1f, holding.zoom, 0f)
        assertTrue(holding.kenBurns in 0.4f..0.6f)
    }

    @Test
    fun `courbe d'acceleration`() {
        assertEquals(0f, Timeline.ease(0f), 1e-6f)
        assertEquals(0.5f, Timeline.ease(0.5f), 1e-6f)
        assertEquals(1f, Timeline.ease(1f), 1e-6f)
        var previous = 0f
        for (i in 1..100) {
            val v = Timeline.ease(i / 100f)
            assertTrue(v >= previous)
            previous = v
        }
        // symétrique : démarre et finit en douceur
        assertEquals(1f - Timeline.ease(0.2f), Timeline.ease(0.8f), 1e-5f)
    }

    @Test
    fun `reset repart sans photo et relance la suivante apres l'attente`() {
        advance(PAUSE_MS + FADE_MS + ZOOM_MS + 100)
        assertEquals(Phase.HOLD, timeline.phase)
        timeline.togglePause(now)
        timeline.reset(now)
        assertEquals(Phase.WAIT, timeline.phase)
        assertFalse(timeline.paused)
        assertTrue(Event.START_PHOTO in advance(PAUSE_MS + 50))
    }

    @Test
    fun `apres un zoom la photo garde le temps qui lui restait`() {
        startPhoto()
        advance(FADE_MS + ZOOM_MS + hold / 2)
        assertEquals(Phase.HOLD, timeline.phase)
        // zoom de 5 minutes : le déroulé ne tourne pas pendant ce temps
        now += 300_000
        timeline.shift(300_000)
        advance(hold / 2 - 100)
        assertEquals(Phase.HOLD, timeline.phase)
        advance(200)
        assertEquals(Phase.ZOOM_OUT, timeline.phase)
    }

    @Test
    fun `synchronise, la photo part a l'heure prevue et le cycle dure exactement un creneau`() {
        val period = Timeline.cycleMs(hold)
        now = 5_000
        timeline.syncStart = 10_000
        // photo prête, mais pas encore l'heure
        assertTrue(advance(4_900).isEmpty())
        assertEquals(Phase.WAIT, timeline.phase)
        assertEquals(listOf(Event.START_PHOTO), advance(200))
        // un deuxième appareil, dont les images tombent à d'autres moments, reste en phase
        val other = Timeline(hold).apply { syncStart = 10_000 }
        var t = 9_993L
        val events = mutableListOf<Event>()
        while (t + 17 < 10_000 + period - Timeline.PAUSE_MS) {
            t += 17
            events += other.update(t, nextReady = true, loading = false)
        }
        assertEquals(listOf(Event.START_PHOTO), events)
        assertEquals(Phase.FADE_OUT, other.phase)
        other.update(10_000 + period - Timeline.PAUSE_MS, nextReady = true, loading = false)
        assertEquals(Phase.WAIT, other.phase)
        // le créneau suivant : pas avant son heure
        other.syncStart = 10_000 + period
        assertTrue(other.update(10_000 + period - 1, nextReady = true, loading = false).isEmpty())
        assertEquals(listOf(Event.START_PHOTO), other.update(10_000 + period + 5, nextReady = true, loading = false))
    }

    @Test
    fun `synchronise, une photo prete trop tard attend le creneau suivant`() {
        now = 0
        timeline.syncStart = 1_000
        advance(1_000 + timeline.latestStart() + 50, nextReady = false, loading = true)
        assertTrue(advance(100).isEmpty())
        assertEquals(Phase.WAIT, timeline.phase)
    }

    @Test
    fun `synchronise, une photo en retard part quand meme et revient a sa place a l'heure prevue`() {
        val period = Timeline.cycleMs(hold)
        now = 0
        timeline.syncStart = 1_000
        // prête 4 s après l'heure prévue (NAS qui se réveille) : elle part tout de suite
        advance(5_000, nextReady = false, loading = true)
        assertEquals(listOf(Event.START_PHOTO), advance(16))
        val startedAt = now
        // fondu et zoom complets, mais 4 s de moins en plein écran
        advance(FADE_MS + ZOOM_MS + 50)
        assertEquals(Phase.HOLD, timeline.phase)
        val holdStart = now
        while (timeline.phase == Phase.HOLD) advance(16)
        assertTrue(now - holdStart in (hold - 4_016 - 100)..(hold - 4_016 + 100))
        assertTrue(startedAt > 5_000)
        // et le cycle finit à l'heure, prêt pour la photo du créneau suivant
        while (timeline.phase != Phase.WAIT) advance(16)
        assertTrue(now in (1_000 + period - PAUSE_MS)..(1_000 + period - PAUSE_MS + 32))
    }

    @Test
    fun `synchronise, une photo un peu en retard rattrape l'heure prevue`() {
        now = 0
        timeline.syncStart = 1_000
        advance(1_500, nextReady = false, loading = true)
        assertEquals(listOf(Event.START_PHOTO), advance(16))
        // le déroulé est parti de 1 000 : le fondu est déjà bien avancé
        assertTrue(timeline.frame(now).alpha > 0.7f)
    }
}
