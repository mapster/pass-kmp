package no.rosbach.pass.tray

import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TrayIconsTest {
    private fun status(pin: Boolean = false, attention: Boolean = false) = TrayStatus("", pin, attention)

    /** How many pixels differ clearly between the two. */
    private fun differences(a: BufferedImage, b: BufferedImage): Int = (0 until a.width).sumOf { x ->
        (0 until a.height).count { y ->
            val [one, other] = a.getRGB(x, y) to b.getRGB(x, y)
            listOf(0, 8, 16, 24).any { kotlin.math.abs((one ushr it and 0xFF) - (other ushr it and 0xFF)) > 60 }
        }
    }

    @Test
    fun `each status has its own icon, in each size`() {
        for (size in listOf(22, 44)) {
            val plain = TrayIcons.draw(size, status())
            assertEquals(size to size, plain.width to plain.height)
            val pixels = size * size
            val attention = differences(plain, TrayIcons.draw(size, status(attention = true)))
            assertTrue(attention > pixels / 3, "$attention of $pixels at $size")
            val pin = differences(plain, TrayIcons.draw(size, status(pin = true)))
            assertTrue(pin > pixels / 25, "$pin of $pixels at $size")
        }
    }

    @Test
    fun `pixels are ARGB, with the alpha first`() {
        val image = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0x01020304)
        image.setRGB(1, 0, 0xFFFEFDFC.toInt())

        val pixmap = image.toPixmap()

        assertEquals(2 to 1, pixmap.width to pixmap.height)
        assertEquals(listOf<Byte>(1, 2, 3, 4, -1, -2, -3, -4), pixmap.data.toList())
    }
}
