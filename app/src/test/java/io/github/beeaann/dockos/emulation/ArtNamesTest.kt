package io.github.beeaann.dockos.emulation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtNamesTest {
    @Test fun `nkit inner extension is dropped`() {
        assertEquals("Mario Kart - Double Dash!! (USA)", ArtNames.baseName("Mario Kart - Double Dash!! (USA).nkit.iso"))
        assertEquals("Mario Kart - Double Dash!!", ArtNames.cleanTitle("Mario Kart - Double Dash!! (USA).nkit"))
        assertEquals("Super Smash Bros. Brawl (USA) (Rev 2)", ArtNames.baseName("Super Smash Bros. Brawl (USA) (Rev 2).rvz"))
    }

    @Test fun `key ignores word order, punctuation and tags`() {
        assertEquals(ArtNames.key("007 - GoldenEye"), ArtNames.key("GoldenEye 007 (USA)"))
        assertEquals(ArtNames.key("Mario & Luigi - Superstar Saga"), ArtNames.key("Mario _ Luigi - Superstar Saga (USA)"))
        assertEquals(ArtNames.key("Legend of Zelda, The"), ArtNames.key("The Legend of Zelda (USA)"))
    }

    private val n64 = listOf(
        "GoldenEye 007 (Europe)", "GoldenEye 007 (Japan)", "GoldenEye 007 (USA)", "Golden Nugget 64 (USA)",
        "GoldenEye 007 (USA) (Beta)",
    )

    @Test fun `best match prefers USA retail`() {
        assertEquals("GoldenEye 007 (USA)", ArtNames.bestMatch("007 - GoldenEye", n64))
    }

    @Test fun `no match returns null`() {
        assertNull(ArtNames.bestMatch("Perfect Dark", n64))
        assertNull(ArtNames.bestMatch("", n64))
    }

    @Test fun `best match skips betas when a release exists`() {
        val names = listOf("Super Smash Bros. Brawl (USA) (Beta)", "Super Smash Bros. Brawl (Europe) (En,Fr,De,Es,It) (Rev 1)", "Super Smash Bros. Brawl (USA)")
        assertEquals("Super Smash Bros. Brawl (USA)", ArtNames.bestMatch("Super Smash Bros. Brawl", names))
    }

    @Test fun `parses a libretro directory index`() {
        val html = """<tr><td><a href="?C=N;O=D">Name</a></td></tr>
            <tr><td><a href="GoldenEye%20007%20(USA).png">GoldenEye 007 (USA).png</a></td></tr>
            <tr><td><a href="Mario%20_%20Luigi%20(USA).png">x</a></td></tr>
            <tr><td><a href="../">Parent</a></td></tr>"""
        assertEquals(listOf("GoldenEye 007 (USA)", "Mario _ Luigi (USA)"), ArtNames.parseIndex(html))
    }
}
