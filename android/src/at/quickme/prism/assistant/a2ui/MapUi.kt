// The Map component of Prism's catalog (core/PrismCatalog.kt's map, read by
// core/MapParts.kt), on Google's Maps SDK. In the chat it is a still picture
// (the SDK's lite mode), so the list keeps its touches; a tap opens it full
// screen, where it can be moved and a pin tells what it is. Where no map can
// be drawn (no Google Play services, a build without a Maps key) it is a
// list of the places.

package at.quickme.prism.assistant.a2ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import at.quickme.prism.R
import at.quickme.prism.assistant.core.MapParts
import at.quickme.prism.assistant.core.PrismCatalog
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CircleOptions
import com.google.android.gms.maps.model.Dash
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions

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
    Box(modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(16.dp))) {
        MapCanvas(content, interactive = false, Modifier.fillMaxSize())
        Box(
            Modifier.fillMaxSize().semantics { contentDescription = "Map: " + MapParts.summary(content) }
                .clickable(onClickLabel = "Open full screen", role = Role.Button) { full = true },
        )
    }
    if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                MapCanvas(content, interactive = true, Modifier.fillMaxSize())
                FilledTonalIconButton(onClick = { full = false }, modifier = Modifier.align(Alignment.TopStart).padding(8.dp)) {
                    Icon(Icons.Rounded.Close, "Close")
                }
            }
        }
    }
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
    key(content, interactive, dark, lifecycle) {
        val context = LocalContext.current
        val view = remember {
            // Always the light scheme: in lite mode any other can throw. A style makes the map dark (NIGHT).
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
                if (dark) map.setMapStyle(MapStyleOptions(NIGHT))
                draw(view, map, content)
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

private fun draw(view: MapView, map: GoogleMap, content: MapParts.Content) {
    val density = view.resources.displayMetrics.density
    for (l in content.lines) map.addPolyline(
        PolylineOptions().addAll(l.points.map(::latLng)).color(argb(l.color)).width(5 * density)
            .pattern(if (l.dashed) listOf(Dash(14 * density), Gap(8 * density)) else null),
    )
    for (c in content.circles) map.addCircle(
        CircleOptions().center(latLng(c.center)).radius(c.radius).strokeColor(argb(c.color)).strokeWidth(2 * density).fillColor(argb(c.color) and 0x00FFFFFF or 0x33000000),
    )
    for (m in content.markers) map.addMarker(
        MarkerOptions().position(latLng(m.at)).title(m.label).snippet(m.detail.ifEmpty { null })
            .icon(BitmapDescriptorFactory.fromBitmap(pin(m.badge, argb(m.color), density))),
    )
    val b = MapParts.bounds(content) ?: return
    // Room for the pins, which stand above their places; a small map has less, as the SDK throws when nothing is left.
    fun fit() = map.moveCamera(
        // One place has no extent: a few streets around it.
        if (b.southWest == b.northEast) CameraUpdateFactory.newLatLngZoom(latLng(b.southWest), 15f)
        else CameraUpdateFactory.newLatLngBounds(
            LatLngBounds(latLng(b.southWest), latLng(b.northEast)), minOf(56 * density, minOf(view.width, view.height) / 4f).toInt(),
        ),
    )
    // The camera fits the bounds to the view's size.
    if (view.width > 0 && view.height > 0) fit()
    else view.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, bottom: Int, ol: Int, ot: Int, or: Int, ob: Int) {
            if (r <= l || bottom <= t) return
            v.removeOnLayoutChangeListener(this)
            v.post { fit() }
        }
    })
}

/** Google's map in the dark theme. */
private const val NIGHT = """[
{"elementType":"geometry","stylers":[{"color":"#242f3e"}]},
{"elementType":"labels.text.fill","stylers":[{"color":"#a3adbd"}]},
{"elementType":"labels.text.stroke","stylers":[{"color":"#242f3e"}]},
{"featureType":"administrative.locality","elementType":"labels.text.fill","stylers":[{"color":"#e3e8f0"}]},
{"featureType":"poi","elementType":"labels.text.fill","stylers":[{"color":"#c2a98a"}]},
{"featureType":"poi.park","elementType":"geometry","stylers":[{"color":"#263c3f"}]},
{"featureType":"poi.park","elementType":"labels.text.fill","stylers":[{"color":"#7fa98a"}]},
{"featureType":"road","elementType":"geometry","stylers":[{"color":"#38414e"}]},
{"featureType":"road","elementType":"geometry.stroke","stylers":[{"color":"#212a37"}]},
{"featureType":"road","elementType":"labels.text.fill","stylers":[{"color":"#9ca5b3"}]},
{"featureType":"road.highway","elementType":"geometry","stylers":[{"color":"#5b6472"}]},
{"featureType":"transit","elementType":"geometry","stylers":[{"color":"#2f3948"}]},
{"featureType":"water","elementType":"geometry","stylers":[{"color":"#17263c"}]},
{"featureType":"water","elementType":"labels.text.fill","stylers":[{"color":"#6f8098"}]}
]"""

private fun latLng(p: MapParts.Point) = LatLng(p.latitude, p.longitude)

/** A colour of [MapParts.COLORS] that reads on the light and the dark map, with white on it. */
private fun argb(color: String): Int = when (color) {
    "orange" -> 0xFFC75B00.toInt()
    "yellow" -> 0xFF8A6D00.toInt()
    "green" -> 0xFF1B7F3B.toInt()
    "blue" -> 0xFF1967D2.toInt()
    "purple" -> 0xFF8430CE.toInt()
    else -> 0xFFC5221F.toInt()
}

/** A pin with its tip at the place: [badge] in its head, or a dot. */
private fun pin(badge: String, color: Int, density: Float): Bitmap {
    val r = 16 * density
    val edge = 2 * density
    val bitmap = Bitmap.createBitmap((2 * (r + edge)).toInt(), (2 * r + 12 * density + edge).toInt(), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val cx = bitmap.width / 2f
    val cy = r + edge
    val shape = Path().apply {
        addCircle(cx, cy, r, Path.Direction.CW)
        op(
            Path().apply { moveTo(cx - 0.62f * r, cy + 0.72f * r); lineTo(cx, bitmap.height.toFloat()); lineTo(cx + 0.62f * r, cy + 0.72f * r); close() },
            Path.Op.UNION,
        )
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.color = color
    canvas.drawPath(shape, paint)
    paint.color = android.graphics.Color.WHITE
    canvas.drawPath(shape, Paint(paint).apply { style = Paint.Style.STROKE; strokeWidth = edge })
    if (badge.isEmpty()) canvas.drawCircle(cx, cy, 0.36f * r, paint)
    else {
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        paint.textSize = 17 * density
        val width = paint.measureText(badge)
        if (width > 1.6f * r) paint.textSize *= 1.6f * r / width
        canvas.drawText(badge, cx, cy - (paint.ascent() + paint.descent()) / 2, paint)
    }
    return bitmap
}
