package com.maxime.photodream

import android.content.Context
import android.graphics.Color
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.ConnectException

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoRepositoryTest {

    /** Un faux NAS en mémoire, qui compte les téléchargements. */
    private class FakeSource(
        var files: Map<String, ByteArray>,
        var failListing: Exception? = null,
    ) : PhotoSource {
        val reads = mutableMapOf<String, Int>()
        var listings = 0

        override suspend fun listPhotos(recursive: Boolean, limit: Int): List<RemotePhoto> {
            listings++
            failListing?.let { throw it }
            return files.keys.map { RemotePhoto(it, files.getValue(it).size.toLong(), 1L) }
        }

        override suspend fun read(path: String): ByteArray {
            reads[path] = (reads[path] ?: 0) + 1
            return files.getValue(path)
        }

        override fun folderLabel(photo: RemotePhoto) = photo.path.substringBeforeLast('\\', "")
        override fun close() {}
    }

    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var prefs: Prefs
    private val cacheDir get() = File(context.cacheDir, "photos")

    @Before
    fun setUp() {
        prefs = Prefs(context)
        prefs.address = "smb://nas/photo"
        cacheDir.deleteRecursively()
        File(context.filesDir, "liste-photos.txt").delete()
        File(context.filesDir, "photos-vues.txt").delete()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    private fun photos(count: Int) = (1..count).associate { "Vacances\\Corse\\IMG_$it.jpg" to TestImages.jpeg(640, 480) }

    private fun repo(source: PhotoSource?) = PhotoRepository(context, prefs) { source }

    @Test
    fun `aucun dossier configure`() = runTest {
        val r = repo(null)
        assertEquals(0, r.load())
        assertTrue(r.lastError!!.startsWith("Aucun dossier réseau ni photo du web choisi"))
        assertNull(r.nextPhoto(1))
    }

    @Test
    fun `dossier vide`() = runTest {
        val r = repo(FakeSource(emptyMap()))
        assertEquals(0, r.load())
        assertEquals("Aucune photo trouvée dans ce dossier", r.lastError)
    }

    @Test
    fun `photos chargees avec leur dossier et leur vignette`() = runTest {
        val r = repo(FakeSource(photos(3)))
        assertEquals(3, r.load())
        val p = r.nextPhoto(1)!!
        // pas de GPS ni de date dans ces images de test : le dossier et le nom de la photo servent de légende
        assertTrue(p.label, p.label.matches(Regex("""Vacances\\Corse · IMG_[123]""")))
        assertEquals(640, p.full.width)
        assertEquals(320 to 240, p.tile.width to p.tile.height)
    }

    @Test
    fun `toutes les photos passent avant qu'une revienne`() = runTest {
        val source = FakeSource(photos(6))
        val r = repo(source)
        r.load()
        repeat(6) { assertNotNull(r.nextPhoto(0)) }
        assertEquals(6, source.reads.size)
        assertTrue(source.reads.values.all { it == 1 })
    }

    @Test
    fun `photo deja en cache pas retelechargee`() = runTest {
        val source = FakeSource(photos(2))
        val r = repo(source)
        r.load()
        repeat(6) { r.nextPhoto(0) }
        assertTrue(source.reads.values.all { it == 1 })
    }

    @Test
    fun `videos ignorees tant que le reglage est coupe`() = runTest {
        prefs.videoMode = Prefs.VIDEOS_OFF
        val r = repo(FakeSource(photos(2) + ("Vacances\\film.mp4" to ByteArray(10))))
        r.load()
        assertEquals(0f, r.videoShare)
    }

    @Test
    fun `video trop grosse pour le cache sautee sans etre telechargee`() = runTest {
        prefs.videoMode = Prefs.VIDEOS_MUTED
        prefs.cacheMb = 200
        val big = RemotePhoto("Vacances\\gros.mp4", 150L * 1024 * 1024, 1L)
        val downloads = mutableListOf<String>()
        val source = object : PhotoSource {
            override suspend fun listPhotos(recursive: Boolean, limit: Int) = listOf(big)
            override suspend fun read(path: String): ByteArray = error("pas de lecture en mémoire")
            override suspend fun download(path: String, dest: File) { downloads += path }
            override fun folderLabel(photo: RemotePhoto) = ""
            override fun close() {}
        }
        val r = repo(source)
        r.load()
        assertEquals(1f, r.videoShare)
        assertNull(r.nextPhoto(0, videoOnly = true))
        assertTrue(r.lastError!!, r.lastError!!.startsWith("Vidéo trop grosse pour le cache"))
        assertTrue(downloads.isEmpty())
    }

    @Test
    fun `video illisible sautee, les photos continuent, sans vignette pour elle`() = runTest {
        prefs.videoMode = Prefs.VIDEOS_MUTED
        val source = FakeSource(photos(2) + ("Vacances\\film.mp4" to "pas une vidéo".toByteArray()))
        val r = repo(source)
        r.load()
        assertEquals(1f / 3, r.videoShare, 0.001f)
        // une vidéo jamais téléchargée n'est pas téléchargée pour une simple vignette
        repeat(4) { assertNotNull(r.nextTile(0)) }
        assertNull(source.reads["Vacances\\film.mp4"])
        assertNull(r.nextPhoto(0, videoOnly = true))
        assertEquals("Vidéo non lisible par l'appareil : film.mp4", r.lastError)
        repeat(2) { assertNotNull(r.nextPhoto(0)) }
        // rien ne reste dans le cache pour la vidéo illisible
        assertTrue(cacheDir.listFiles().orEmpty().none { it.name.endsWith(".vid") || it.name.endsWith(".tmp") })
    }

    @Test
    fun `fichier abime saute sans bloquer le diaporama`() = runTest {
        val files = photos(2) + ("Vacances\\abime.jpg" to "pas une photo".toByteArray())
        val r = repo(FakeSource(files))
        r.load()
        repeat(4) { assertNotNull(r.nextPhoto(0)) }
    }

    @Test
    fun `apres une relance, les photos deja montrees ne reviennent pas`() = runTest {
        val source = FakeSource(photos(3))
        val first = repo(source)
        first.load()
        val shown = (1..2).map { first.nextPhoto(0)!!; source.reads.keys.last() }.toSet()

        val second = repo(source)
        second.load()
        second.nextPhoto(0)
        val third = source.reads.keys.single { it !in shown }
        assertEquals(1, source.reads[third])
        assertEquals(3, source.reads.size)

        // tout est passé : un nouveau tour recommence au lieu de s'arrêter
        assertNotNull(second.nextPhoto(0))
    }

    @Test
    fun `liste memorisee reprise sans relire le NAS`() = runTest {
        val source = FakeSource(photos(5))
        assertEquals(5, repo(source).load())
        assertEquals(1, source.listings)

        val r = repo(source)
        assertEquals(5, r.load(useSaved = true))
        assertTrue(r.usedSavedListing)
        assertEquals(1, source.listings)
        assertNotNull(r.nextPhoto(0))
    }

    @Test
    fun `mise a jour en arriere-plan prend les nouvelles photos`() = runTest {
        val source = FakeSource(photos(2))
        repo(source).load()
        val r = repo(source)
        r.load(useSaved = true)
        source.files = photos(2) + ("Vacances\\nouvelle.jpg" to TestImages.jpeg(640, 480))
        assertTrue(r.refresh())
        repeat(3) { assertNotNull(r.nextPhoto(0)) }
        assertEquals(1, source.reads["Vacances\\nouvelle.jpg"])
        assertFalse(r.refresh()) // rien de neuf
    }

    @Test
    fun `autre dossier, la liste memorisee est ignoree`() = runTest {
        val source = FakeSource(photos(3))
        repo(source).load()
        prefs.address = "smb://nas/autre"
        val r = repo(source)
        r.load(useSaved = true)
        assertFalse(r.usedSavedListing)
        assertEquals(2, source.listings)
    }

    @Test
    fun `format illisible explique avec le nom du fichier`() = runTest {
        val r = repo(FakeSource(mapOf("Vacances\\IMG_0001.xyz.jpg" to "pas une photo".toByteArray())))
        r.load()
        assertNull(r.nextPhoto(0))
        assertEquals("Format de photo non reconnu par l'appareil : IMG_0001.xyz.jpg", r.lastError)
    }

    @Test
    fun `fichier vide explique`() = runTest {
        val r = repo(FakeSource(mapOf("Vacances\\vide.jpg" to ByteArray(0))))
        r.load()
        assertNull(r.nextPhoto(0))
        assertEquals("Fichier vide : vide.jpg", r.lastError)
    }

    @Test
    fun `NAS injoignable, les photos deja vues restent disponibles`() = runTest {
        repo(FakeSource(photos(3))).apply {
            load()
            repeat(3) { nextPhoto(0) }
        }
        val offline = repo(FakeSource(photos(3), failListing = ConnectException("refused")))
        assertEquals(3, offline.load())
        assertTrue(offline.offline)
        assertTrue(offline.lastError!!.startsWith("NAS injoignable"))
        val p = offline.nextPhoto(0)
        assertNotNull(p)
        assertEquals("", p!!.label)
    }

    @Test
    fun `NAS injoignable et cache vide`() = runTest {
        val r = repo(FakeSource(photos(3), failListing = ConnectException("refused")))
        assertEquals(0, r.load())
        assertFalse(r.offline)
    }

    @Test
    fun `cache plein, les plus anciennes partent mais pas celle affichee`() = runTest {
        prefs.cacheMb = 0 // on force le nettoyage à chaque passage
        // des photos aux couleurs toutes différentes : aucune n'est repoussée pour ressemblance
        val files = (1..25).associate { "Vacances\\Corse\\IMG_$it.jpg" to TestImages.jpeg(640, 480, Color.rgb(it * 10, 255 - it * 10, (it * 37) % 256)) }
        val r = repo(FakeSource(files))
        r.load()
        repeat(25) { assertNotNull("photo ${it + 1}", r.nextPhoto(0)) }
        assertTrue(cacheDir.listFiles()!!.size < 25)
    }

    @Test
    fun `deux photos aux couleurs presque pareilles ne se suivent pas`() = runTest {
        val twins = setOf("Vacances\\A.jpg", "Vacances\\B.jpg")
        val files = mapOf(
            "Vacances\\A.jpg" to TestImages.jpeg(640, 480),
            "Vacances\\B.jpg" to TestImages.jpeg(640, 480),
            "Vacances\\C.jpg" to TestImages.jpeg(640, 480, Color.GREEN),
        )
        repeat(8) {
            val r = repo(FakeSource(files))
            r.clearCache()
            r.load()
            val shown = (1..3).map { r.nextPhoto(0)!!.photo!!.path }
            assertEquals(files.keys, shown.toSet())
            // la seule façon de les voir à la suite : C d'abord, il ne reste alors qu'elles deux
            assertFalse("$shown", shown[0] in twins && shown[1] in twins)
        }
    }

    @Test
    fun `vider le cache`() = runTest {
        val r = repo(FakeSource(photos(2)))
        r.load()
        repeat(2) { r.nextPhoto(0) }
        assertTrue(cacheDir.listFiles()!!.isNotEmpty())
        r.clearCache()
        assertTrue(cacheDir.listFiles()!!.isEmpty())
    }

    @Test
    fun `vignettes de la mosaique`() = runTest {
        val r = repo(FakeSource(photos(2)))
        r.load()
        val tile = r.nextTile(1)!!
        assertEquals(320 to 240, tile.bitmap.width to tile.bitmap.height)
        // la vignette sait de quelle photo elle vient : on peut agrandir exactement celle-là
        val big = r.loadPhoto(tile.photo, 1)!!
        assertEquals(tile.photo, big.photo)
        assertTrue(r.isSeen(tile.photo))
    }

    @Test
    fun `photo telechargee a l'avance, puis affichee sans retourner sur le NAS`() = runTest {
        val src = FakeSource(photos(3))
        val r = repo(src)
        r.load()
        val photo = r.allPhotos.first()
        r.prefetch(photo)
        r.prefetch(photo)
        assertEquals(1, src.reads[photo.path])
        assertNotNull(r.loadFull(photo))
        assertEquals(1, src.reads[photo.path])
        // téléchargée seulement : elle ne compte pas encore comme vue
        assertFalse(r.isSeen(r.allPhotos[1]))
    }

    @Test
    fun `la meme photo demandee deux fois en meme temps n'est telechargee qu'une fois`() = runTest {
        val src = FakeSource(photos(1))
        val r = repo(src)
        r.load()
        val photo = r.allPhotos.first()
        kotlinx.coroutines.coroutineScope {
            launch { r.prefetch(photo) }
            launch { r.loadPhoto(photo, 1) }
        }
        assertEquals(1, src.reads[photo.path])
    }
}
