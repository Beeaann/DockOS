package io.github.beeaann.dockos.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayProfileTest {
    // Galaxy S23 Ultra physical panel, natural (portrait) orientation.
    private val s23u = PixelSize(1440, 3088)

    @Test fun `4K TV renders at the largest 16x9 the panel can hold`() {
        val p = DisplayProfiles.compute(s23u, PixelSize(3840, 2160))
        assertEquals(PixelSize(1440, 2560), p.size)
        assertEquals(427, p.density) // 2560px / 960dp * 160
    }

    @Test fun `1080p TV renders at exactly 1080p`() {
        val p = DisplayProfiles.compute(s23u, PixelSize(1920, 1080))
        assertEquals(PixelSize(1080, 1920), p.size)
        assertEquals(320, p.density)
    }

    @Test fun `720p TV downsizes to 720p`() {
        val p = DisplayProfiles.compute(s23u, PixelSize(1280, 720))
        assertEquals(PixelSize(720, 1280), p.size)
        assertEquals(213, p.density)
    }

    @Test fun `portrait-reported TV mode is treated the same`() {
        assertEquals(
            DisplayProfiles.compute(s23u, PixelSize(1920, 1080)),
            DisplayProfiles.compute(s23u, PixelSize(1080, 1920)),
        )
    }

    @Test fun `ultrawide monitor wider than the panel is width-limited, then capped to its own res`() {
        val p = DisplayProfiles.compute(s23u, PixelSize(2560, 1080))
        assertEquals(PixelSize(1080, 2560), p.size)
    }

    @Test fun `ultrawide 1440p monitor is width-limited by the panel`() {
        // 3440x1440 is 2.39:1, wider than the 2.14:1 panel. Fit 3088 long -> 1292 short.
        val p = DisplayProfiles.compute(s23u, PixelSize(3440, 1440))
        assertEquals(PixelSize(1292, 3088), p.size)
    }

    @Test fun `dimensions are always even`() {
        val p = DisplayProfiles.compute(PixelSize(1081, 2341), PixelSize(3840, 2160))
        assertEquals(0, p.size.width % 2)
        assertEquals(0, p.size.height % 2)
    }

    @Test fun `landscape-native panel keeps landscape orientation`() {
        val tablet = PixelSize(2560, 1600) // 16:10, natural landscape
        val p = DisplayProfiles.compute(tablet, PixelSize(3840, 2160))
        assertEquals(PixelSize(2560, 1440), p.size)
    }

    @Test fun `custom aspect overrides the TV's`() {
        val p = DisplayProfiles.compute(s23u, PixelSize(3840, 2160), aspect = 4.0 / 3)
        assertEquals(PixelSize(1440, 1920), p.size)
        assertEquals(320, p.density) // 1920px / 960dp * 160; the dp canvas is 960x720
    }

    @Test fun `resolution cap keeps the aspect ratio`() {
        val p = DisplayProfiles.compute(s23u, PixelSize(3840, 2160), maxShort = 1080)
        assertEquals(PixelSize(1080, 1920), p.size)
    }

    @Test fun `parse pixel size`() {
        assertEquals(PixelSize(1080, 2316), PixelSize.parse(" 1080x2316 "))
        assertNull(PixelSize.parse("garbage"))
        assertNull(PixelSize.parse("0x100"))
    }
}

class OutputModesTest {
    private fun m(w: Int, h: Int, hz: Float) = TvMode(PixelSize(w, h), hz)

    // A Panasonic 4K TV behind a USB-C adapter without 4K60 bandwidth (from a real device log):
    // 4K only at 30/25/24Hz, 1080p up to 120Hz. Android picks 4K30 on its own.
    private val panasonic = listOf(
        m(3840, 2160, 30.000002f), m(3840, 2160, 25f), m(3840, 2160, 24.000002f),
        m(1920, 1080, 120.00001f), m(1920, 1080, 100f), m(1920, 1080, 60.000004f), m(1920, 1080, 50f),
        m(1920, 1080, 30.000002f), m(1280, 720, 60.000004f), m(720, 480, 60.000004f),
    )

    @Test fun `smooth picks 1080p60 over 4K30`() {
        assertEquals(m(1920, 1080, 60.000004f), OutputModes.pick(panasonic, highRefresh = false))
    }

    @Test fun `high refresh picks 1080p120`() {
        assertEquals(m(1920, 1080, 120.00001f), OutputModes.pick(panasonic, highRefresh = true))
    }

    @Test fun `smooth keeps 4K when the adapter can do 4K60`() {
        val modes = panasonic + m(3840, 2160, 60f) + m(3840, 2160, 59.94f)
        assertEquals(m(3840, 2160, 60f), OutputModes.pick(modes, highRefresh = false))
    }

    @Test fun `high refresh prefers resolution among equal rates and caps at 120`() {
        val modes = listOf(m(2560, 1440, 120f), m(1920, 1080, 120f), m(1920, 1080, 144f), m(3840, 2160, 60f))
        assertEquals(m(2560, 1440, 120f), OutputModes.pick(modes, highRefresh = true))
    }

    @Test fun `50Hz-only TV gets 50Hz`() {
        val modes = listOf(m(3840, 2160, 25f), m(1920, 1080, 50f), m(1280, 720, 50f))
        assertEquals(m(1920, 1080, 50f), OutputModes.pick(modes, highRefresh = false))
    }

    @Test fun `nothing smooth or no modes leaves Android's choice`() {
        assertNull(OutputModes.pick(listOf(m(3840, 2160, 30f), m(3840, 2160, 24f)), highRefresh = false))
        assertNull(OutputModes.pick(emptyList(), highRefresh = true))
    }

    @Test fun `sameAs tolerates float noise`() {
        assertEquals(true, m(1920, 1080, 60.000004f).sameAs(m(1920, 1080, 60f)))
        assertEquals(false, m(1920, 1080, 60f).sameAs(m(1920, 1080, 120f)))
    }
}

class WmParserTest {
    @Test fun `parses physical and override size`() {
        val s = WmParser.parse("Physical size: 1440x3088\nOverride size: 1080x2316\n")
        assertEquals("1440x3088", s.physical)
        assertEquals("1080x2316", s.override)
    }

    @Test fun `no override line means no override`() {
        val s = WmParser.parse("Physical density: 600")
        assertEquals("600", s.physical)
        assertNull(s.override)
    }
}
