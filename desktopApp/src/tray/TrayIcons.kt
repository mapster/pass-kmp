package no.rosbach.pass.tray

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage

/**
 * The icon: a white key on a blue tile, which stands out from a dark and from a light bar. It becomes an exclamation
 * mark on orange for attention, and has a green dot in the corner while the PIN is remembered.
 */
internal object TrayIcons {
    private val CALM = Color(0x2F6FDE)
    private val ATTENTION = Color(0xD9480F)
    private val PIN = Color(0x37C871)

    /** The drawing is made for 22 by 22 pixels. */
    private const val GRID = 22.0

    fun draw(size: Int, status: TrayStatus): BufferedImage {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            graphics.scale(size / GRID, size / GRID)
            graphics.color = if (status.attention) ATTENTION else CALM
            graphics.fill(RoundRectangle2D.Double(1.0, 1.0, 20.0, 20.0, 7.0, 7.0))
            graphics.color = Color.WHITE
            if (status.attention) graphics.exclamationMark() else graphics.key()
            if (status.pinCached) graphics.pinDot()
        } finally {
            graphics.dispose()
        }
        return image
    }

    private fun Graphics2D.key() {
        stroke = BasicStroke(2.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
        draw(Ellipse2D.Double(4.1, 7.6, 6.0, 6.0))
        draw(Line2D.Double(10.0, 10.6, 18.5, 10.6))
        draw(Line2D.Double(17.4, 10.6, 17.4, 14.6))
        draw(Line2D.Double(13.9, 10.6, 13.9, 13.8))
    }

    private fun Graphics2D.exclamationMark() {
        fill(Rectangle2D.Double(9.5, 4.5, 3.0, 8.5))
        fill(Rectangle2D.Double(9.5, 14.8, 3.0, 3.0))
    }

    private fun Graphics2D.pinDot() {
        color = Color.WHITE
        fill(Ellipse2D.Double(12.6, 12.6, 9.4, 9.4))
        color = PIN
        fill(Ellipse2D.Double(13.9, 13.9, 6.8, 6.8))
    }
}
