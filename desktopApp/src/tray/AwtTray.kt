package no.rosbach.pass.tray

import no.rosbach.pass.app.notices.Notice
import org.slf4j.LoggerFactory
import java.awt.AWTException
import java.awt.EventQueue
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon

/** The tray of macOS and Windows, through AWT. It has never been tried on either. */
internal class AwtTray private constructor(private val onAction: (TrayAction) -> Unit) : AppTray {
    /** Only used on the UI thread, as all of AWT here. */
    private val icon by lazy {
        TrayIcon(TrayIcons.draw(SystemTray.getSystemTray().trayIconSize.height, NOTHING)).apply {
            isImageAutoSize = true
            // On Windows, this is a double click.
            addActionListener { onAction(TrayAction.QUICK) }
        }
    }

    override fun show(status: TrayStatus) = EventQueue.invokeLater {
        icon.image = TrayIcons.draw(SystemTray.getSystemTray().trayIconSize.height, status)
        icon.toolTip = status.tooltip
        icon.popupMenu = PopupMenu().apply {
            for (action in status.actions) {
                add(MenuItem(action.label).apply { addActionListener { onAction(action) } })
            }
        }
    }

    /** The system decides whether it takes the place of another. */
    override fun notify(notice: Notice) = EventQueue.invokeLater {
        icon.displayMessage(notice.title, notice.body, TrayIcon.MessageType.NONE)
    }

    override fun close() = EventQueue.invokeLater { SystemTray.getSystemTray().remove(icon) }

    private fun add() = EventQueue.invokeLater {
        try {
            SystemTray.getSystemTray().add(icon)
        } catch (e: AWTException) {
            LOG.info("There is no tray icon: {}", e.toString())
        }
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(AwtTray::class.java)
        private val NOTHING = TrayStatus("", pinCached = false, attention = false)

        fun create(onAction: (TrayAction) -> Unit): AppTray? =
            if (SystemTray.isSupported()) AwtTray(onAction).apply { add() } else null
    }
}
