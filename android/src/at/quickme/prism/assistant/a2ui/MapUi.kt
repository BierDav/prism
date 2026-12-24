// The Map component of Prism's catalog (core/PrismCatalog.kt's map, read by
// core/MapParts.kt), on Google's Maps SDK. In the chat it is a still picture
// (the SDK's lite mode), so the list keeps its touches; a tap opens it full
// screen, where it can be moved and a pin tells what it is. Where no map can
// be drawn (no Google Play services, a build without a Maps key) it is a
// list of the places.

package at.quickme.prism.assistant.a2ui

import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.runtime.DynamicA2uiProperty
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import at.quickme.prism.R
import at.quickme.prism.assistant.MapRoutes
import at.quickme.prism.assistant.core.MapLayout
import at.quickme.prism.assistant.core.MapParts
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.ui.BrandFamily
import at.quickme.prism.ui.cutoutSides
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapColorScheme

/** A map with places marked on it. */
internal object MapComponent : A2uiComponent {
    private val markers: DynamicA2uiProperty<Any> = A2uiProperty.dynamicValue("markers", true)
    private val lines: DynamicA2uiProperty<Any> = A2uiProperty.dynamicValue("lines")
    private val circles: DynamicA2uiProperty<Any> = A2uiProperty.dynamicValue("circles")
    override val name = PrismCatalog.map.name
    override val description = PrismCatalog.map.description
    override val properties: List<A2uiProperty<*>> =
        listOf(markers, lines, circles, A2uiProperty.dynamicValue("accessibility"), A2uiBasicCatalogV1.WeightProperty)

    @Composable
    override fun A2uiComponentScope.isReady(properties: A2uiComponentProperties): Boolean = properties.bind(markers) != null

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val (m, l, c) = Triple(properties.bind(markers), properties.bind(lines), properties.bind(circles))
        val content = remember(m, l, c) { MapParts.read(m, l, c) }
        if (!content.isEmpty) PlacesMap(content, modifier)
    }
}

@Composable
internal fun PlacesMap(content: MapParts.Content, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val preview = LocalInspectionMode.current
    val available = remember { !preview && mapsAvailable(context) }
    if (!available) return PlacesList(content, modifier)
    var full by remember { mutableStateOf(false) }
    // The routes come from the network, unless show_map has just asked for them; until then their points are joined by dots.
    val drawn by produceState(MapRoutes.known(content), content) {
        value = MapRoutes.known(content)
        value = MapRoutes.load(context.applicationContext, content)
    }
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(16.dp))) {
            MapCanvas(drawn, interactive = false, Modifier.fillMaxSize())
            Box(
                Modifier.fillMaxSize().semantics { contentDescription = "Map: " + MapParts.summary(content) }
                    .clickable(onClickLabel = "Open full screen", role = Role.Button) { full = true },
            )
        }
        WalkWarning(drawn, Modifier.padding(top = 6.dp))
    }
    if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Column(Modifier.fillMaxSize()) {
                    MapCanvas(drawn, interactive = true, Modifier.weight(1f).fillMaxWidth())
                    WalkWarning(drawn, Modifier.windowInsetsPadding(WindowInsets.cutoutSides).padding(horizontal = 16.dp, vertical = 8.dp))
                }
                // The map itself goes on under the camera's hole.
                FilledTonalIconButton(onClick = { full = false }, modifier = Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.cutoutSides).padding(8.dp)) {
                    Icon(Icons.Rounded.Close, "Close")
                }
            }
        }
    }
}

/** Google wants this shown, in these words, with every walking route. */
@Composable
private fun WalkWarning(content: MapParts.Content, modifier: Modifier) {
    if (content.lines.any { it.route == "walk" && it.way != null }) Text(
        "Walking routes are in beta and might sometimes be missing clear sidewalks or pedestrian paths.",
        modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The places in words, where no map can be drawn. */
@Composable
private fun PlacesList(content: MapParts.Content, modifier: Modifier) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (m in content.markers) Column {
                Text(listOf(m.badge, m.label).filter { it.isNotEmpty() }.joinToString("  "), style = MaterialTheme.typography.bodyLarge)
                if (m.detail.isNotEmpty()) Text(m.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun mapsAvailable(context: Context): Boolean = context.getString(R.string.maps_api_key).isNotEmpty() &&
    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

/** Google's map with [content] on it, all of it in view. */
@Composable
private fun MapCanvas(content: MapParts.Content, interactive: Boolean, modifier: Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dark = isSystemInDarkTheme()
    val digits = LocalFontFamilyResolver.current.resolve(BrandFamily, FontWeight.SemiBold).value as Typeface
    key(content, interactive, dark, lifecycle) {
        val context = LocalContext.current
        val ink = remember { MapInk(dark, context.resources.displayMetrics.density, digits, context.resources.getFont(R.font.material_symbols_rounded)) }
        val view = remember {
            // Always the light scheme: in lite mode any other can throw. A style makes the map dark (MapInk.kt).
            MapView(context, GoogleMapOptions().liteMode(!interactive).mapToolbarEnabled(false).mapColorScheme(MapColorScheme.LIGHT))
        }
        DisposableEffect(view) {
            view.onCreate(Bundle())
            // Added late, an observer is told of every step up to now.
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> view.onStart()
                    Lifecycle.Event.ON_RESUME -> view.onResume()
                    Lifecycle.Event.ON_PAUSE -> view.onPause()
                    Lifecycle.Event.ON_STOP -> view.onStop()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            view.getMapAsync { map ->
                ink.ground(map, content)
                show(view, map, content, ink, interactive)
            }
            onDispose {
                lifecycle.removeObserver(observer)
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
                view.onDestroy()
            }
        }
        AndroidView(modifier = modifier, factory = { view })
    }
}

/** Puts all of [content] in view, with its markers, names and times where they fit there. */
private fun show(view: MapView, map: GoogleMap, content: MapParts.Content, ink: MapInk, interactive: Boolean) {
    val density = view.resources.displayMetrics.density.toDouble()
    val bounds = MapParts.bounds(content) ?: return
    fun markers() {
        val (width, height) = view.width / density to view.height / density
        val logo = MapLayout.Box(0.0, height - 30, 78.0, height)
        val close = MapLayout.Box(0.0, 0.0, 60.0, 60.0)
        ink.markers(map, content, width, height, if (interactive) listOf(logo, close) else listOf(logo))
    }
    fun fit() {
        // The world is 256 dp wide at zoom 0, but in lite mode less on most screens, so it is measured: a degree at zoom 10.
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(0.0, 0.0), 10f))
        fun x(longitude: Double) = map.projection.toScreenLocation(LatLng(0.0, longitude)).x
        val world = (x(1.0) - x(0.0)) * 360 / 1024 / density
        val camera = MapParts.camera(bounds, view.width / density, view.height / density, world, whole = !interactive)
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(latLng(camera.center), camera.zoom.toFloat()))
        markers()
        // Closer up there is room for more.
        if (interactive) map.setOnCameraIdleListener(::markers)
    }
    // How close it can look depends on the view's size.
    if (view.width > 0 && view.height > 0) fit()
    else view.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, bottom: Int, ol: Int, ot: Int, or: Int, ob: Int) {
            if (r <= l || bottom <= t) return
            v.removeOnLayoutChangeListener(this)
            v.post { fit() }
        }
    })
}
