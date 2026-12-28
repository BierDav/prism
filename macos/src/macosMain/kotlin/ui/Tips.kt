package at.quickme.prism.mac.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** Shows a control's explanation as the view's tooltip, or takes it away with null. */
val LocalTips = staticCompositionLocalOf<(String?) -> Unit> { {} }
