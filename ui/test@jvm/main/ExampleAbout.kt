package no.rosbach.pass.ui.main

import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.about.LicenceText
import no.rosbach.pass.app.about.LicensedComponent
import no.rosbach.pass.app.about.Licences

/** Two made-up components, and the texts of their licences. The last one is long. */
internal val EXAMPLE_LICENCES = Licences(
    components = listOf(
        LicensedComponent(
            name = "Example Parser",
            licence = "Example License 1.0",
            copyright = listOf("2001-2026 The Example Authors", "1999 Someone Else"),
            source = "https://example.com/parser",
            note = "Only its reader is in the app.",
        ),
        LicensedComponent(
            name = "Example Widgets",
            licence = "Long Example License",
            copyright = listOf("2020 Example Inc."),
            source = "https://example.com/widgets",
        ),
    ),
    texts = listOf(
        LicenceText("Example License 1.0", listOf("You may use this example.", "It comes without any warranty.")),
        LicenceText("Long Example License", List(60) { "Paragraph ${it + 1} of the long example. ".repeat(8).trim() }),
    ),
)

internal val EXAMPLE_ABOUT: About = About({ EXAMPLE_LICENCES })
internal val LAST_PARAGRAPH: String = EXAMPLE_LICENCES.texts.last().paragraphs.last()
