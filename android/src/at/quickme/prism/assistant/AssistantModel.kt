// The model the overlay's assistant asks (Harness's Gateway.model): the one
// picked on the Phone tab's Models page (ModelsActivity), else the published
// assistant_model (Settings.assistantModel). Without one there is no model, and the
// assistant doesn't run: it says so (Problems.NO_MODEL) instead of asking a
// model nobody chose. (It once took the best model of a Prism placement
// profile; T3 owns placement profiles now, and they place T3 threads only.)

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.Settings

object AssistantModel {
    /** The model for a turn now, or null when none is picked or published. */
    fun forTurn(c: Context): String? = Settings.assistantModel(c).ifEmpty { null }
}
