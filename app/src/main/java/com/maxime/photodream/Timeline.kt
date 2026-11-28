package com.maxime.photodream

import kotlin.math.min
import kotlin.math.pow

/**
 * Le déroulé d'une photo, sans aucun dessin : attente, apparition sur sa vignette, zoom,
 * affichage plein écran, retour et disparition. Gère aussi la photo fixée (avec reprise
 * automatique) et le passage à la suivante. Séparé de la vue pour pouvoir être testé.
 */
class Timeline(private val holdMs: Long) {

    enum class Phase { WAIT, FADE_IN, ZOOM_IN, HOLD, ZOOM_OUT, FADE_OUT }

    enum class Event {
        /** Une photo chargée doit sortir de sa vignette. */
        START_PHOTO,

        /** La photo est revenue à sa place : la vue peut l'oublier. */
        PHOTO_DONE,

        /** Rien n'a pu être chargé depuis un moment : on réessaie. */
        RETRY_LOAD,

        /** La photo fixée depuis une minute repart toute seule. */
        AUTO_RESUMED,
    }

    /** Ce qu'il faut dessiner à un instant donné. */
    data class Frame(val zoom: Float, val alpha: Float, val kenBurns: Float)

    var phase = Phase.WAIT
        private set
    var paused = false
        private set
    private var phaseStart = 0L
    private var pausedAt = 0L
    private var skipRequested = false

    /** Vrai pendant la lecture d'une vidéo : la photo reste en plein écran jusqu'à la fin de la vidéo. */
    var held = false

    /** Durée en plein écran de la photo en cours (plus courte pour une photo synchronisée partie en retard). */
    private var photoHoldMs = holdMs

    /**
     * Synchronisé : retard au plus, après l'heure prévue, pour qu'une photo parte encore ; il lui
     * reste alors au moins [SYNC_MIN_HOLD_MS] en plein écran. Plus tard, elle attend le créneau suivant.
     */
    fun latestStart(): Long = maxOf(SYNC_LATE_MS, holdMs - SYNC_MIN_HOLD_MS)

    /**
     * Synchronisation avec d'autres appareils : instant (même horloge que [update]) où la prochaine
     * photo doit sortir de sa vignette, ou -1 sans synchronisation. Une photo prête trop tard
     * un peu tard (moins de [SYNC_LATE_MS]) rattrape l'heure prévue ; plus tard, elle reste moins
     * longtemps en plein écran (voir [latestStart]).
     */
    var syncStart = -1L

    /** Fixe la photo (ou la prochaine) en plein écran, ou relance le défilement. */
    fun togglePause(now: Long) {
        paused = !paused
        pausedAt = now
    }

    /** Repart de zéro, sans photo affichée : la prochaine sortira après la courte attente habituelle. */
    fun reset(now: Long) {
        phase = Phase.WAIT
        phaseStart = now
        paused = false
        skipRequested = false
    }

    /**
     * Le déroulé s'est arrêté pendant [ms] (zoom dans la photo) : tout repart d'où il en était,
     * la photo garde le temps d'affichage qui lui restait.
     */
    fun shift(ms: Long) {
        phaseStart += ms
        pausedAt += ms
    }

    /** Passe tout de suite à la photo suivante. */
    fun skip() {
        paused = false
        skipRequested = true
    }

    /**
     * Fait avancer le déroulé jusqu'à [now].
     * [nextReady] : la photo suivante est chargée ; [loading] : un chargement est en cours.
     */
    fun update(now: Long, nextReady: Boolean, loading: Boolean): List<Event> {
        val events = ArrayList<Event>(1)
        if (paused && now - pausedAt >= PAUSE_MAX_MS) {
            paused = false
            events += Event.AUTO_RESUMED
        }
        val elapsed = now - phaseStart
        when (phase) {
            Phase.WAIT -> if (nextReady && canStart(now, elapsed)) {
                val start = syncStart
                photoHoldMs = holdMs
                when {
                    start < 0 -> go(Phase.FADE_IN, now)
                    // un peu en retard : le déroulé rattrape l'heure prévue
                    now - start < SYNC_LATE_MS -> go(Phase.FADE_IN, start)
                    // plus en retard : la photo part tout de suite et reste moins longtemps,
                    // pour revenir à sa place à l'heure prévue
                    else -> {
                        photoHoldMs = holdMs - (now - start)
                        go(Phase.FADE_IN, now)
                    }
                }
                events += Event.START_PHOTO
            } else if (!nextReady && !loading && elapsed > RETRY_MS) {
                phaseStart = now
                events += Event.RETRY_LOAD
            }
            Phase.FADE_IN -> if (elapsed >= FADE_MS) next(Phase.ZOOM_IN, FADE_MS, now)
            Phase.ZOOM_IN -> if (elapsed >= ZOOM_MS) next(Phase.HOLD, ZOOM_MS, now)
            Phase.HOLD -> when {
                skipRequested -> {
                    skipRequested = false
                    go(Phase.ZOOM_OUT, now)
                }
                // photo fixée : le temps d'affichage reste bloqué à mi-parcours
                // vidéo en cours : pareil, jusqu'à ce qu'elle se termine (skip) ou s'arrête sur une erreur
                paused || held -> phaseStart = now - min(elapsed, photoHoldMs / 2)
                elapsed >= photoHoldMs -> next(Phase.ZOOM_OUT, photoHoldMs, now)
            }
            Phase.ZOOM_OUT -> if (elapsed >= ZOOM_MS) next(Phase.FADE_OUT, ZOOM_MS, now)
            Phase.FADE_OUT -> if (elapsed >= FADE_MS) {
                next(Phase.WAIT, FADE_MS, now)
                events += Event.PHOTO_DONE
            }
        }
        return events
    }

    fun frame(now: Long): Frame {
        val elapsed = (now - phaseStart).toFloat()
        fun t(duration: Long) = (elapsed / duration).coerceIn(0f, 1f)
        return when (phase) {
            Phase.WAIT -> Frame(0f, 0f, 0f)
            Phase.FADE_IN -> Frame(0f, t(FADE_MS), 0f)
            Phase.ZOOM_IN -> Frame(ease(t(ZOOM_MS)), 1f, 0f)
            Phase.HOLD -> Frame(1f, 1f, t(photoHoldMs))
            Phase.ZOOM_OUT -> Frame(1f - ease(t(ZOOM_MS)), 1f, 1f)
            Phase.FADE_OUT -> Frame(0f, 1f - t(FADE_MS), 0f)
        }
    }

    /** La photo peut-elle sortir de sa vignette maintenant ? */
    private fun canStart(now: Long, elapsed: Long): Boolean {
        val start = syncStart
        return if (start < 0) elapsed >= PAUSE_MS else now >= start && now - start <= latestStart()
    }

    /**
     * Passe à l'étape [p] une fois la précédente finie après [duration]. Synchronisé, l'étape part
     * de la fin exacte de la précédente, pour ne pas prendre de retard d'une image à l'autre.
     */
    private fun next(p: Phase, duration: Long, now: Long) {
        go(p, if (syncStart >= 0) minOf(now, phaseStart + duration) else now)
    }

    private fun go(p: Phase, now: Long) {
        phase = p
        phaseStart = now
    }

    companion object {
        const val FADE_MS = 700L
        const val ZOOM_MS = 1800L
        const val PAUSE_MS = 900L
        const val RETRY_MS = 15_000L
        const val PAUSE_MAX_MS = 60_000L
        const val SYNC_LATE_MS = 1_500L
        const val SYNC_MIN_HOLD_MS = 3_000L

        /** Durée d'un cycle complet (attente, apparition, zoom, affichage, retour) pour [holdMs]. */
        fun cycleMs(holdMs: Long) = PAUSE_MS + 2 * FADE_MS + 2 * ZOOM_MS + holdMs

        /** Accélère puis ralentit en douceur. */
        fun ease(t: Float): Float =
            if (t < 0.5f) 4 * t * t * t else 1 - (-2 * t + 2).pow(3) / 2
    }
}
