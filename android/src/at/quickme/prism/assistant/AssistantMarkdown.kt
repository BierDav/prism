// The assistant's Markdown on screen: Software Mansion's enriched-markdown,
// the engine T3 Code's mobile app renders chat with (vendor/enriched-markdown,
// its README.md), in the app's Material colours and type.
//
// The model's text is untrusted. Only web links (http, https) are links, and
// each names its site after it unless its text already does; any other link
// is its text alone. An image is never loaded: it shows as a link to it, by
// its description. Raw HTML stays text (the engine has no HTML renderer).

package at.quickme.prism.assistant

import android.content.Context
import android.graphics.Color as AndroidColor
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.swmansion.enriched.markdown.EnrichedMarkdown
import com.swmansion.enriched.markdown.MarkdownOptions
import com.swmansion.enriched.markdown.compose.MarkdownStyle
import com.swmansion.enriched.markdown.compose.material3.materialMarkdownStyle
import com.swmansion.enriched.markdown.parser.MarkdownASTNode
import com.swmansion.enriched.markdown.plugin.InternalPluginApi
import com.swmansion.enriched.markdown.plugin.MarkdownPlugin
import com.swmansion.enriched.markdown.plugin.PluginRegistry
import com.swmansion.enriched.markdown.renderer.NodeRenderer
import com.swmansion.enriched.markdown.renderer.RendererConfig
import com.swmansion.enriched.markdown.renderer.RendererFactory
import com.swmansion.enriched.markdown.spans.LinkSpan
import com.swmansion.enriched.markdown.spoiler.SpoilerOverlay
import java.net.URI

/**
 * [markdown] rendered by enriched-markdown: selectable, links opened in the
 * browser. [streaming] while it is still arriving: the engine's streaming
 * session repairs its unfinished end (an open `**`, a half-written link or
 * table row), and each update re-renders only the blocks that changed.
 */
@OptIn(InternalPluginApi::class)
@Composable
fun AssistantMarkdown(markdown: String, modifier: Modifier = Modifier, streaming: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val density = LocalDensity.current
    val fonts = LocalFontFamilyResolver.current
    val uriHandler = LocalUriHandler.current
    val open by rememberUpdatedState { url: String -> AssistantLinks.web(url)?.let { runCatching { uriHandler.openUri(it) } } }
    val style = remember(colors, typography) { assistantMarkdownStyle(colors, typography) }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            EnrichedMarkdown(context).apply {
                setPlugins(PLUGINS)
                setOptions(OPTIONS)
                // `||spoiler||` text under a still cover, not animated particles.
                setSpoilerOverlay(SpoilerOverlay.Solid())
                setEnableTaskListItemToggle(false)
                setIsSelectable(true)
            }
        },
        update = { view ->
            view.setOnLinkPressCallback { url -> open(url) }
            view.setPlugins(PLUGINS)
            view.setOptions(OPTIONS)
            view.setEnableTaskListItemToggle(false)
            view.setIsSelectable(true)
            view.setMarkdownStyle(StyleCache.resolve(style, view.context, density, fonts))
            view.setSelectionColor(colors.primary.copy(alpha = 0.35f).toArgb())
            view.setSelectionHandleColor(colors.primary.toArgb())
            view.setStreaming(streaming)
            view.setMarkdownContent(markdown)
        },
        onReset = { view -> view.prepareForViewReuse() },
        onRelease = { view -> view.prepareForViewReuse() },
    )
}

/**
 * The engine's options as T3's app sets them: CommonMark, GitHub's tables,
 * task lists, strikethrough, bare-URL links and alerts (`> [!NOTE]`).
 */
private val OPTIONS = MarkdownOptions(admonitions = true)

private val PLUGINS: List<MarkdownPlugin> = listOf(AssistantLinks)

/**
 * The Material style, resolved once per scheme, type and density: every
 * answer on screen shares one (the engine compares styles by value, so an
 * equal one re-renders nothing).
 */
@OptIn(InternalPluginApi::class)
private object StyleCache {
    private var key: List<Any>? = null
    private var config: com.swmansion.enriched.markdown.styles.StyleConfig? = null

    fun resolve(
        style: MarkdownStyle,
        context: Context,
        density: androidx.compose.ui.unit.Density,
        fonts: FontFamily.Resolver,
    ): com.swmansion.enriched.markdown.styles.StyleConfig {
        val k = listOf(style, density, fonts, context.resources.configuration.fontScale)
        config?.let { if (key == k) return it }
        return style.resolveStyleConfig(context, density, fonts).also { key = k; config = it }
    }
}

/** enriched-markdown's Material style ([materialMarkdownStyle]) in the app's type, with the old transcript's spacing and code blocks. */
internal fun assistantMarkdownStyle(colors: ColorScheme, type: Typography): MarkdownStyle =
    materialMarkdownStyle(colors).merge {
        paragraph {
            fontSize = type.bodyLarge.fontSize
            lineHeight = type.bodyLarge.lineHeight
            color = colors.onSurface
            marginBottom = 8.dp
        }
        for ((level, heading) in listOf(
            1 to type.titleLarge, 2 to type.titleMedium, 3 to type.titleSmall,
            4 to type.titleSmall, 5 to type.titleSmall, 6 to type.titleSmall,
        )) {
            val block: com.swmansion.enriched.markdown.compose.patches.HeadingStyleScope.() -> Unit = {
                fontSize = heading.fontSize
                lineHeight = heading.lineHeight
                fontWeight = heading.fontWeight
                marginBottom = 6.dp
            }
            when (level) {
                1 -> h1(block)
                2 -> h2(block)
                3 -> h3(block)
                4 -> h4(block)
                5 -> h5(block)
                else -> h6(block)
            }
        }
        list {
            fontSize = type.bodyLarge.fontSize
            lineHeight = type.bodyLarge.lineHeight
            marginBottom = 8.dp
        }
        link {
            color = colors.primary
            textDecoration = TextDecoration.Underline
        }
        code {
            color = colors.onSurface
            backgroundColor = colors.surfaceContainerHigh
            borderColor = colors.surfaceContainerHigh
        }
        codeBlock {
            fontSize = type.bodyMedium.fontSize
            lineHeight = type.bodyMedium.lineHeight
            fontFamily = FontFamily.Monospace
            color = colors.onSurface
            backgroundColor = colors.surfaceContainerHigh
            borderColor = colors.surfaceContainerHigh
            cornerRadius = 12.dp
            padding = 12.dp
            marginBottom = 8.dp
        }
        table {
            fontSize = type.bodyMedium.fontSize
            lineHeight = type.bodyMedium.lineHeight
        }
    }

/**
 * The engine's plugin that keeps the model's links honest: only web links
 * are links, each followed by its site unless its text names it, and images
 * are links to them instead of pictures, so no text the model writes makes
 * the phone fetch anything by itself.
 */
@OptIn(InternalPluginApi::class)
internal object AssistantLinks : MarkdownPlugin {
    override val id: String = "at.quickme.prism.assistant-links"

    override fun install(registry: PluginRegistry) {
        registry.registerNodeRenderer(MarkdownASTNode.NodeType.Link) { _, _ -> Renderer(image = false) }
        registry.registerNodeRenderer(MarkdownASTNode.NodeType.Image) { _, _ -> Renderer(image = true) }
    }

    /** [url] when it is a web link (http or https with a host), else null. */
    fun web(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        return if (uri.host.isNullOrEmpty()) null else url.trim()
    }

    /** The site [url] names after its text: its host, without "www.". */
    fun site(url: String): String? = runCatching { URI(url.trim()).host }.getOrNull()?.removePrefix("www.")?.takeIf { it.isNotEmpty() }

    private class Renderer(private val image: Boolean) : NodeRenderer {
        override fun render(
            node: MarkdownASTNode,
            builder: SpannableStringBuilder,
            onLinkPress: ((String) -> Unit)?,
            onLinkLongPress: ((String) -> Unit)?,
            factory: RendererFactory,
        ) {
            val url = node.getAttribute("url").orEmpty()
            val target = web(url)
            val start = builder.length
            factory.renderChildren(node, builder, onLinkPress, onLinkLongPress)
            // A link or image without text shows as where it points.
            if (builder.length == start) builder.append(if (image && target != null) "image" else url)
            if (target == null) return
            val end = builder.length
            val blockStyle = factory.blockStyleContext.requireBlockStyle()
            builder.setSpan(
                LinkSpan(target, onLinkPress, onLinkLongPress, factory.styleCache, blockStyle, factory.context),
                start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            val site = site(target) ?: return
            if (builder.subSequence(start, end).contains(site, ignoreCase = true)) return
            val siteStart = builder.length
            builder.append(" (").append(site).append(')')
            val color = factory.styleCache.linkColor
            builder.setSpan(
                ForegroundColorSpan(AndroidColor.argb(179, AndroidColor.red(color), AndroidColor.green(color), AndroidColor.blue(color))),
                siteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }
}
