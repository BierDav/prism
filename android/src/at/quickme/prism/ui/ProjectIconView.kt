// A T3 project's icon as T3 shows it (shared's ProjectLook): the icon chosen
// in T3 (ProjectGlyph), else the favicon of the project's workspace, which
// the workers fetch from T3 (assets.createUrl) and replicate
// (GET /v1/projects/{id}/favicon). Anything else, a project without either
// or a favicon that doesn't load (no such row yet, an SVG Android can't
// decode), draws [fallback]: the app's own generated icon.
//
// Favicons are decoded once per project and revision and kept in memory
// (ProjectFavicons); the replica on the device is their cache on disk.

package at.quickme.prism.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import at.quickme.prism.PrismApi
import at.quickme.prism.shared.ProjectLook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [look]'s icon at [size]; [fallback] (at the same size) where T3 has no
 * icon of its own for it or its favicon doesn't load. A null [look] (a
 * thread without a project) is always [fallback].
 */
@Composable
fun ProjectIconView(
    look: ProjectLook?,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    fallback: @Composable () -> Unit,
) {
    val context = LocalContext.current
    when {
        look == null -> fallback()
        look.icon != null -> ProjectGlyph(look.name, look.icon, modifier, size)
        look.usesFavicon -> {
            var image by remember(look.projectId, look.favicon) {
                mutableStateOf(ProjectFavicons.cached(look.projectId, look.favicon))
            }
            var failed by remember(look.projectId, look.favicon) { mutableStateOf(false) }
            LaunchedEffect(look.projectId, look.favicon) {
                if (image == null) {
                    image = ProjectFavicons.load(context, look.projectId, look.favicon)
                    failed = image == null
                }
            }
            val shown = image
            if (shown != null && !failed) {
                Image(
                    shown, contentDescription = null,
                    modifier = modifier.size(size).clip(RoundedCornerShape(size * 0.22f)),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Box(modifier.size(size), contentAlignment = Alignment.Center) { fallback() }
            }
        }
        else -> fallback()
    }
}

/** Decoded favicons, by project and revision: a few dozen small pictures. */
object ProjectFavicons {
    private val images = LruCache<String, ImageBitmap>(64)
    /** Revisions that didn't load, not asked again until the app restarts. */
    private val missing = HashSet<String>()

    private fun key(projectId: String, revision: String) = "$projectId\u0000$revision"

    fun cached(projectId: String, revision: String): ImageBitmap? = images.get(key(projectId, revision))

    /** The favicon from the replica, decoded; null when there is none or it doesn't decode. */
    suspend fun load(c: Context, projectId: String, revision: String): ImageBitmap? {
        val key = key(projectId, revision)
        images.get(key)?.let { return it }
        if (synchronized(missing) { key in missing }) return null
        val favicon = try {
            PrismApi.call(c) { projectFavicon(projectId) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The replica didn't answer now: asked again next time.
            return null
        }
        val image = favicon?.takeIf { it.revision == revision }?.let { f ->
            withContext(Dispatchers.Default) {
                runCatching { f.bytes() }.getOrNull()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.asImageBitmap()
            }
        }
        // None kept, another revision by now, or not a picture Android decodes (SVG).
        if (image == null) synchronized(missing) { missing += key } else images.put(key, image)
        return image
    }
}
