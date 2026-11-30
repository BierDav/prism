// The Machines tab's Published section (Published.kt) with the sample
// publications: a live one behind QuickMe sign-in with a deadline, a live one
// without, one that ended; and a publication's QR code as its dialog shows it.

package at.quickme.prism.previews

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import at.quickme.prism.PublicationCard
import at.quickme.prism.PublicationQr
import at.quickme.prism.Sample
import at.quickme.prism.segmentShape
import at.quickme.prism.ui.SectionHeader

@PartPreviews
@Composable
private fun PublishedPreview() = Part {
    val published = Sample.publications()
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionHeader("Published")
        published.forEachIndexed { i, p -> PublicationCard(p, segmentShape(i, published.size)) }
    }
}

@PartPreviews
@Composable
private fun PublicationQrPreview() = Part {
    PublicationQr(Sample.publications().first(), Modifier.padding(24.dp))
}
