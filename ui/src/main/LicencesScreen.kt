package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.about.Licences
import no.rosbach.pass.app.about.LicensedComponent
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.RestingPlace
import no.rosbach.pass.ui.components.ScrollArea

/** What the app contains from others, and the texts of the licences. Only the title shows until that has been read. */
@Composable
internal fun LicencesScreen(about: About, guard: PinGuard) {
    val place = remember { RestingPlace() }
    var licences by remember(about) { mutableStateOf<Licences?>(null) }
    LaunchedEffect(place) { if (guard.takesTyping) guard.rest(place) }
    LaunchedEffect(about) { licences = about.licences() }
    ScrollArea(Modifier.fillMaxSize()) {
        Text(
            text = "Licences",
            modifier = place.modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
        )
        licences?.let { Contents(it, about.javaLicences?.toString()) }
    }
}

/** All of it is there after some frames, as it is too much for one: the window would stand still meanwhile. */
@Composable
private fun Contents(licences: Licences, javaLicences: String?) {
    val parts = remember(licences, javaLicences) { partsOf(licences, javaLicences) }
    var shown by remember(parts) { mutableIntStateOf(PARTS_PER_FRAME) }
    LaunchedEffect(parts) {
        while (shown < parts.size) withFrameNanos { shown += PARTS_PER_FRAME }
    }
    for (part in parts.take(shown)) when (part) {
        is Part.Component -> Component(part.component)
        is Part.Paragraph -> PlainText(part.text)
        is Part.Heading -> {
            HorizontalDivider()
            Text(
                text = part.text,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

/** What is laid out as a whole. */
private sealed interface Part {
    class Component(val component: LicensedComponent) : Part
    class Heading(val text: String) : Part
    class Paragraph(val text: String) : Part
}

private fun partsOf(licences: Licences, javaLicences: String?): List<Part> = buildList {
    add(Part.Paragraph("This app contains the work of others:"))
    for (component in licences.components) add(Part.Component(component))
    if (javaLicences != null) add(Part.Paragraph("The licences of Java are in ${javaLicences.forDisplay()}."))
    for (text in licences.texts) {
        add(Part.Heading(text.name))
        for (paragraph in text.paragraphs) add(Part.Paragraph(paragraph))
    }
}

@Composable
private fun Component(component: LicensedComponent) =
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // The licence is on the right, or below the name when there is no room for that.
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(component.name, style = MaterialTheme.typography.titleSmall)
            PlainText(component.licence)
        }
        for (line in component.copyright) PlainText("© $line")
        component.note?.let { NoteText(it) }
        NoteText(component.source)
    }

/** About as many as fit on a screen. */
private const val PARTS_PER_FRAME = 6
