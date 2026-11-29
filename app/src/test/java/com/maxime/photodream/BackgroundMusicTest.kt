package com.maxime.photodream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackgroundMusicTest {
    private val folders = listOf("smb://nas/photo/Vacances", "smb://nas2/photos")

    @Test
    fun `le réglage passe d'aucune musique à chaque dossier puis revient à aucune`() {
        assertEquals("smb://nas/photo/Vacances", BackgroundMusic.nextChoice("", folders))
        assertEquals("smb://nas2/photos", BackgroundMusic.nextChoice("smb://nas/photo/Vacances", folders))
        assertEquals("", BackgroundMusic.nextChoice("smb://nas2/photos", folders))
    }

    @Test
    fun `un dossier retiré de la liste repart sur aucune musique`() {
        assertEquals("", BackgroundMusic.nextChoice("smb://ancien/dossier", folders))
    }

    @Test
    fun `sans dossier réseau il n'y a que aucune musique`() {
        assertEquals("", BackgroundMusic.nextChoice("", emptyList()))
    }

    @Test
    fun `la musique copiée garde son origine pour voir si elle a changé`() {
        val info = MusicInfo("smb://nas/photo", "photo\\Musique\\musique.mp3", 4_200_000, 1_700_000_000_000)
        assertEquals(info, MusicInfo.parse(info.serialize()))
        assertNull(MusicInfo.parse(""))
        assertNull(MusicInfo.parse("smb://nas/photo\nchemin\npas un nombre\n1"))
    }
}
