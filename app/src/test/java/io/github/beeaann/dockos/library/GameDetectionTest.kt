package io.github.beeaann.dockos.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameDetectionTest {
    // Trimmed from `dumpsys gamemanager` on a Galaxy S23 Ultra (One UI 8).
    private val dump = """
        Package Data in SGM:
          Game:
            UserId    DSS     GameSDK     PackageName
            ----------------------------------------------------------------
            0         OFF     -1/-1/true  com.chess
            0         OFF     -1/-1/true  jp.pokemon.pokemontcgp
            150       OFF     -1/-1/true  com.secure.folder.game
          SecGameFamily:
            UserId    PackageName
            ----------------------------------------------------------------
            0         com.samsung.android.game.gamehome
        App Category in PackageManager:
          Game (Manifest excluded):
            Installer            Source    [D, U, S, O, (M)]  UserId  PackageName
            ----------------------------------------------------------------
            com.android.vending  Override  [ ,  ,  , 0, (0)]  0       com.lima.doodlejump

        GameEventListeners
          no listeners
    """.trimIndent()

    @Test fun `reads the main user's games from both Samsung tables`() {
        assertEquals(
            setOf("com.chess", "jp.pokemon.pokemontcgp", "com.lima.doodlejump"),
            GameDetection.parseSamsungGames(dump),
        )
    }

    @Test fun `game engine launch activities are recognised`() {
        assertTrue(GameDetection.byActivity("com.unity3d.player.UnityPlayerActivity"))
        assertTrue(GameDetection.byActivity("android.app.NativeActivity"))
        assertFalse(GameDetection.byActivity("com.aa.android.MainActivity"))
    }
}
