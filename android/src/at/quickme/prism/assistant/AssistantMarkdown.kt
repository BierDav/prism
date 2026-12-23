// The assistant's Markdown on screen: Software Mansion's enriched-markdown,
// the engine T3 Code's mobile app renders chat with (vendor/enriched-markdown,
// its README.md), in the app's Material colours and type.
//
// The model's text is untrusted. Only web links (http, https) are links, and
// each names its site (its full host) after it unless its text is the URL
// itself or its bare host, and always when either has user info (`a@b`);
// any other link is its text alone. An image is
// never loaded: it shows as a link to it, by its description. Text the
// engine can't take (too large or nested, MarkdownBudget, MD4CParser.hpp) is
// shown as plain text.
//
// What T3 Code's chat renders, this does too: LaTeX (`$…$`, `$$…$$` and
// ```math fences, the engine's math plugin over RaTeX), GitHub alerts
// (`> [!NOTE]` and the other four), `<details>` folds (MarkdownBlocks: a
// tappable summary, the body rendered Markdown), and the raw HTML T3's
// sanitizer lets through: <kbd>, <sub>, <sup>, <br>, <b>, <a href>… as
// their formatting, any other tag's text alone (MD4CParser.cpp's htmlRole).

package at.quickme.prism.assistant

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import at.quickme.prism.assistant.core.MarkdownBlocks
import com.swmansion.enriched.markdown.math.LatexMathPlugin
import com.swmansion.enriched.markdown.math.compose.inlineMath
import com.swmansion.enriched.markdown.math.compose.math
import android.graphics.Color as AndroidColor
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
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
import com.swmansion.enriched.markdown.parser.Parser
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
 *
 * Text the engine can't take is shown as plain text, at most
 * [MarkdownBudget.MAX_CHARS] of it: text over [MarkdownBudget.MAX_CHARS],
 * text the parser rejects (nested or large beyond its budget, MD4CParser.hpp)
 * or fails on, and any text when the native library didn't load.
 */
@Composable
fun AssistantMarkdown(markdown: String, modifier: Modifier = Modifier, streaming: Boolean = false) {
    AssistantMarkdown(markdown, modifier, streaming, depth = 0)
}

/** [markdown] split into its Markdown and its folds (MarkdownBlocks), [depth] folds deep. */
@Composable
private fun AssistantMarkdown(markdown: String, modifier: Modifier, streaming: Boolean, depth: Int) {
    val blocks = remember(markdown, depth) {
        if (depth >= MarkdownBlocks.MAX_DEPTH) listOf(MarkdownBlocks.Block.Markdown(markdown)) else MarkdownBlocks.split(markdown)
    }
    val single = blocks.singleOrNull() as? MarkdownBlocks.Block.Markdown
    if (single != null) {
        EngineMarkdown(remember(single.markdown) { MarkdownBlocks.mathFences(single.markdown) }, modifier, streaming)
        return
    }
    val definitions = remember(markdown) { MarkdownBlocks.definitions(markdown) }
    Column(modifier) {
        blocks.forEachIndexed { i, block ->
            // Only the last block can still be arriving.
            val arriving = streaming && i == blocks.lastIndex
            key(i) {
                when (block) {
                    is MarkdownBlocks.Block.Markdown -> EngineMarkdown(
                        remember(block.markdown, definitions) {
                            MarkdownBlocks.mathFences(MarkdownBlocks.withDefinitions(block.markdown, definitions))
                        },
                        Modifier.fillMaxWidth(),
                        arriving,
                    )
                    is MarkdownBlocks.Block.Details -> MarkdownFold(block.summary, block.open) {
                        AssistantMarkdown(
                            remember(block.body, definitions) { MarkdownBlocks.withDefinitions(block.body, definitions) },
                            Modifier.fillMaxWidth(),
                            arriving,
                            depth + 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A `<details>` fold as T3's app draws one: a row with a chevron and the
 * [summary], between two hairlines, that opens and closes [content] (open
 * at first when the tag said `open`).
 */
@Composable
private fun MarkdownFold(summary: String, initiallyOpen: Boolean, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(initiallyOpen) }
    val colors = MaterialTheme.colorScheme
    val turn by animateFloatAsState(if (expanded) 90f else 0f, label = "fold")
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        HorizontalDivider(color = colors.outlineVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Expand") { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp).rotate(turn),
            )
            Spacer(Modifier.width(8.dp))
            Text(summary, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
        }
        AnimatedVisibility(expanded) {
            Box(Modifier.fillMaxWidth().padding(start = 28.dp, bottom = 8.dp)) { content() }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

/** [markdown] (already through MarkdownBlocks) rendered by the engine. */
@OptIn(InternalPluginApi::class)
@Composable
private fun EngineMarkdown(markdown: String, modifier: Modifier, streaming: Boolean) {
    // The text the engine last rejected: its continuations (a stream) stay plain too.
    var rejected by remember { mutableStateOf<String?>(null) }
    val plain = !MarkdownBudget.accepts(markdown) || rejected?.takeIf { it.isNotEmpty() }?.let { markdown.startsWith(it) } == true
    if (plain) {
        PlainMarkdown(markdown, modifier)
        return
    }
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val density = LocalDensity.current
    val fonts = LocalFontFamilyResolver.current
    val uriHandler = LocalUriHandler.current
    val open by rememberUpdatedState { url: String -> AssistantLinks.web(url)?.let { runCatching { uriHandler.openUri(it) } } }
    val reject by rememberUpdatedState { text: String -> if (text.isNotEmpty() && text == markdown) rejected = text }
    val style = remember(colors, typography) { assistantMarkdownStyle(colors, typography) }
    val requests = remember { LayoutRequests() }
    AndroidView(
        modifier = modifier.layout { measurable, constraints ->
            val p = requests.measure { measurable.measure(constraints) }
            layout(p.width, p.height) { p.place(0, 0) }
        },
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
            requests.of(view)
            view.setOnLinkPressCallback { url -> open(url) }
            view.onRenderResult = { failed, renderedMarkdown -> if (failed) reject(renderedMarkdown) }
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
 * The layouts the view asked for. It renders after its first measure (at
 * height 0), and what lands asks for a layout, which Compose alone may miss:
 * - The view moved before it is measured again (a list scrolling to its end
 *   as the answer comes) has Android forget the request, and measuring it
 *   then gives the size from before: the answer stayed empty.
 * - Only the main pass measures again, not the lookahead (the overlay's
 *   SharedTransitionLayout), whose sizes a lazy list there goes by: the end
 *   of a long answer was cut off.
 * So both passes read [asked], and the view is measured anew after each.
 */
private class LayoutRequests {
    private var view: EnrichedMarkdown? = null
    private var count = 0
    private val asked = mutableIntStateOf(0)
    private var measured = 0
    private var measuring = false

    fun of(view: EnrichedMarkdown) {
        this.view = view
        // Measuring asks too (Compose sets the view's minimum width then): that measure is the answer, and counting it never ended.
        view.onLayoutRequest = { if (!measuring) asked.intValue = ++count }
    }

    /** [measure]s the view, anew when it asked for a layout since. */
    fun <T> measure(measure: () -> T): T {
        val now = asked.intValue
        if (now != measured) {
            measured = now
            view?.forceLayout()
            // Compose's holder around it, which it measures.
            (view?.parent as? View)?.forceLayout()
        }
        measuring = true
        return try {
            measure()
        } finally {
            measuring = false
        }
    }
}

/** The text the engine is given at all; past it, [PlainMarkdown]. */
internal object MarkdownBudget {
    /**
     * The longest text the engine parses (a long answer is a few thousand
     * characters), and the most of a text [PlainMarkdown] shows: an answer
     * the parser rejects within it (too deep, too many nodes) shows whole.
     */
    const val MAX_CHARS = 100_000

    /** Whether [markdown] goes to the engine: short enough, and its library loaded. */
    fun accepts(markdown: String): Boolean = markdown.length <= MAX_CHARS && Parser.isAvailable

    /** What [PlainMarkdown] shows of [markdown]: all of it up to [MAX_CHARS]. */
    fun plain(markdown: String): String =
        if (markdown.length <= MAX_CHARS) markdown else markdown.take(MAX_CHARS).trimEnd() + "…"
}

/** [markdown] as plain, selectable text, cut at [MarkdownBudget.MAX_CHARS]: what the engine couldn't take. */
@Composable
private fun PlainMarkdown(markdown: String, modifier: Modifier) {
    val shown = remember(markdown) { MarkdownBudget.plain(markdown) }
    SelectionContainer(modifier) {
        Text(shown, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * The engine's options as T3's app sets them: CommonMark, GitHub's tables,
 * task lists, strikethrough, bare-URL links, alerts (`> [!NOTE]`) and
 * Windows paths that keep their backslashes; LaTeX comes with its plugin.
 */
private val OPTIONS = MarkdownOptions(admonitions = true, preserveWindowsPaths = true)

/** The link rules, and LaTeX (`$…$`, `$$…$$`) drawn by RaTeX: the plugin turns the parser's math on. */
private val PLUGINS: List<MarkdownPlugin> = listOf(AssistantLinks, LatexMathPlugin.Default)

/**
 * The Material style, resolved once per scheme, type and density: every
 * answer on screen shares one (immutable, so background render workers and
 * table cells never interfere; the engine compares styles by value, so an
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
        // Display math as T3's app sets it: the body's size and colour, no box of its own.
        math {
            fontSize = type.bodyLarge.fontSize
            color = colors.onSurface
            backgroundColor = Color.Transparent
            padding = 8.dp
            marginTop = 4.dp
            marginBottom = 12.dp
        }
        inlineMath { color = colors.onSurface }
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

    /** The host of [url], in lower case, or null. */
    fun host(url: String): String? = runCatching { URI(url.trim()).host }.getOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * What a link to [target] labelled [label] names after its label: the
     * target's full host, unless the label is the target itself (ignoring
     * case and a trailing `/`) or its bare host. Always when either one has
     * user info: `https://paypal.com@evil.example` is evil.example's. A
     * label that merely mentions a site proves nothing: "paypal.com" may
     * link to paypal.com.evil.example.
     */
    fun site(label: String, target: String): String? {
        val host = host(target) ?: return null
        if (hasUserInfo(target) || hasUserInfo(label)) return host
        val shown = label.trim().removeSuffix("/").lowercase()
        return if (shown == target.trim().removeSuffix("/").lowercase() || shown == host) null else host
    }

    /** Whether [url] (or a label written like one) has user info: an `@` before its path. */
    private fun hasUserInfo(url: String): Boolean =
        '@' in url.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')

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
            val site = site(builder.subSequence(start, end).toString(), target) ?: return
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
