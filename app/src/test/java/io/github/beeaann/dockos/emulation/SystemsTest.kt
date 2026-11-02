package io.github.beeaann.dockos.emulation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SystemsTest {
    @Test fun `folder names follow ES-DE conventions, case and punctuation insensitive`() {
        assertEquals("snes", Systems.forFolder("snes")?.id)
        assertEquals("snes", Systems.forFolder("Super Famicom")?.id)
        assertEquals("genesis", Systems.forFolder("MegaDrive")?.id)
        assertEquals("psx", Systems.forFolder("PS1")?.id)
        assertNull(Systems.forFolder("Downloads"))
    }

    @Test fun `only unambiguous file types identify a system outside a named folder`() {
        assertEquals("gba", Systems.forExtension("gba")?.id)
        assertEquals("n64", Systems.forExtension("z64")?.id)
        assertNull(Systems.forExtension("iso"))
        assertNull(Systems.forExtension("zip"))
        assertNull(Systems.forExtension("bin"))
    }

    @Test fun `unique extensions never collide between systems`() {
        val all = Systems.all.flatMap { s -> s.uniqueExtensions.map { it to s.id } }
        assertEquals(all.map { it.first }.distinct().size, all.size)
    }

    @Test fun `titles drop region and dump tags`() {
        assertEquals("Super Mario World", Roms.cleanTitle("Super Mario World (USA) [!]"))
        assertEquals("Metroid Fusion", Roms.cleanTitle("Metroid_Fusion"))
        assertEquals("(Untitled)", Roms.cleanTitle("(Untitled)"))
    }
}
