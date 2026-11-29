package com.maxime.photodream

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Date
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Le diaporama façon Windows Media Center : des vignettes floutées qui dérivent lentement
 * dans tous les sens, et une photo à la fois qui sort de la mosaïque, grandit jusqu'au plein écran,
 * reste affichée quelques secondes puis retourne à sa place.
 *
 * Avec [simple], c'est un diaporama simple à la place : les photos entières en plein écran,
 * dossier par dossier, une toutes les N secondes, gauche / droite pour reculer ou avancer.
 */
@SuppressLint("ViewConstructor")
class SlideshowView(context: Context, private val simple: Boolean = false) : FrameLayout(context) {

    private val prefs = Prefs(context)
    private val repo = PhotoRepository(context, prefs)
    private val holdMs = prefs.holdSeconds * 1000L
    private val blurLevel = prefs.blurLevel
    private var scope: CoroutineScope? = null

    // --- Mosaïque -------------------------------------------------------------------------

    /**
     * Une vignette flottante : taille, position et direction propres. Elle dérive lentement
     * en tournant un peu au hasard ; les petites (« lointaines ») vont moins vite.
     */
    private class Tile(var x: Float, var y: Float, val scale: Float, val w: Float, val h: Float, var angle: Float, val speed: Float) {
        var turn = 0f
        /** Inclinaison en degrés et vitesse de rotation en degrés par seconde. */
        var rotation = 0f
        var spin = 0f
        var bitmap: Bitmap? = null
        /** Photo dont vient la vignette : c'est elle qu'on agrandit. */
        var photo: RemotePhoto? = null
        var previous: Bitmap? = null
        var shownAt = 0L

        fun show(bmp: Bitmap, now: Long, from: RemotePhoto?) {
            previous = bitmap
            bitmap = bmp
            photo = from
            shownAt = now
        }
    }

    private val tiles = ArrayList<Tile>()
    private val pool = ArrayList<TileImage>()
    private val recentTiles = ArrayDeque<Tile>()
    private var baseH = 0f
    private var gap = 0f
    private var speed = 0f
    private val random = java.util.Random()
    private var lastFrame = 0L

    // --- Photo au premier plan ------------------------------------------------------------

    private val timeline = Timeline(holdMs)
    private var current: LoadedPhoto? = null
    private var currentTile: Tile? = null
    /** Vignette visible dont la photo est en cours de chargement pour être agrandie. */
    private var nextTarget: Tile? = null
    private var next: LoadedPhoto? = null
    private var loadingNext = false
    /** Vrai une fois la liste des photos du NAS lue : avant, rien à charger. */
    private var listed = false

    /** Photos déjà agrandies, pour revenir en arrière avec la flèche gauche. */
    private val history = PhotoHistory()
    /** Position dans l'historique de la photo en cours de chargement ou prête, -1 pour une nouvelle. */
    private var nextIndex = -1
    /** Nouvelle photo déjà chargée mise de côté pendant qu'on revoit les précédentes. */
    private var stashed: LoadedPhoto? = null
    /** Change à chaque chargement lancé : un chargement dépassé ne remplace pas le nouveau. */
    private var loadGen = 0

    // --- Choix d'une photo dans la mosaïque figée (flèche bas) -----------------------------

    /** Mosaïque figée : un cadre jaune se déplace aux flèches, OK agrandit la photo choisie. */
    private var selecting = false
    private var cursor: Tile? = null
    /** Photo choisie, affichée en grand jusqu'au prochain appui. */
    private var viewer: LoadedPhoto? = null
    private var viewerTile: Tile? = null
    private var viewerLoading = false
    private var viewerClosing = false
    private var viewerFrom = 0f
    private var viewerStart = 0L
    private var pickGen = 0
    private var lastKeyAt = 0L
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(255, 204, 0)
    }

    // --- Zoom dans la photo affichée (flèche haut) ---------------------------------------------

    /** Zoom en cours : le diaporama est arrêté, les flèches se déplacent dans la photo. */
    private var zoom: PhotoZoom? = null
    private var zoomPhoto: LoadedPhoto? = null
    /** Ce qu'on dessine : la copie du cache, puis l'original plus net une fois relu. */
    private var zoomBitmap: Bitmap? = null
    private var zoomStartedAt = 0L
    /** Le diaporama simple était déjà en pause avant le zoom : il y reste après. */
    private var zoomWasPaused = false
    private var zoomGen = 0
    private val minimapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /** Vrai pendant le zoom : les flèches servent alors à se déplacer, maintenues ou non. */
    val zoomed get() = zoom != null

    // --- Synchronisation avec les autres appareils ---------------------------------------------

    /**
     * Avec l'option « Synchroniser avec mes autres appareils » : quelle photo à quelle heure, le même
     * calcul sur la télé et sur la tablette. Un créneau = une photo (son cycle complet dans la mosaïque).
     */
    private val schedule: SyncSchedule? = when {
        !prefs.sync -> null
        simple -> SyncSchedule(prefs.simpleSeconds * 1000L, prefs.simpleRandom)
        else -> SyncSchedule(Timeline.cycleMs(holdMs), prefs.mosaicRandom)
    }
    /** Mosaïque synchronisée : créneau de la photo en cours de préparation (ou déjà prête). */
    private var syncSlot = Long.MIN_VALUE
    /** Diaporama simple synchronisé : après gauche / droite, il suit son propre rythme jusque-là. */
    private var syncDetachedUntil = 0L
    /** Vrai tant que le diaporama simple ne suit pas l'heure (pause, gauche / droite). */
    private var syncDetached = false

    // --- Diaporama simple ---------------------------------------------------------------------

    /** Ordre et minuterie du diaporama simple, une fois la liste des photos lue. */
    private var player: PhotoPlayer? = null
    /** Photo affichée, et la précédente pendant le fondu enchaîné. */
    private var simpleShown: LoadedPhoto? = null
    private var simpleFading: LoadedPhoto? = null
    private var simpleFadeStart = 0L
    /** Effet en cours entre [simpleFading] et [simpleShown], et son sens (faux en arrière). */
    private var simpleEffect = Transition.FADE
    private var simpleForward = true
    private val simpleTransition = Transition.of(prefs.simpleTransition)
    /** Photos déjà chargées (l'actuelle et ses voisines, pour naviguer sans attendre). */
    private val simpleCache = HashMap<RemotePhoto, LoadedPhoto>()
    private val simpleLoading = HashSet<RemotePhoto>()
    /** Photos illisibles d'affilée : au-delà du nombre de photos, on abandonne. */
    private var simpleFailures = 0
    /** Photos suivantes trop ressemblantes déjà repoussées pour la photo affichée. */
    private var simpleDeferred = 0

    // --- Vidéos ------------------------------------------------------------------------------

    /** Lecteur posé par-dessus le dessin, à la place de l'image de la vidéo. */
    private val video = VideoLayer(context, this)
    private val videoMuted = prefs.videoMode != Prefs.VIDEOS_SOUND
    private val videoMaxMs = prefs.videoMaxSeconds * 1000
    /** Vidéo à lire d'après l'image dessinée, et sa place à l'écran (recalculées à chaque image). */
    private var videoWanted: LoadedPhoto? = null
    private val videoRect = RectF()
    /** Vidéo déjà lue jusqu'au bout (ou illisible) : elle reste affichée comme une photo. */
    private var videoDone: LoadedPhoto? = null

    /** Musique de fond (« musique.mp3 » d'un dossier réseau), coupée pendant une vidéo avec le son. */
    private val music = BackgroundMusic(context, prefs) { showNotice(it, 8_000) }

    private var status: String? = "Lecture du dossier réseau… (un gros dossier peut prendre un moment)"
    private var notice: String? = null
    private var noticeUntil = 0L
    private var labelSize = 0f
    private var clockText = ""
    private var clockUpdated = 0L

    // --- Dessin ---------------------------------------------------------------------------

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val placeholderPaint = Paint().apply { color = Color.rgb(26, 31, 38) }
    private val dimPaint = Paint().apply { color = Color.BLACK }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    /** Cadre blanc cassé façon tirage photo. */
    private val framePaint = Paint().apply { color = Color.rgb(244, 241, 234) }
    private val scrimPaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val tileRect = RectF()
    private val coverRect = RectF()
    private val fitRect = RectF()
    private val photoRect = RectF()
    private val clipRect = RectF()
    private val srcRect = RectF()
    private val shadowRect = RectF()
    private val frameRect = RectF()
    private val matrix = Matrix()

    /** Sur un écran tactile : appui = pause, et dans le diaporama simple, gauche / droite pour reculer ou avancer. */
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            tap(e.x, e.y)
            return true
        }

        /** Appui long : fige la mosaïque pour choisir une photo du bout du doigt. */
        override fun onLongPress(e: MotionEvent) {
            if (!simple && !selecting && zoom == null) {
                enterSelection()
                tileAt(e.x, e.y)?.let { cursor = it }
            }
        }
    })

    init {
        setBackgroundColor(Color.BLACK)
        setWillNotDraw(false) // la vue dessine elle-même, la vidéo passe par-dessus
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event)

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** Appui à l'écran : dans le diaporama simple, le tiers gauche recule et le tiers droit avance. */
    private fun tap(x: Float, y: Float) {
        lastKeyAt = SystemClock.uptimeMillis()
        if (zoom != null) {
            exitZoom()
            return
        }
        if (selecting) {
            when {
                viewer != null || viewerLoading -> closeViewer()
                else -> tileAt(x, y)?.let {
                    cursor = it
                    openCursor()
                } ?: exitSelection() // appui à côté des vignettes : on reprend le diaporama
            }
            return
        }
        if (simple && x < width / 3f) previous()
        else if (simple && x > width * 2f / 3f) skip()
        else togglePause()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        keepScreenOn = true
        val s = MainScope()
        scope = s
        s.launch { start() }
        music.start(s)
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scope?.cancel()
        scope = null
        video.stop()
        music.stop()
        // la déconnexion SMB fait du réseau : jamais sur le fil principal
        Thread { repo.close() }.start()
    }

    private suspend fun start() {
        // synchronisé : l'heure exacte est demandée pendant la lecture de la liste
        val clock = if (schedule != null) scope?.async { NetTime.sync() } else null
        val count = repo.load(useSaved = true)
        if (count == 0) {
            status = repo.lastError ?: "Aucune photo trouvée"
            return
        }
        status = null
        listed = true
        if (repo.offline) {
            showNotice("NAS injoignable, photos déjà en cache (${repo.lastError})", 10_000)
        }
        if (schedule != null) {
            // au plus quelques secondes : sans réponse, on part sur l'horloge de l'appareil
            val offset = withTimeoutOrNull(CLOCK_WAIT_MS) { clock?.await() }
            prepareSync()
            showNotice(syncNotice(offset), 6_000)
            // l'horloge de l'appareil peut dériver : l'heure exacte est relue de temps en temps
            scope?.launch {
                while (true) {
                    delay(CLOCK_REFRESH_MS)
                    NetTime.sync()
                }
            }
        }
        if (simple) startSimple() else {
            scope?.launch { fillMosaic() }
            requestNext()
        }
        // démarré sur la liste mémorisée : on la remet à jour sans interrompre le diaporama
        if (repo.usedSavedListing) scope?.launch { if (repo.refresh() && schedule != null) prepareSync() }
    }

    /**
     * Calcule à l'avance (hors du fil de l'affichage) l'ordre du tour en cours :
     * sur un gros dossier, il faut un moment.
     */
    private suspend fun prepareSync() {
        val s = schedule ?: return
        val photos = repo.allPhotos
        if (photos.isEmpty()) return
        withContext(Dispatchers.Default) {
            val slot = s.slotAt(NetTime.now())
            s.photoAt(slot, photos)
        }
    }

    /** Ce qu'on annonce au lancement synchronisé, avec l'écart de l'horloge pour s'y retrouver. */
    private fun syncNotice(offset: Long?): String {
        if (offset == null) return "Synchronisé avec tes autres appareils (heure exacte introuvable : horloge de l'appareil)"
        val seconds = String.format(java.util.Locale.FRANCE, "%.1f", kotlin.math.abs(offset) / 1000f)
        return "Synchronisé avec tes autres appareils (horloge de l'appareil " +
            (if (offset >= 0) "en retard" else "en avance") + " de $seconds s, corrigée)"
    }

    /** Le créneau en cours, et l'instant (horloge de l'animation) où il a commencé. */
    private fun syncNow(s: SyncSchedule, now: Long): Pair<Long, Long> {
        val wall = NetTime.now()
        val slot = s.slotAt(wall)
        return slot to now - (wall - s.slotStart(slot))
    }

    /**
     * Mosaïque synchronisée, à chaque image : la photo du créneau qui vient de commencer (ou du
     * suivant) est préparée, et le déroulé attend l'heure exacte pour la faire sortir.
     */
    private fun syncMosaic(now: Long) {
        val s = schedule ?: return
        if (!listed) return
        val (slot, start) = syncNow(s, now)
        // juste après le début d'un créneau, sa photo peut encore partir ; sinon, celle du suivant
        // (en retard, elle part quand même, et reste moins longtemps en plein écran)
        val wanted = if (timeline.phase == Timeline.Phase.WAIT && now - start <= timeline.latestStart()) slot else slot + 1
        timeline.syncStart = start + (wanted - slot) * s.periodMs
        if (wanted != syncSlot) loadSyncSlot(wanted)
    }

    private fun loadSyncSlot(slot: Long) {
        val sc = scope ?: return
        val photo = schedule?.photoAt(slot, repo.allPhotos) ?: return
        syncSlot = slot
        nextIndex = -1
        nextTarget = null
        if (next?.photo == photo) return
        // une photo prévue pour un créneau déjà passé ne sert plus
        next = null
        val gen = ++loadGen
        loadingNext = true
        sc.launch {
            val loaded = repo.loadPhoto(photo, blurLevel)
            if (gen == loadGen) {
                next = loaded
                loadingNext = false
                if (loaded == null && current == null) {
                    showNotice("Impossible de charger la photo : " + (repo.lastError ?: "raison inconnue"), 8_000)
                }
            }
            // la photo d'après est déjà téléchargée, pour être prête à temps elle aussi
            prefetchSlot(slot + 1)
        }
    }

    /** Dernière photo téléchargée à l'avance, pour ne pas la redemander à chaque image. */
    private var prefetched: RemotePhoto? = null

    /** Synchronisé : télécharge dans le cache la photo du créneau [slot], sans l'afficher. */
    private fun prefetchSlot(slot: Long) {
        val sc = scope ?: return
        val photo = schedule?.photoAt(slot, repo.allPhotos) ?: return
        if (photo == prefetched) return
        prefetched = photo
        sc.launch { repo.prefetch(photo) }
    }

    /**
     * Diaporama simple synchronisé : la photo suit l'heure, sauf en pause ou juste après gauche /
     * droite. Renvoie faux quand le diaporama suit son propre rythme.
     */
    private fun syncSimple(f: PhotoPlayer, now: Long): Boolean {
        val s = schedule ?: return false
        if (f.paused || now < syncDetachedUntil) {
            syncDetached = true
            return false
        }
        val photos = repo.allPhotos
        if (photos.isEmpty()) return true
        val (round, pos) = s.position(s.slotAt(NetTime.now()), photos.size)
        val order = s.order(round, photos)
        if (order !== f.photos || pos != f.index) {
            f.jumpTo(order, pos)
            simpleForward = true
            simpleEnsure()
        }
        if (syncDetached) {
            syncDetached = false
            showNotice("De nouveau synchronisé avec tes autres appareils", 3_000)
        }
        return true
    }

    /** La photo qui suivra dans le diaporama simple (synchronisé : celle du créneau suivant). */
    private fun simpleUpcoming(f: PhotoPlayer): RemotePhoto {
        val s = schedule
        if (s == null || syncDetached || f.index < f.photos.size - 1) return f.peekNext()
        // dernière photo du tour : le tour suivant a un autre ordre
        return s.photoAt(s.slotAt(NetTime.now()) + 1, repo.allPhotos) ?: f.peekNext()
    }

    private suspend fun fillMosaic() {
        while (tiles.isEmpty()) delay(50)
        for (tile in tiles.shuffled()) {
            if (tile.bitmap != null) continue
            val img = repo.nextTile(blurLevel) ?: break
            if (tile.bitmap == null) tile.show(img.bitmap, SystemClock.uptimeMillis(), img.photo)
            addToPool(img)
        }
    }

    private fun requestNext() {
        // Un gros dossier peut mettre longtemps à être parcouru : on attend la liste
        // au lieu d'annoncer une erreur.
        if (!listed || loadingNext || next != null) return
        // synchronisé : c'est l'heure qui choisit la photo (voir syncMosaic)
        if (schedule != null) return
        val s = scope ?: return
        // après un retour en arrière, on rejoue la suite avant de montrer de nouvelles photos
        history.replayIndex()?.let { loadFromHistory(it); return }
        stashed?.let {
            stashed = null
            next = it
            nextIndex = -1
            return
        }
        val gen = ++loadGen
        nextIndex = -1
        loadingNext = true
        // De préférence une vignette visible, pas encore montrée : c'est exactement
        // cette photo-là qui grandira.
        // dossier par dossier, la photo suivante vient de la liste et non d'une vignette au hasard
        // en aléatoire, les vidéos (sans vignette tant qu'elles ne sont pas téléchargées) passent aussi
        val wantVideo = prefs.mosaicRandom && random.nextFloat() < repo.videoShare
        val target = if (prefs.mosaicRandom && !wantVideo) candidateTile() else null
        nextTarget = target
        s.launch {
            val photo = (if (wantVideo) repo.nextPhoto(blurLevel, videoOnly = true) else null)
                ?: target?.photo?.let { repo.loadPhoto(it, blurLevel) } ?: run {
                nextTarget = null
                repo.nextPhoto(blurLevel)
            }
            if (gen != loadGen) {
                // la flèche gauche est passée entre-temps : on garde cette photo pour plus tard
                if (photo != null && stashed == null) stashed = photo
                return@launch
            }
            next = photo
            loadingNext = false
            if (photo == null && current == null) {
                showNotice("Impossible de charger les photos : " + (repo.lastError ?: "raison inconnue"), 12_000)
            }
        }
    }

    /** Fixe la photo affichée (ou la prochaine) en plein écran, ou relance le défilement. */
    fun togglePause() {
        player?.let { f ->
            f.togglePause(SystemClock.uptimeMillis())
            showNotice(if (f.paused) "Pause (OK pour reprendre)" else "Reprise du diaporama", 2_500)
            return
        }
        timeline.togglePause(SystemClock.uptimeMillis())
        showNotice(
            if (timeline.paused) "Photo fixée pendant 1 minute (OK pour reprendre avant)" else "Reprise du défilement",
            3_000,
        )
    }

    /**
     * Une touche de la télécommande. Renvoie faux si elle ne sert pas ici (l'économiseur se ferme alors).
     * Flèche bas fige la mosaïque pour choisir une photo ; Retour la remet en mouvement.
     */
    fun handleKey(code: Int): Boolean {
        lastKeyAt = SystemClock.uptimeMillis()
        if (zoom != null) return zoomKey(code)
        if (selecting) {
            val viewing = viewer != null || viewerLoading
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (viewing) closeViewer() else moveCursor(-1, 0)
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (viewing) closeViewer() else moveCursor(1, 0)
                KeyEvent.KEYCODE_DPAD_UP -> if (!viewing) moveCursor(0, -1) else if (!startZoom()) closeViewer()
                KeyEvent.KEYCODE_DPAD_DOWN -> if (viewing) closeViewer() else moveCursor(0, 1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                    if (viewing) closeViewer() else openCursor()
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                    if (viewing) closeViewer() else exitSelection()
                else -> return false
            }
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> togglePause()
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> skip()
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> previous()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (simple) return false else enterSelection()
            KeyEvent.KEYCODE_DPAD_UP -> if (!startZoom()) {
                showNotice("Flèche haut zoome dans une photo affichée en grand", 3_000)
            }
            else -> return false
        }
        return true
    }

    /** Pendant le zoom : flèches = se déplacer, OK = zoomer plus, Retour = dézoomer puis reprendre. */
    private fun zoomKey(code: Int): Boolean {
        val z = zoom ?: return false
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> z.pan(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> z.pan(1, 0)
            KeyEvent.KEYCODE_DPAD_UP -> z.pan(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> z.pan(0, 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                if (!z.zoomIn()) showNotice("Zoom maximum · Retour pour dézoomer", 2_500)
            KeyEvent.KEYCODE_BACK -> if (!z.zoomOut()) exitZoom()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> exitZoom()
            else -> return false
        }
        return true
    }

    /** La photo affichée en grand en ce moment, s'il y en a une. */
    private fun zoomTarget(now: Long): LoadedPhoto? = when {
        simple -> simpleShown
        selecting -> viewer?.takeIf { !viewerClosing && viewerZoom(now) >= 0.999f }
        else -> current?.takeIf { fgZoom >= 0.999f && fgAlpha >= 1f }
    }

    /** Zoome ×2 au centre de la photo affichée et arrête le diaporama. Faux s'il n'y a rien à zoomer. */
    private fun startZoom(): Boolean {
        val now = SystemClock.uptimeMillis()
        // pas de zoom dans une vidéo
        val target = zoomTarget(now)?.takeIf { it.video == null } ?: return false
        val bmp = target.full
        // on part de la taille à laquelle la photo était dessinée (avec sa marge dans la mosaïque)
        val start = if (simple) 1f else 0.95f
        zoom = PhotoZoom(start).also { it.setSizes(width.toFloat(), height.toFloat(), bmp.width.toFloat(), bmp.height.toFloat()) }
        zoomPhoto = target
        zoomBitmap = bmp
        zoomStartedAt = now
        player?.let { f ->
            zoomWasPaused = f.paused
            if (!f.paused) f.togglePause(now)
        }
        showNotice("Flèches : se déplacer · OK : zoomer plus · Retour : dézoomer", 6_000)
        // l'original, plus net que la copie réduite à la taille de l'écran
        val photo = target.photo ?: return true
        val gen = ++zoomGen
        scope?.launch {
            val sharp = repo.loadOriginal(photo) ?: return@launch
            val ratio = sharp.width.toFloat() / sharp.height / (bmp.width.toFloat() / bmp.height)
            if (gen == zoomGen && zoom != null && ratio in 0.98f..1.02f && sharp.width > bmp.width) zoomBitmap = sharp
        }
        return true
    }

    /** Fin du zoom : le diaporama reprend là où il s'était arrêté. */
    private fun exitZoom() {
        if (zoom == null) return
        val now = SystemClock.uptimeMillis()
        zoom = null
        zoomPhoto = null
        zoomBitmap = null
        zoomGen++
        timeline.shift(now - zoomStartedAt)
        player?.let { f -> if (!zoomWasPaused && f.paused) f.togglePause(now) }
        showNotice("Reprise du diaporama", 2_500)
    }

    private fun enterSelection() {
        if (!listed || tiles.isEmpty() || selecting) return
        val now = SystemClock.uptimeMillis()
        selecting = true
        lastKeyAt = now
        // la photo déjà agrandie reste affichée : on la garde, Retour ou OK la renvoie dans la mosaïque
        val shown = current
        val shownTile = currentTile
        if (shown != null && shownTile != null && fgZoom > 0f) {
            viewer = shown
            viewerTile = shownTile
            viewerFrom = fgZoom
            viewerStart = now
            viewerClosing = false
        }
        current = null
        currentTile = null
        cursor = shownTile ?: selectable().minByOrNull { t ->
            val dx = t.x + t.w / 2 - width / 2f
            val dy = t.y + t.h / 2 - height / 2f
            dx * dx + dy * dy
        }
        showNotice("Flèches : choisir une photo · OK : l'agrandir · Retour : reprendre", 6_000)
    }

    private fun exitSelection() {
        selecting = false
        pickGen++
        viewer = null
        viewerTile = null
        viewerLoading = false
        cursor = null
        timeline.reset(SystemClock.uptimeMillis())
        showNotice("Reprise du défilement", 2_500)
    }

    /** Les vignettes qu'on peut choisir : avec une photo, et dont le centre est à l'écran. */
    private fun selectable() = tiles.filter { t ->
        val cx = t.x + t.w / 2
        val cy = t.y + t.h / 2
        t.photo != null && t.bitmap != null && cx in 0f..width.toFloat() && cy in 0f..height.toFloat()
    }

    private fun moveCursor(dx: Int, dy: Int) {
        val from = cursor
        val fromX = from?.let { it.x + it.w / 2 } ?: (width / 2f)
        val fromY = from?.let { it.y + it.h / 2 } ?: (height / 2f)
        val candidates = selectable().filter { it !== from }
        val i = Neighbors.pick(fromX, fromY, candidates.map { (it.x + it.w / 2) to (it.y + it.h / 2) }, dx, dy)
        if (i != null) cursor = candidates[i]
    }

    /** La vignette sous le doigt (celle du dessus si elles se chevauchent). */
    private fun tileAt(x: Float, y: Float): Tile? =
        selectable().lastOrNull { x >= it.x && x <= it.x + it.w && y >= it.y && y <= it.y + it.h }

    private fun openCursor() {
        val tile = cursor ?: return
        val photo = tile.photo ?: return
        val s = scope ?: return
        val gen = ++pickGen
        viewerLoading = true
        showNotice("Chargement de la photo…", 20_000)
        s.launch {
            val loaded = repo.loadPhoto(photo, blurLevel)
            if (gen != pickGen || !selecting) return@launch
            viewerLoading = false
            if (loaded == null) {
                showNotice("Impossible de charger cette photo : " + (repo.lastError ?: "raison inconnue"), 5_000)
                return@launch
            }
            notice = null
            viewer = loaded
            videoDone = null
            viewerTile = tile
            viewerFrom = 0f
            viewerStart = SystemClock.uptimeMillis()
            viewerClosing = false
        }
    }

    private fun closeViewer() {
        if (viewerLoading) {
            pickGen++
            viewerLoading = false
            notice = null
            return
        }
        if (viewer == null || viewerClosing) return
        val now = SystemClock.uptimeMillis()
        viewerFrom = viewerZoom(now)
        viewerStart = now
        viewerClosing = true
    }

    /** Agrandissement de la photo choisie : de [viewerFrom] au plein écran, ou retour à sa vignette. */
    private fun viewerZoom(now: Long): Float {
        val t = ((now - viewerStart) / VIEWER_ZOOM_MS.toFloat()).coerceIn(0f, 1f)
        if (!viewerClosing) return viewerFrom + (1f - viewerFrom) * Timeline.ease(t)
        if (t >= 1f) {
            viewer = null
            viewerTile = null
            viewerClosing = false
            return 0f
        }
        return viewerFrom * (1f - Timeline.ease(t))
    }

    /** Passe tout de suite à la photo suivante. */
    fun skip() {
        val f = player ?: return timeline.skip()
        leaveSync()
        simpleForward = true
        f.next()
        simpleEnsure()
    }

    /** Revient à la photo précédente ; chaque appui remonte d'une photo de plus. */
    fun previous() {
        player?.let { f ->
            leaveSync()
            simpleForward = false
            f.previous()
            simpleEnsure()
            return
        }
        if (!listed) return
        if (schedule != null) {
            showNotice("Pas de retour en arrière quand la mosaïque est synchronisée", 3_000)
            return
        }
        val pending = nextIndex.takeIf { it >= 0 && (next != null || loadingNext) }
        // sans photo à l'écran, la « précédente » est celle qui vient de repartir
        val base = pending ?: if (current != null) history.shown else history.shown + 1
        val target = base - 1
        if (target < 0 || target >= history.size) {
            showNotice("Pas de photo plus ancienne", 2_500)
            return
        }
        // une nouvelle photo déjà prête n'est pas perdue : elle passera après
        if (next != null && nextIndex < 0 && stashed == null) stashed = next
        next = null
        loadFromHistory(target)
        timeline.skip()
    }

    /** Diaporama simple synchronisé : gauche / droite le laisse libre un moment, puis il rejoint les autres. */
    private fun leaveSync() {
        if (schedule == null) return
        syncDetachedUntil = SystemClock.uptimeMillis() + SYNC_REJOIN_MS
        syncDetached = true
    }

    private fun loadFromHistory(index: Int) {
        val s = scope ?: return
        val gen = ++loadGen
        val photo = history[index]
        nextIndex = index
        nextTarget = null
        loadingNext = true
        s.launch {
            val loaded = repo.loadPhoto(photo, blurLevel)
            if (gen != loadGen) return@launch
            next = loaded
            loadingNext = false
            if (loaded == null) {
                nextIndex = -1
                showNotice("Impossible de recharger cette photo : " + (repo.lastError ?: "raison inconnue"), 5_000)
            }
        }
    }

    /** Démarre le diaporama simple, là où le précédent s'était arrêté. */
    private fun startSimple() {
        schedule?.let { s ->
            val photos = repo.allPhotos
            if (photos.isEmpty()) return
            val (round, pos) = s.position(s.slotAt(NetTime.now()), photos.size)
            player = PhotoPlayer(s.order(round, photos), pos, prefs.simpleSeconds * 1000L)
            simpleEnsure()
            return
        }
        val random = prefs.simpleRandom
        val list = if (random) repo.randomOrderPhotos() else repo.orderedPhotos()
        if (list.isEmpty()) return
        val last = prefs.simpleLast
        val start = list.indexOfFirst { it.path == last }.coerceAtLeast(0)
        // en aléatoire, chaque tour tire un nouvel ordre, mémorisé pour les lancements suivants
        val reshuffle: ((List<RemotePhoto>) -> List<RemotePhoto>)? = if (random) {
            { old -> RandomOrder.reshuffle(old).also { repo.saveRandomOrder(it) } }
        } else {
            null
        }
        player = PhotoPlayer(list, start, prefs.simpleSeconds * 1000L, reshuffle)
        if (start > 0) showNotice("Reprise à la photo ${start + 1} sur ${list.size}", 4_000)
        simpleEnsure()
    }

    /** Affiche la photo voulue si elle est prête, sinon la charge ; prépare aussi ses voisines. */
    private fun simpleEnsure() {
        val f = player ?: return
        val wanted = f.current
        if (simpleShown?.photo != wanted) {
            simpleCache[wanted]?.let { simpleDisplay(it) } ?: simpleLoad(wanted)
        }
        val upcoming = simpleUpcoming(f)
        if (simpleShown?.photo == wanted) {
            simpleLoad(upcoming)
            simpleLoad(f.peekPrevious())
            // synchronisé : celle d'après est déjà téléchargée, pour être prête à temps
            schedule?.let { s -> if (!syncDetached) prefetchSlot(s.slotAt(NetTime.now()) + 2) }
        }
        // on ne garde en mémoire que la photo affichée et ses deux voisines
        val keep = setOf(wanted, upcoming, f.peekPrevious())
        simpleCache.keys.retainAll(keep)
    }

    private fun simpleDisplay(photo: LoadedPhoto) {
        // on retient la position pour reprendre au même endroit la prochaine fois
        photo.photo?.let { prefs.simpleLast = it.path }
        val now = SystemClock.uptimeMillis()
        simpleFading = simpleShown
        simpleShown = photo
        videoDone = null
        simpleFadeStart = now
        simpleEffect = simpleTransition.resolve(simpleEffect)
        simpleFailures = 0
        simpleDeferred = 0
        player?.shown(now)
    }

    private fun simpleLoad(photo: RemotePhoto) {
        val s = scope ?: return
        if (photo in simpleCache || !simpleLoading.add(photo)) return
        s.launch {
            val loaded = repo.loadFull(photo)
            simpleLoading.remove(photo)
            val f = player ?: return@launch
            if (loaded != null && schedule == null && photo == f.peekNext() && photo != f.current && prefs.simpleRandom &&
                simpleDeferred < MAX_SIMPLE_DEFERRED && Variety.tooClose(simpleShown?.print, loaded.print)
            ) {
                // en aléatoire, la suivante ressemble trop à celle affichée : elle passe plus loin
                if (f.deferNext()) simpleDeferred++ else simpleCache[photo] = loaded
            } else if (loaded != null) {
                simpleCache[photo] = loaded
            } else if (photo == f.current) {
                // synchronisé : la photo précédente reste jusqu'au créneau suivant
                if (schedule != null && !syncDetached) return@launch
                // photo illisible : on passe à la suivante, sans boucler sans fin
                if (++simpleFailures >= f.photos.size) {
                    status = "Impossible de charger les photos : " + (repo.lastError ?: "raison inconnue")
                    return@launch
                }
                f.next()
            }
            simpleEnsure()
        }
    }

    private fun showNotice(text: String, durationMs: Long) {
        notice = text
        noticeUntil = SystemClock.uptimeMillis() + durationMs
    }

    /** Grande vignette bien visible vers le centre, dont la photo n'a pas encore été montrée. */
    private fun candidateTile(): Tile? {
        fun central(t: Tile) = t.x >= width * 0.15f && t.x + t.w <= width * 0.85f &&
            t.y >= height * 0.12f && t.y + t.h <= height * 0.88f
        return tiles.filter { t ->
            val photo = t.photo
            t !== currentTile && t !in recentTiles && photo != null && central(t) && !repo.isSeen(photo)
        }.sortedByDescending { it.scale }.take(4).randomOrNull()
    }

    private fun fullyVisible(t: Tile) = t.x >= 0 && t.x + t.w <= width && t.y >= 0 && t.y + t.h <= height

    /** Après chaque photo, une vignette reçoit une photo pas encore vue : la mosaïque se renouvelle. */
    private fun refreshOneTile() {
        val s = scope ?: return
        s.launch {
            val img = repo.nextTile(blurLevel) ?: return@launch
            addToPool(img)
            val choice = tiles.filter { it !== currentTile && it !== nextTarget && it.bitmap != null }
                .randomOrNull() ?: return@launch
            choice.show(img.bitmap, SystemClock.uptimeMillis(), img.photo)
        }
    }

    private fun addToPool(img: TileImage) {
        pool += img
        while (pool.size > MAX_POOL) pool.removeAt(0)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        val short = min(w, h).toFloat()
        // le réglage « rangées » règle la taille moyenne des vignettes
        baseH = if (h > w) w * 1.7f / prefs.rows.coerceIn(2, 6) else h * 1.08f / prefs.rows.coerceIn(2, 6)
        gap = short * 0.014f
        speed = short / 1080f * 16f // pixels par seconde

        // grille « secouée » : couvre l'écran avec des espaces irréguliers
        val oldBitmaps = tiles.mapNotNull { t -> t.bitmap?.let { it to t.photo } }
        tiles.clear()
        val cellW = baseH * Images.TILE_ASPECT * 1.05f
        val cellH = baseH * 1.05f
        var y = -cellH / 2
        while (y < h + cellH / 2) {
            var x = -cellW / 2
            while (x < w + cellW / 2) {
                val scale = 0.55f + random.nextFloat() * 0.6f
                tiles += Tile(
                    x + (random.nextFloat() - 0.5f) * cellW * 0.6f,
                    y + (random.nextFloat() - 0.5f) * cellH * 0.6f,
                    scale, baseH * scale * Images.TILE_ASPECT, baseH * scale,
                    random.nextFloat() * 2 * Math.PI.toFloat(), speed * (0.5f + scale),
                ).apply {
                    rotation = (random.nextFloat() - 0.5f) * 36f
                    spin = (random.nextFloat() - 0.5f) * 7f
                }
                x += cellW
            }
            y += cellH
        }
        tiles.sortBy { it.scale } // les petites derrière
        oldBitmaps.forEachIndexed { i, (bmp, photo) ->
            if (i < tiles.size) {
                tiles[i].bitmap = bmp
                tiles[i].photo = photo
            }
        }
        nextTarget = null
        recentTiles.clear()
        if (current != null) currentTile = tiles.last()
        textPaint.textSize = short * 0.035f
        labelSize = short * 0.026f
    }

    private fun move(dt: Long, now: Long) {
        val sec = dt / 1000f
        val onScreen = tiles.mapNotNullTo(HashSet()) { it.bitmap }
        for (t in tiles) {
            // la direction change doucement, sans à-coups
            t.turn = (t.turn + (random.nextFloat() - 0.5f) * 0.6f * sec).coerceIn(-0.25f, 0.25f)
            t.angle += t.turn * sec
            // rotation douce qui change de sens de temps en temps, et reste dans ±25°
            t.spin = (t.spin + (random.nextFloat() - 0.5f) * 4.6f * sec).coerceIn(-5.7f, 5.7f)
            if (kotlin.math.abs(t.rotation) > 25f) t.spin = -kotlin.math.sign(t.rotation) * kotlin.math.abs(t.spin)
            t.rotation += t.spin * sec * (if (t === currentTile) 0.15f else 1f)
            // la vignette choisie ralentit beaucoup pour rester sous la photo agrandie
            val v = if (t === currentTile) t.speed * 0.15f else t.speed
            t.x += kotlin.math.cos(t.angle) * v * sec
            t.y += kotlin.math.sin(t.angle) * v * sec
            var wrapped = false
            if (t.x > width + gap) { t.x = -t.w - gap; wrapped = true }
            else if (t.x + t.w < -gap) { t.x = width + gap; wrapped = true }
            if (t.y > height + gap) { t.y = -t.h - gap; wrapped = true }
            else if (t.y + t.h < -gap) { t.y = height + gap; wrapped = true }
            // sortie d'un côté, retour de l'autre : on lui donne une autre photo
            if (wrapped && t !== currentTile && t !== nextTarget && t.bitmap != null) {
                val candidates = pool.filter { it.bitmap !in onScreen }
                if (candidates.isNotEmpty()) {
                    val img = candidates[random.nextInt(candidates.size)]
                    t.show(img.bitmap, now, img.photo)
                    t.previous = null
                    onScreen += img.bitmap
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0L else (now - lastFrame).coerceAtMost(100)
        lastFrame = now
        canvas.drawColor(Color.BLACK)
        videoWanted = null

        val z = zoom
        // sans appui pendant un moment, le zoom s'arrête et le diaporama reprend
        if (z != null && now - lastKeyAt > ZOOM_IDLE_MS) exitZoom()
        val f = player
        if (z != null && zoom != null) {
            drawZoom(canvas, z, dt)
        } else if (simple) {
            if (f != null) {
                if (!syncSimple(f, now)) {
                    // une vidéo reste à l'écran jusqu'à sa fin
                    f.held = simpleShown?.let { it.video != null && it !== videoDone && it.photo == f.current } == true
                    if (f.update(now)) {
                        simpleForward = true
                        simpleEnsure()
                    }
                }
                drawSimple(canvas, f, now)
            }
        } else if (tiles.isNotEmpty() && selecting) {
            // mosaïque figée : rien ne bouge, le cadre jaune montre la vignette choisie
            if (now - lastKeyAt > SELECT_IDLE_MS) exitSelection()
            drawMosaic(canvas, now)
            val zoom = if (viewer != null) viewerZoom(now) else 0f
            dimPaint.alpha = (255 * (0.1f + 0.65f * zoom)).toInt()
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            if (zoom < 1f) drawCursor(canvas, now, 1f - zoom)
            fgZoom = zoom
            fgAlpha = 1f
            fgKenBurns = 0f
            drawPhoto(canvas, viewer, viewerTile)
        } else if (tiles.isNotEmpty()) {
            move(dt, now)
            // synchronisé, une vidéo s'arrête avec le créneau, pour rester en phase avec les autres
            timeline.held = schedule == null && current?.let { it.video != null && it !== videoDone } == true
            syncMosaic(now)
            updatePhase(now)
            val zoom = drawPhotoParams(now)
            drawMosaic(canvas, now)
            dimPaint.alpha = (255 * (0.35f + 0.4f * zoom)).toInt()
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            drawPhoto(canvas, current, currentTile)
        }
        syncVideo()
        postInvalidateOnAnimation()
    }

    /** Après les enfants (la vidéo) : la légende de la vidéo et les textes passent par-dessus. */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val now = SystemClock.uptimeMillis()
        if (zoom == null) {
            val f = player
            if (simple && f != null) drawSimpleText(canvas, f, now)
            else videoWanted?.let { drawPhotoLabel(canvas, it.label, videoRect, 1f) }
        }
        drawOverlays(canvas, now)
    }

    /** Lance, arrête ou met en pause la vidéo selon ce qui vient d'être dessiné. */
    private fun syncVideo() {
        val want = videoWanted
        if (want == null) {
            if (video.playing != null) video.stop()
            music.setSilenced(false)
            return
        }
        if (video.playing !== want) video.start(want, videoRect, videoMuted, videoMaxMs, ::videoEnded)
        video.setPaused(if (simple) player?.paused == true else !selecting && timeline.paused)
        video.tick()
        // une vidéo avec le son couvre la musique : elle se tait jusqu'à la fin de la vidéo
        music.setSilenced(!videoMuted && video.playing != null)
    }

    /** Vidéo terminée : on passe à la suite ; illisible : elle reste le temps d'une photo. */
    private fun videoEnded(photo: LoadedPhoto, error: Boolean) {
        videoDone = photo
        if (error) {
            showNotice("Vidéo illisible sur cet appareil" + (photo.photo?.let { " : " + it.path.substringAfterLast('\\') } ?: ""), 5_000)
            return
        }
        when {
            // synchronisé, la photo suivante attend son heure
            simple -> if (simpleShown === photo && (schedule == null || syncDetached)) skip()
            selecting -> if (viewer === photo) closeViewer()
            current === photo -> timeline.skip()
        }
    }

    private fun updatePhase(now: Long) {
        for (event in timeline.update(now, nextReady = next != null, loading = loadingNext || !listed)) {
            when (event) {
                Timeline.Event.START_PHOTO -> {
                    val ready = next ?: continue
                    val photo = ready.photo
                    // la vignette qui montre déjà cette photo, si elle est bien visible
                    val shown = nextTarget?.takeIf { it.photo == photo && fullyVisible(it) }
                        ?: tiles.firstOrNull { photo != null && it.photo == photo && fullyVisible(it) }
                    val tile = shown ?: pickTile().also {
                        // aucune vignette ne la montre : on la pose sur une vignette avant d'agrandir
                        it.show(ready.tile, now, photo)
                        if (photo != null) addToPool(TileImage(ready.tile, photo))
                    }
                    if (shown != null) {
                        recentTiles.addLast(shown)
                        while (recentTiles.size > 4) recentTiles.removeFirst()
                    }
                    current = ready
                    videoDone = null
                    currentTile = tile
                    if (photo != null) history.show(photo, nextIndex)
                    nextIndex = -1
                    nextTarget = null
                    next = null
                    requestNext() // on prépare déjà la suivante pendant l'affichage
                    refreshOneTile()
                }
                Timeline.Event.PHOTO_DONE -> {
                    current = null
                    currentTile = null
                }
                Timeline.Event.RETRY_LOAD -> requestNext()
                Timeline.Event.AUTO_RESUMED -> showNotice("Reprise du défilement", 2_500)
            }
        }
    }

    /** Choisit une vignette plutôt grande, vers le centre de l'écran. */
    private fun pickTile(): Tile {
        fun inCenter(t: Tile) = t.x >= width * 0.12f && t.x + t.w <= width * 0.88f &&
            t.y >= height * 0.1f && t.y + t.h <= height * 0.9f
        val choice = tiles.filter { inCenter(it) && it.scale > 0.8f && it !in recentTiles }
            .ifEmpty { tiles.filter { inCenter(it) } }
            .ifEmpty { tiles.filter { it.x >= 0 && it.x + it.w <= width && it.y >= 0 && it.y + it.h <= height } }
            .ifEmpty { tiles }
            .random()
        recentTiles.addLast(choice)
        while (recentTiles.size > 4) recentTiles.removeFirst()
        return choice
    }

    private fun drawMosaic(canvas: Canvas, now: Long) {
        for (t in tiles) {
            if (t.x > width + t.w * 0.3f || t.x + t.w * 1.3f < 0 ||
                t.y > height + t.h * 0.3f || t.y + t.h * 1.3f < 0
            ) continue
            tileRect.set(t.x, t.y, t.x + t.w, t.y + t.h)
            canvas.save()
            canvas.rotate(t.rotation, tileRect.centerX(), tileRect.centerY())
            val bmp = t.bitmap
            val fade = ((now - t.shownAt) / TILE_FADE_MS.toFloat()).coerceIn(0f, 1f)
            if (fade >= 1f) t.previous = null
            val prev = t.previous
            // les vignettes « lointaines » sont un peu plus sombres : impression de profondeur
            val depth = 0.55f + 0.45f * (t.scale - 0.55f) / 0.6f
            if (bmp == null || fade < 1f) {
                if (prev != null) {
                    bitmapPaint.alpha = (255 * depth).toInt()
                    canvas.drawBitmap(prev, null, tileRect, bitmapPaint)
                } else if (bmp == null) {
                    canvas.drawRect(tileRect, placeholderPaint)
                }
            }
            if (bmp != null) {
                val b = t.h * 0.02f
                framePaint.alpha = (230 * fade * depth).toInt()
                frameRect.set(tileRect.left - b, tileRect.top - b, tileRect.right + b, tileRect.bottom + b)
                canvas.drawRect(frameRect, framePaint)
                bitmapPaint.alpha = (255 * fade * depth).toInt()
                canvas.drawBitmap(bmp, null, tileRect, bitmapPaint)
            }
            canvas.restore()
        }
        bitmapPaint.alpha = 255
    }

    // Paramètres de la photo au premier plan, calculés une fois par image.
    private var fgZoom = 0f
    private var fgAlpha = 0f
    private var fgKenBurns = 0f

    private fun drawPhotoParams(now: Long): Float {
        val frame = timeline.frame(now)
        fgZoom = frame.zoom
        fgAlpha = frame.alpha
        fgKenBurns = frame.kenBurns
        return fgZoom
    }

    /** La vignette choisie, bien visible au-dessus du voile sombre, avec un cadre jaune qui pulse. */
    private fun drawCursor(canvas: Canvas, now: Long, alpha: Float) {
        val t = cursor ?: return
        val bmp = t.bitmap ?: return
        val k = 1.08f
        centered(tileRect, t.x + t.w / 2, t.y + t.h / 2, t.w * k, t.h * k)
        canvas.save()
        canvas.rotate(t.rotation, tileRect.centerX(), tileRect.centerY())
        val b = tileRect.height() * 0.02f
        frameRect.set(tileRect.left - b, tileRect.top - b, tileRect.right + b, tileRect.bottom + b)
        framePaint.alpha = (255 * alpha).toInt()
        canvas.drawRect(frameRect, framePaint)
        bitmapPaint.alpha = (255 * alpha).toInt()
        canvas.drawBitmap(bmp, null, tileRect, bitmapPaint)
        bitmapPaint.alpha = 255
        val pulse = 0.7f + 0.3f * kotlin.math.sin(now / 250.0).toFloat()
        val stroke = tileRect.height() * 0.045f
        cursorPaint.strokeWidth = stroke
        cursorPaint.alpha = (255 * pulse * alpha).toInt()
        frameRect.inset(-stroke / 2, -stroke / 2)
        canvas.drawRect(frameRect, cursorPaint)
        canvas.restore()
    }

    private fun drawPhoto(canvas: Canvas, photo: LoadedPhoto?, tile: Tile?) {
        photo ?: return
        tile ?: return
        if (fgAlpha <= 0f) return
        val bmp = photo.full
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()

        val tileW = tile.w
        val tileH = tile.h
        tileRect.set(tile.x, tile.y, tile.x + tileW, tile.y + tileH)

        // Départ : la photo recadrée exactement sur sa vignette. Arrivée : la photo entière en plein écran.
        val cover = max(tileW / bw, tileH / bh)
        centered(coverRect, tileRect.centerX(), tileRect.centerY(), bw * cover, bh * cover)
        val fit = min(width / bw, height / bh) * 0.95f // marge pour le cadre blanc
        centered(fitRect, width / 2f, height / 2f, bw * fit, bh * fit)

        lerp(photoRect, coverRect, fitRect, fgZoom)
        lerp(clipRect, tileRect, fitRect, fgZoom)

        // Léger zoom lent (effet « Ken Burns ») pendant l'affichage plein écran.
        val isVideo = photo.video != null
        val k = if (isVideo) 1f else 1f + 0.06f * fgKenBurns * fgZoom
        centered(photoRect, clipRect.centerX(), clipRect.centerY(), photoRect.width() * k, photoRect.height() * k)

        // La photo garde l'inclinaison de sa vignette et se redresse en grandissant.
        canvas.save()
        canvas.rotate(tile.rotation * (1f - fgZoom), clipRect.centerX(), clipRect.centerY())

        // Ombre portée
        val shadowBase = 40f * fgAlpha * (0.4f + 0.6f * fgZoom)
        for (i in 1..4) {
            val o = gap * 0.35f * i
            shadowRect.set(clipRect.left - o, clipRect.top - o * 0.6f, clipRect.right + o, clipRect.bottom + o * 1.4f)
            shadowPaint.alpha = shadowBase.toInt()
            canvas.drawRect(shadowRect, shadowPaint)
        }

        // Cadre blanc proportionnel à la taille de la photo
        val fb = max(2f, min(clipRect.width(), clipRect.height()) * 0.02f)
        framePaint.alpha = (255 * fgAlpha).toInt()
        frameRect.set(clipRect.left - fb, clipRect.top - fb, clipRect.right + fb, clipRect.bottom + fb)
        canvas.drawRect(frameRect, framePaint)

        canvas.save()
        canvas.clipRect(clipRect)
        srcRect.set(0f, 0f, bw, bh)
        matrix.setRectToRect(srcRect, photoRect, Matrix.ScaleToFit.FILL)
        bitmapPaint.alpha = (255 * fgAlpha).toInt()
        canvas.drawBitmap(bmp, matrix, bitmapPaint)
        bitmapPaint.alpha = 255
        canvas.restore()

        // en plein écran, la vidéo se lit par-dessus l'image : sa légende est dessinée après elle
        val playVideo = isVideo && photo !== videoDone && fgZoom >= 0.999f && fgAlpha >= 1f
        if (playVideo) {
            videoWanted = photo
            videoRect.set(clipRect)
        }
        if (!playVideo && fgZoom > 0f) drawPhotoLabel(canvas, photo.label, clipRect, fgZoom.pow(3))
        canvas.restore()
    }

    /** Nom du dossier (ou lieu et date) en bas de la photo, sur un léger dégradé sombre pour rester lisible. */
    private fun drawPhotoLabel(canvas: Canvas, label: String, clipRect: RectF, alpha: Float) {
        if (prefs.showFolder && label.isNotEmpty()) {
            val size = labelSize
            val normal = textPaint.textSize
            textPaint.textSize = size
            // trop longue pour la largeur de la photo : sur deux lignes
            val lines = TextWrap.wrap(label, clipRect.width() - size * 1.8f, textPaint::measureText)
            val lineH = size * 1.3f
            val scrimH = min(clipRect.height() * 0.45f, size * 6f + lineH * (lines.size - 1))
            scrimPaint.shader = LinearGradient(
                0f, clipRect.bottom - scrimH, 0f, clipRect.bottom,
                Color.TRANSPARENT, Color.argb(150, 0, 0, 0), Shader.TileMode.CLAMP,
            )
            scrimPaint.alpha = (255 * alpha).toInt()
            canvas.drawRect(clipRect.left, clipRect.bottom - scrimH, clipRect.right, clipRect.bottom, scrimPaint)
            lines.forEachIndexed { i, line ->
                val y = clipRect.bottom - size * 0.8f - lineH * (lines.size - 1 - i)
                drawText(canvas, line, clipRect.left + size * 0.9f, y, alpha, Paint.Align.LEFT)
            }
            textPaint.textSize = normal
        }
    }

    /** Diaporama simple : la photo entière en plein écran, en fondu enchaîné avec la précédente. */
    private fun drawSimple(canvas: Canvas, f: PhotoPlayer, now: Long) {
        val shown = simpleShown
        val fade = ((now - simpleFadeStart) / simpleEffect.durationMs.toFloat()).coerceIn(0f, 1f)
        if (fade >= 1f) simpleFading = null
        val (oldLayer, newLayer) = simpleEffect.frame(fade, simpleForward)
        simpleFading?.let { drawFitted(canvas, it.full, oldLayer) }
        if (shown == null) {
            if (status == null) drawText(canvas, "Chargement…", width / 2f, height / 2f, 0.8f, Paint.Align.CENTER)
            return
        }
        drawFitted(canvas, shown.full, if (simpleFading == null) Layer() else newLayer)
        // une fois l'effet de passage fini, la vidéo se lit exactement à la place de son image
        if (simpleFading == null && shown.video != null && shown !== videoDone && shown.photo == f.current) {
            videoWanted = shown
            videoRect.set(photoRect)
        }
    }

    /** Légende et position dans la liste du diaporama simple, dessinées par-dessus une vidéo. */
    private fun drawSimpleText(canvas: Canvas, f: PhotoPlayer, now: Long) {
        val shown = simpleShown ?: return
        val fade = if (simpleFading == null) 1f else ((now - simpleFadeStart) / simpleEffect.durationMs.toFloat()).coerceIn(0f, 1f)
        // légende (lieu et date, ou dossier et nom) et position dans la liste
        val size = labelSize
        val normal = textPaint.textSize
        textPaint.textSize = size
        val bottom = height - size * 1.2f
        val position = if (f.paused) "Pause · ${f.index + 1} / ${f.photos.size}" else "${f.index + 1} / ${f.photos.size}"
        if (prefs.showFolder && shown.label.isNotEmpty()) {
            // la légende s'arrête avant le numéro de la photo, quitte à passer sur deux lignes
            val maxW = width - size * 2.4f - textPaint.measureText(position) - size * 1.5f
            val lines = TextWrap.wrap(shown.label, maxW, textPaint::measureText)
            lines.forEachIndexed { i, line ->
                drawText(canvas, line, size * 1.2f, bottom - size * 1.3f * (lines.size - 1 - i), 0.9f * fade, Paint.Align.LEFT)
            }
        }
        drawText(canvas, position, width - size * 1.2f, bottom, 0.8f, Paint.Align.RIGHT)
        textPaint.textSize = normal
    }

    /** La photo zoomée, et en bas à droite un plan de la photo avec la partie visible en jaune. */
    private fun drawZoom(canvas: Canvas, z: PhotoZoom, dt: Long) {
        val bmp = zoomBitmap ?: return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        z.setSizes(width.toFloat(), height.toFloat(), bw, bh)
        z.step(dt)
        val k = min(width / bw, height / bh) * z.shownScale
        matrix.setScale(k, k)
        matrix.postTranslate(width / 2f - z.shownX * bw * k, height / 2f - z.shownY * bh * k)
        canvas.drawBitmap(bmp, matrix, bitmapPaint)

        // plan de la photo entière, d'après la copie réduite (plus légère à dessiner)
        val small = zoomPhoto?.full ?: bmp
        val short = min(width, height).toFloat()
        val mapScale = min(short * 0.28f / small.width, short * 0.2f / small.height)
        val mw = small.width * mapScale
        val mh = small.height * mapScale
        val margin = short * 0.04f
        frameRect.set(width - margin - mw, height - margin - mh, width - margin, height - margin)
        framePaint.alpha = 200
        val b = max(2f, short * 0.003f)
        canvas.drawRect(frameRect.left - b, frameRect.top - b, frameRect.right + b, frameRect.bottom + b, framePaint)
        bitmapPaint.alpha = 220
        canvas.drawBitmap(small, null, frameRect, bitmapPaint)
        bitmapPaint.alpha = 255
        val v = z.visible()
        minimapPaint.color = Color.rgb(255, 204, 0)
        minimapPaint.strokeWidth = max(2f, short * 0.004f)
        canvas.drawRect(
            frameRect.left + v[0] * mw, frameRect.top + v[1] * mh,
            frameRect.left + v[2] * mw, frameRect.top + v[3] * mh, minimapPaint,
        )
        val size = labelSize
        val normal = textPaint.textSize
        textPaint.textSize = size
        drawText(canvas, "×" + z.scale.toInt(), frameRect.right, frameRect.top - size * 0.6f, 0.9f, Paint.Align.RIGHT)
        textPaint.textSize = normal
    }

    /** La photo entière à l'écran, avec l'opacité, le décalage, le zoom et la découpe de [layer]. */
    private fun drawFitted(canvas: Canvas, bmp: Bitmap, layer: Layer) {
        if (layer.alpha <= 0f || layer.clipTo <= layer.clipFrom) return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val fit = min(width / bw, height / bh) * layer.scale
        centered(photoRect, width / 2f + layer.dx * width, height / 2f, bw * fit, bh * fit)
        canvas.save()
        if (layer.clipFrom > 0f || layer.clipTo < 1f) {
            canvas.clipRect(layer.clipFrom * width, 0f, layer.clipTo * width, height.toFloat())
            // rideau : fond noir sous la nouvelle photo, pour cacher l'ancienne dans les marges
            canvas.drawColor(Color.BLACK)
        }
        bitmapPaint.alpha = (255 * layer.alpha).toInt()
        canvas.drawBitmap(bmp, null, photoRect, bitmapPaint)
        bitmapPaint.alpha = 255
        canvas.restore()
    }

    private fun drawOverlays(canvas: Canvas, now: Long) {
        status?.let {
            drawText(canvas, it, width / 2f, height / 2f, 1f, Paint.Align.CENTER)
        }
        if (notice != null && now < noticeUntil) {
            drawText(canvas, notice!!, width / 2f, height - gap * 2.5f, 0.9f, Paint.Align.CENTER)
        }
        if (prefs.showClock) {
            if (now - clockUpdated > 1000) {
                clockText = DateFormat.getTimeFormat(context).format(Date())
                clockUpdated = now
            }
            val size = textPaint.textSize
            textPaint.textSize = size * 1.5f
            drawText(canvas, clockText, width - gap * 2.5f, gap * 2.5f + textPaint.textSize, 0.85f, Paint.Align.RIGHT)
            textPaint.textSize = size
        }
    }

    private fun drawText(canvas: Canvas, text: String, x: Float, y: Float, alpha: Float, align: Paint.Align) {
        if (alpha <= 0f) return
        textPaint.textAlign = align
        textPaint.alpha = (255 * alpha).toInt()
        textPaint.setShadowLayer(textPaint.textSize * 0.25f, 0f, textPaint.textSize * 0.06f, Color.argb((200 * alpha).toInt(), 0, 0, 0))
        canvas.drawText(text, x, y, textPaint)
    }

    private fun centered(out: RectF, cx: Float, cy: Float, w: Float, h: Float) {
        out.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }

    private fun lerp(out: RectF, a: RectF, b: RectF, t: Float) {
        out.set(
            a.left + (b.left - a.left) * t,
            a.top + (b.top - a.top) * t,
            a.right + (b.right - a.right) * t,
            a.bottom + (b.bottom - a.bottom) * t,
        )
    }


    companion object {
        private const val TILE_FADE_MS = 700L
        /** Au plus tant de photos suivantes repoussées pour une même photo, puis on montre la suivante. */
        private const val MAX_SIMPLE_DEFERRED = 3
        private const val MAX_POOL = 120
        private const val VIEWER_ZOOM_MS = 900L
        /** Sans appui pendant ce temps, la mosaïque figée repart toute seule. */
        private const val SELECT_IDLE_MS = 3 * 60_000L
        /** Sans appui pendant ce temps, le zoom s'arrête et le diaporama reprend. */
        private const val ZOOM_IDLE_MS = 3 * 60_000L
        /** Diaporama simple synchronisé : après gauche / droite, il rejoint les autres appareils au bout de ce temps. */
        private const val SYNC_REJOIN_MS = 30_000L
        /** Attente au plus de l'heure exacte au lancement. */
        private const val CLOCK_WAIT_MS = 4_000L
        /** Relecture de l'heure exacte pendant le diaporama. */
        private const val CLOCK_REFRESH_MS = 20 * 60_000L
    }
}
