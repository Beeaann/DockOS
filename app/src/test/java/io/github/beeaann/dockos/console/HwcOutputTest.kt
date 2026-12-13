package io.github.beeaann.dockos.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Replies captured from a Galaxy S23 Ultra (Android 16) docked to a Panasonic 4K TV. */
class HwcOutputTest {
    private val count = "Result: Parcel(00000000 00000019   '........')"
    private val error = "Result: Parcel(fffffffd 00000000 00000000 00000000 '................')"
    private val denied = "Result: Parcel(Error: 0xffffffffffffffff \"Operation not permitted\")"

    private val configs = """
DOCKOS_CFG:0
Result: Parcel(
  0x00000000: 00000000 00000001 00000020 01fca055 '........ ...U...'
  0x00000010: 00000f00 00000870 42986666 42986666 '....p...ff.Bff.B'
  0x00000020: 00000001 00000000                   '........        ')
DOCKOS_CFG:5
Result: Parcel(
  0x00000000: 00000000 00000001 00000020 007f2815 '........ ....(..'
  0x00000010: 00000780 00000438 42186666 42186666 '....8...ff.Bff.B'
  0x00000020: 00000001 00000000                   '........        ')
DOCKOS_CFG:8
Result: Parcel(
  0x00000000: 00000000 00000001 00000020 00fe502a '........ ...*P..'
  0x00000010: 00000780 00000438 42186666 42186666 '....8...ff.Bff.B'
  0x00000020: 00000001 00000000                   '........        ')
DOCKOS_CFG:19
Result: Parcel(
  0x00000000: 00000000 00000001 00000020 01312d00 '........ ....-1.'
  0x00000010: 000002d0 00000240 4164999a 41a28f5c '....@.....dA\..A'
  0x00000020: 00000001 00000000                   '........        ')
DOCKOS_CFG:20
$error
""".trimIndent()

    @Test fun parcelInt() {
        assertEquals(25, HwcOutput.parcelInt(count))
        assertNull(HwcOutput.parcelInt(error))
        assertNull(HwcOutput.parcelInt(denied))
    }

    @Test fun sections() {
        val parts = HwcOutput.sections("Result: Parcel(00000000 00000001   '........')\nDOCKOS_SEP\n$count")
        assertEquals(listOf(1, 25), parts.map { HwcOutput.parcelInt(it) })
    }

    @Test fun parsesConfigs() {
        val list = HwcOutput.parseConfigs(configs)
        assertEquals(listOf(0, 5, 8, 19), list.map { it.index })
        assertEquals(PixelSize(3840, 2160), list[0].mode.size)
        assertEquals(30f, list[0].mode.refreshRate, 0.01f)
        assertEquals(PixelSize(1920, 1080), list[1].mode.size)
        assertEquals(120f, list[1].mode.refreshRate, 0.01f)
        assertEquals(60f, list[2].mode.refreshRate, 0.01f)
        // The ASCII column contains '@' and '\': must not split or confuse the parser.
        assertEquals(PixelSize(720, 576), list[3].mode.size)
        assertEquals(50f, list[3].mode.refreshRate, 0.01f)
    }

    @Test fun matchesAndroidModes() {
        val list = HwcOutput.parseConfigs(configs)
        // Android's floats are a hair off (120.00001, 60.000004).
        assertEquals(5, HwcOutput.match(list, TvMode(PixelSize(1920, 1080), 120.00001f))?.index)
        assertEquals(8, HwcOutput.match(list, TvMode(PixelSize(1920, 1080), 60.000004f))?.index)
        assertEquals(0, HwcOutput.match(list, TvMode(PixelSize(3840, 2160), 30.000002f))?.index)
        assertNull(HwcOutput.match(list, TvMode(PixelSize(3840, 2160), 60f)))
    }
}
