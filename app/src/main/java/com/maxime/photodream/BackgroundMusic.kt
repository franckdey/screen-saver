package com.maxime.photodream

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * La musique de fond du diaporama : le fichier « musique.mp3 » d'un des dossiers réseau, lu en boucle.
 * Il est copié sur l'appareil : la musique part tout de suite au lancement suivant, même si le NAS
 * dort, et n'est retéléchargée que si le fichier a changé sur le NAS.
 * Elle se tait pendant une vidéo lue avec le son. Tout se passe sur le fil principal, sauf le réseau.
 */
class BackgroundMusic(context: Context, private val prefs: Prefs, private val onNotice: (String) -> Unit) {

    private val dir = File(context.filesDir, "musique")
    private val file = File(dir, FILE_NAME)
    private val infoFile = File(dir, "musique.txt")
    private var job: Job? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    /** Vrai pendant une vidéo avec le son : la musique attend la fin de la vidéo. */
    private var silenced = false

    /** Lance la musique choisie dans les réglages (rien si aucune n'est choisie). */
    fun start(scope: CoroutineScope) {
        val address = prefs.musicFolder
        if (address.isBlank() || job != null) return
        job = scope.launch {
            val cached = MusicInfo.parse(readInfo()).takeIf { it?.address == address && file.exists() }
            if (cached != null) play()
            when (val r = withContext(Dispatchers.IO) { refresh(address, cached) }) {
                is Refresh.Updated -> play() // nouvelle musique sur le NAS : on passe à celle-là
                is Refresh.Unchanged -> {}
                is Refresh.NotFound -> if (cached == null) onNotice("Musique : pas de fichier $FILE_NAME dans $address")
                is Refresh.Failed -> if (cached == null) onNotice("Musique : ${r.reason}")
            }
        }
    }

    /** Coupe la musique le temps d'une vidéo avec le son, puis la reprend où elle en était. */
    fun setSilenced(value: Boolean) {
        if (silenced == value) return
        silenced = value
        val mp = player ?: return
        if (!prepared) return
        try {
            if (value && mp.isPlaying) mp.pause() else if (!value && !mp.isPlaying) mp.start()
        } catch (e: IllegalStateException) {
            // lecteur déjà arrêté
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        release()
    }

    private fun play() {
        release()
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            mp.setDataSource(file.path)
            mp.isLooping = true
            mp.setOnPreparedListener {
                if (player !== it) return@setOnPreparedListener
                prepared = true
                if (!silenced) it.start()
            }
            mp.setOnErrorListener { it, _, _ ->
                if (player === it) {
                    release()
                    onNotice("Musique illisible sur cet appareil : $FILE_NAME")
                }
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            release()
            onNotice("Musique illisible sur cet appareil : $FILE_NAME")
        }
    }

    private fun release() {
        prepared = false
        player?.let { runCatching { it.release() } }
        player = null
    }

    /** Cherche la musique sur le NAS et la recopie sur l'appareil si elle a changé. */
    private suspend fun refresh(address: String, cached: MusicInfo?): Refresh {
        val src = PhotoRepository.smbSourceFor(prefs, address) ?: return Refresh.Failed("adresse non reconnue ($address)")
        return try {
            val remote = src.findFile(FILE_NAME, cached?.path) ?: return Refresh.NotFound
            val info = MusicInfo(address, remote.path, remote.size, remote.modified)
            if (info == cached) return Refresh.Unchanged
            dir.mkdirs()
            val tmp = File(dir, "$FILE_NAME.tmp")
            try {
                src.download(remote.path, tmp)
                // remplacé d'un coup : un lecteur en cours garde l'ancien fichier jusqu'au bout
                if (!tmp.renameTo(file)) return Refresh.Failed("copie impossible sur l'appareil")
            } finally {
                tmp.delete()
            }
            infoFile.writeText(info.serialize())
            Refresh.Updated
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Refresh.Failed(SmbPhotoSource.describe(e))
        } finally {
            runCatching { src.close() }
        }
    }

    private fun readInfo(): String = try {
        infoFile.readText()
    } catch (e: Exception) {
        ""
    }

    private sealed class Refresh {
        object Updated : Refresh()
        object Unchanged : Refresh()
        object NotFound : Refresh()
        class Failed(val reason: String) : Refresh()
    }

    companion object {
        /** Le nom du fichier de musique à mettre dans un des dossiers des photos. */
        const val FILE_NAME = "musique.mp3"

        /**
         * Choix suivant du réglage « Musique de fond » : aucune, puis chaque dossier réseau à tour
         * de rôle. Un dossier choisi qui n'est plus dans la liste repart sur « aucune ».
         */
        fun nextChoice(current: String, folders: List<String>): String {
            val choices = listOf("") + folders.distinct()
            val i = choices.indexOf(current)
            return if (i < 0) "" else choices[(i + 1) % choices.size]
        }
    }
}

/** La musique copiée sur l'appareil : d'où elle vient, pour savoir si elle a changé sur le NAS. */
data class MusicInfo(val address: String, val path: String, val size: Long, val modified: Long) {
    fun serialize() = listOf(address, path, size.toString(), modified.toString()).joinToString("\n")

    companion object {
        fun parse(text: String): MusicInfo? {
            val l = text.lines()
            if (l.size < 4) return null
            return MusicInfo(l[0], l[1], l[2].toLongOrNull() ?: return null, l[3].toLongOrNull() ?: return null)
        }
    }
}
