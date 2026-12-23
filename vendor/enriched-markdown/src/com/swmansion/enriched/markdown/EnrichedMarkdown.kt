@file:OptIn(InternalPluginApi::class)

package com.swmansion.enriched.markdown

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import androidx.annotation.VisibleForTesting
import com.swmansion.enriched.markdown.parser.MarkdownASTNode
import com.swmansion.enriched.markdown.parser.Md4cFlags
import com.swmansion.enriched.markdown.parser.Parser
import com.swmansion.enriched.markdown.plugin.InternalPluginApi
import com.swmansion.enriched.markdown.plugin.MarkdownPlugin
import com.swmansion.enriched.markdown.plugin.PluginEvent
import com.swmansion.enriched.markdown.plugin.PluginEventSink
import com.swmansion.enriched.markdown.plugin.PluginSnapshot
import com.swmansion.enriched.markdown.segments.CodeBlockContainerView
import com.swmansion.enriched.markdown.segments.ContainerNodeView
import com.swmansion.enriched.markdown.segments.MarkdownSegmentRenderer
import com.swmansion.enriched.markdown.segments.RenderedSegment
import com.swmansion.enriched.markdown.segments.SegmentViewConfig
import com.swmansion.enriched.markdown.segments.SegmentViewCreators
import com.swmansion.enriched.markdown.segments.SegmentViewFactory
import com.swmansion.enriched.markdown.segments.TableContainerView
import com.swmansion.enriched.markdown.segments.splitASTIntoSegments
import com.swmansion.enriched.markdown.spoiler.SpoilerOverlay
import com.swmansion.enriched.markdown.styles.StyleConfig
import com.swmansion.enriched.markdown.utils.text.interaction.TaskListHitTestResult
import com.swmansion.enriched.markdown.utils.text.interaction.TaskListTapUtils
import com.swmansion.enriched.markdown.utils.text.interaction.TaskListToggleUtils
import com.swmansion.enriched.markdown.utils.text.view.SelectionMenuConfig
import com.swmansion.enriched.markdown.utils.text.view.applySelectionColors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

class EnrichedMarkdown(
  context: Context,
) : ContainerNodeView(context) {
  private val parser = Parser.shared
  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile private var currentRenderId = 0L

  var markdownStyle: StyleConfig = StyleConfig.default(context)
    private set

  /**
   * The markdown last handed to [setMarkdownContent]. Setting the same string
   * again is a no-op, so checkbox toggles survive a caller that re-supplies
   * its unchanged source on every recomposition; a different string wins and
   * drops them.
   */
  private var baseMarkdown: String = ""

  /** Checked states set by checkbox taps since [baseMarkdown] was last set, keyed by task index. */
  private val taskListToggles = mutableMapOf<Int, Boolean>()

  /** The markdown this view renders: [baseMarkdown] with those toggles applied. */
  val currentMarkdown: String
    get() = TaskListToggleUtils.applyCheckedStates(baseMarkdown, taskListToggles)

  var options: MarkdownOptions = MarkdownOptions.Default
    private set

  /** Whether fenced code blocks wrap long lines or scroll them. */
  var codeBlockLayout: CodeBlockLayout = CodeBlockLayout.Wrapping
    private set

  /** How unrevealed `||spoiler||` text is concealed. */
  var spoilerOverlay: SpoilerOverlay = SpoilerOverlay.Particles()
    private set

  private var plugins: List<MarkdownPlugin> = emptyList()

  /** What the [setPlugins] plugins registered, as the render path takes it. */
  @InternalPluginApi
  var pluginSnapshot: PluginSnapshot = PluginSnapshot.EMPTY
    private set

  private var imageRequestHeaders: Map<String, String> = emptyMap()
  private var admonitionTitles: AdmonitionTitles = AdmonitionTitles.Default
  private var selectionColor: Int? = null
  private var selectionHandleColor: Int? = null
  private var isSelectable = true
  private var selectionMenuConfig = SelectionMenuConfig()
  private var enableTaskListItemToggle = true

  private var onLinkPressCallback: ((String) -> Unit)? = null
  private var onLinkLongPressCallback: ((String) -> Unit)? = null
  private var onTaskListItemPressCallback: ((TaskListItemToggle) -> Unit)? = null
  private var onCodeBlockCopyCallback: ((CodeBlockCopy) -> Unit)? = null
  private var onPluginEventCallback: ((PluginEvent) -> Unit)? = null

  /** Events already reported, kept while the markdown only grows (streaming) and bounded in size. */
  private val reportedPluginEvents =
    object : LinkedHashMap<PluginEvent, Unit>() {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PluginEvent, Unit>?): Boolean = size > MAX_REPORTED_PLUGIN_EVENTS
    }

  /** Bumped with every clear of [reportedPluginEvents], so events from a superseded render are dropped. */
  private var pluginEventGeneration = 0

  private val pluginEventSink = PluginEventSink { event -> onMainThread { deliverPluginEvent(event) } }

  private class PendingSegments(
    val renderId: Long,
    val markdown: String,
    val segments: List<RenderedSegment>,
  )

  private var pendingSegments: PendingSegments? = null
  private var needsSegmentReset = false
  private val arrivals = TextArrivals(this)
  private val renderGuard = SegmentRenderGuard { message, error -> Log.e(TAG, message, error) }

  /** Prism: told of each layout this view or a child asks for, as Compose can lose one (AssistantMarkdown.kt). */
  var onLayoutRequest: (() -> Unit)? = null

  init {
    segmentViewFactory = RootFactory()
  }

  override fun requestLayout() {
    super.requestLayout()
    onLayoutRequest?.invoke()
  }

  fun setMarkdownContent(markdown: String) {
    if (baseMarkdown == markdown) return
    // Streaming appends; anything else is a new document.
    if (!markdown.startsWith(baseMarkdown)) forgetReportedPluginEvents()
    baseMarkdown = markdown
    // A checkbox tap mutates the child's spannable in place, leaving the segment
    // signature on the pre-tap AST. Dropping those toggles here can therefore land
    // on an identical signature - a source that differs only outside the AST, say -
    // and the reconciler would keep showing the toggled state.
    if (taskListToggles.isNotEmpty()) needsSegmentReset = true
    taskListToggles.clear()
    scheduleRender()
  }

  fun setMarkdown(content: String) = setMarkdownContent(content)

  fun setMarkdownStyle(style: StyleConfig) {
    if (markdownStyle == style) return
    markdownStyle = style
    // The segment signature is derived from AST nodes only, so a style-only
    // change leaves it unchanged; without this the reconciler would reuse the
    // old, unrestyled views instead of rebuilding them.
    needsSegmentReset = true
    scheduleRenderIfNeeded()
  }

  /**
   * Sets HTTP headers attached to remote image requests, e.g. a `Referer`
   * required by CDN hotlink protection or an `Authorization` token.
   * Headers participate in image cache identity, so the same URL requested
   * with different headers is fetched and cached separately.
   */
  fun setImageRequestHeaders(headers: Map<String, String>) {
    if (imageRequestHeaders == headers) return
    imageRequestHeaders = headers
    needsSegmentReset = true
    scheduleRenderIfNeeded()
  }

  /** Renames or translates the GitHub alert titles; a title too wide for the callout ends in an ellipsis. */
  fun setAdmonitionTitles(titles: AdmonitionTitles) {
    if (admonitionTitles == titles) return
    admonitionTitles = titles
    needsSegmentReset = true
    scheduleRenderIfNeeded()
  }

  /**
   * The plugins this view renders with; none by default. Lists compare by value, so passing an
   * equal list is a no-op.
   */
  fun setPlugins(plugins: List<MarkdownPlugin>) {
    if (this.plugins == plugins) return
    this.plugins = plugins
    pluginSnapshot = PluginSnapshot.of(*plugins.toTypedArray())
    needsSegmentReset = true // plugins change how nodes render, which the AST-based signatures don't capture
    scheduleRenderIfNeeded()
  }

  fun setOptions(options: MarkdownOptions) {
    if (this.options == options) return
    this.options = options
    scheduleRenderIfNeeded()
  }

  /** A switch re-splits the document, and the changed segments' signatures rebuild their views. */
  fun setCodeBlockLayout(layout: CodeBlockLayout) {
    if (codeBlockLayout == layout) return
    codeBlockLayout = layout
    scheduleRenderIfNeeded()
  }

  fun setOnLinkPressCallback(callback: ((String) -> Unit)?) {
    onLinkPressCallback = callback
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.onLinkPressCallback = callback
    }
    segmentViews.filterIsInstance<TableContainerView>().forEach {
      it.onLinkPress = callback
    }
  }

  fun setOnLinkLongPressCallback(callback: ((String) -> Unit)?) {
    onLinkLongPressCallback = callback
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.onLinkLongPressCallback = callback
    }
    segmentViews.filterIsInstance<TableContainerView>().forEach {
      it.onLinkLongPress = callback
    }
  }

  /** Called after a tap on a task-list checkbox has toggled the item. */
  fun setOnTaskListItemPressCallback(callback: ((TaskListItemToggle) -> Unit)?) {
    onTaskListItemPressCallback = callback
  }

  /**
   * Called after a code block's code is copied, by its copy button or its long-press Copy; not
   * for Copy as Markdown. Only [CodeBlockLayout.Scrollable] blocks have either.
   */
  fun setOnCodeBlockCopyCallback(callback: ((CodeBlockCopy) -> Unit)?) {
    onCodeBlockCopyCallback = callback
    segmentViews.filterIsInstance<CodeBlockContainerView>().forEach {
      it.onCodeBlockCopy = callback
    }
  }

  /**
   * Called when a plugin reports an event for this view, e.g. a LaTeX expression that failed to
   * render and fell back to its raw source. Fires once per distinct event until the markdown is
   * replaced (rather than appended to) or the view is recycled via [prepareForViewReuse].
   */
  fun setOnPluginEventCallback(callback: ((PluginEvent) -> Unit)?) {
    onPluginEventCallback = callback
  }

  /** The sink for one render's events, which the render thread may post after the document it rendered is gone. */
  @VisibleForTesting
  internal fun renderPluginEventSink(): PluginEventSink {
    val generation = pluginEventGeneration
    return PluginEventSink { event ->
      onMainThread { if (generation == pluginEventGeneration) deliverPluginEvent(event) }
    }
  }

  // Plugins emit from the render thread (renderPayload, node renderers) and from the main
  // thread (their views), so everything is funnelled onto the main thread: the dedup set and
  // the callback then live on one thread and need no locking of their own.
  private fun onMainThread(block: () -> Unit) {
    if (Looper.myLooper() === mainHandler.looper) {
      block()
    } else {
      mainHandler.post(block)
    }
  }

  private fun deliverPluginEvent(event: PluginEvent) {
    if (reportedPluginEvents.put(event, Unit) == null) {
      onPluginEventCallback?.invoke(event)
    }
  }

  private fun forgetReportedPluginEvents() {
    reportedPluginEvents.clear()
    pluginEventGeneration++
  }

  /**
   * Controls whether tapping a task-list checkbox toggles its checked state.
   * When `false` the tap is fully inert: no visual toggle and no
   * `onTaskListItemPress`. Defaults to `true`. Text selection and links are
   * unaffected.
   */
  fun setEnableTaskListItemToggle(enabled: Boolean) {
    if (enableTaskListItemToggle == enabled) return
    enableTaskListItemToggle = enabled
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.enableTaskListItemToggle = enabled
    }
  }

  /**
   * Prism: whether the markdown is still arriving. While it is, each render parses the core's
   * streaming snapshot of it ([Parser.renderableForStreaming]) instead of the text as it stands.
   */
  var isStreaming: Boolean = false
    private set

  fun setStreaming(streaming: Boolean) {
    if (isStreaming == streaming) return
    isStreaming = streaming
    scheduleRenderIfNeeded()
  }

  fun setAllowTrailingMargin(allow: Boolean) {
    if (trailingMarginEnabled == allow) return
    trailingMarginEnabled = allow
    // Only the container's height and child offsets depend on it, so the
    // rendered segments stay valid and a layout pass is enough.
    requestLayout()
  }

  /** Chooses the overlay that conceals unrevealed spoilers. */
  fun setSpoilerOverlay(overlay: SpoilerOverlay) {
    if (spoilerOverlay == overlay) return
    spoilerOverlay = overlay
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.spoilerOverlay = overlay
    }
  }

  fun setIsSelectable(selectable: Boolean) {
    if (isSelectable == selectable) return
    isSelectable = selectable
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.setIsSelectable(selectable)
    }
  }

  fun setSelectable(selectable: Boolean) = setIsSelectable(selectable)

  fun setOnLinkPressListener(listener: ((String) -> Unit)?) = setOnLinkPressCallback(listener)

  fun setOnLinkLongPressListener(listener: ((String) -> Unit)?) = setOnLinkLongPressCallback(listener)

  fun setOnTaskListItemPressListener(listener: ((TaskListItemToggle) -> Unit)?) = setOnTaskListItemPressCallback(listener)

  fun setOnCodeBlockCopyListener(listener: ((CodeBlockCopy) -> Unit)?) = setOnCodeBlockCopyCallback(listener)

  fun setOnPluginEventListener(listener: ((PluginEvent) -> Unit)?) = setOnPluginEventCallback(listener)

  fun setSelectionColor(color: Int?) {
    if (selectionColor == color) return
    selectionColor = color
    applySelectionColorsToSegments()
  }

  fun setSelectionHandleColor(color: Int?) {
    if (selectionHandleColor == color) return
    selectionHandleColor = color
    applySelectionColorsToSegments()
  }

  fun setSelectionMenuConfig(config: SelectionMenuConfig) {
    if (selectionMenuConfig == config) return
    selectionMenuConfig = config
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.selectionMenuConfig = config
    }
    segmentViews.filterIsInstance<TableContainerView>().forEach {
      it.selectionMenuConfig = config
    }
    segmentViews.filterIsInstance<CodeBlockContainerView>().forEach {
      it.selectionMenuConfig = config
    }
  }

  private fun applySelectionColorsToSegments() {
    segmentViews.filterIsInstance<EnrichedMarkdownInternalText>().forEach {
      it.applySelectionColors(selectionColor, selectionHandleColor)
    }
  }

  /**
   * Resets transient state when this view is recycled in a Compose [AndroidView] pool.
   */
  fun prepareForViewReuse() {
    ++currentRenderId
    pendingRender.set(null)
    onRenderResult = null
    onLayoutRequest = null
    setOnLinkPressCallback(null)
    setOnLinkLongPressCallback(null)
    setOnTaskListItemPressCallback(null)
    setOnCodeBlockCopyCallback(null)
    setOnPluginEventCallback(null)
    setEnableTaskListItemToggle(true)
    setSpoilerOverlay(SpoilerOverlay.Particles())
    setAllowTrailingMargin(false)
    setMarkdownContent("")
    setPlugins(emptyList())
    taskListToggles.clear()
    forgetReportedPluginEvents()
    pendingSegments = null
    renderGuard.reset()
    applySegments(emptyList(), reset = true)
    arrivals.reset()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    // The AST, and so the signature, is unchanged by a configuration change, so
    // without this the reconciler would reuse the children and drop the re-render
    // along with the width-dependent state (image bounds) it carries.
    needsSegmentReset = true
    scheduleRenderIfNeeded()
  }

  private fun scheduleRenderIfNeeded() {
    if (baseMarkdown.isNotEmpty()) {
      scheduleRender()
    }
  }

  /**
   * What the render thread does with a parsed document, over this view's style, plugins and code
   * block layout as they are when it is called, so a render keeps the state it was scheduled with.
   */
  @VisibleForTesting
  internal fun segmentRenderer(): (MarkdownASTNode) -> List<RenderedSegment> {
    val style = markdownStyle
    val plugins = pluginSnapshot
    val codeBlockLayout = codeBlockLayout
    val imageRequestHeaders = imageRequestHeaders
    val admonitionTitles = admonitionTitles
    val onPluginEvent = renderPluginEventSink()
    return { ast ->
      MarkdownSegmentRenderer.render(
        splitASTIntoSegments(ast, plugins, codeBlockLayout),
        style,
        context,
        imageRequestHeaders,
        onPluginEvent = onPluginEvent,
        plugins = plugins,
        admonitionTitles = admonitionTitles,
      )
    }
  }

  /** Prism: one render's inputs, as the view's state was when it was scheduled. */
  private class RenderRequest(
    val id: Long,
    val markdown: String,
    val flags: Md4cFlags,
    val streaming: Boolean,
    val renderSegments: (MarkdownASTNode) -> List<RenderedSegment>,
  )

  // Prism: only the newest request waits, and at most one job per view is queued, so a stream's
  // updates coalesce instead of queueing a parse of the whole document each.
  private val pendingRender = AtomicReference<RenderRequest?>(null)
  private val renderQueued = AtomicBoolean(false)

  /**
   * Prism: told on the main thread after each render lands (or fails a deferred measure/layout),
   * with whether the engine rejected the markdown (over the parser's budget, or it could not be
   * parsed, rendered, measured, or laid out) and the exact markdown string of that render.
   */
  var onRenderResult: ((rejected: Boolean, markdown: String) -> Unit)? = null

  private fun scheduleRender() {
    val markdown = currentMarkdown
    val parserFlags = pluginSnapshot.adjustParserFlags(options.toParserFlags())
    val streaming = isStreaming
    val renderSegments = segmentRenderer()

    val renderId = ++currentRenderId
    // Segments rendered while detached are superseded by this render.
    pendingSegments = null

    if (markdown.isEmpty()) {
      pendingRender.set(null)
      landRenderedSegments(emptyList(), renderId, markdown)
      return
    }

    pendingRender.set(RenderRequest(renderId, markdown, parserFlags, streaming, renderSegments))
    if (renderQueued.compareAndSet(false, true)) submitRenderJob()
  }

  private fun submitRenderJob() {
    MarkdownRenderDispatcher.submit(
      owner = this,
      priority = if (isAttachedToWindow) 1 else 0,
      isCancelled = { false },
    ) {
      // The flag is reset first in `finally`, whatever render() or its error handling throws, so a
      // later request always gets a job (MarkdownRenderDispatcher logs what was thrown).
      try {
        val request = pendingRender.getAndSet(null)
        if (request != null && request.id == currentRenderId) render(request)
      } finally {
        renderQueued.set(false)
        // A request that came while this one rendered: another job, behind the other views' work.
        if (pendingRender.get() != null && renderQueued.compareAndSet(false, true)) submitRenderJob()
      }
    }
  }

  private fun render(request: RenderRequest) {
    val renderId = request.id
    fun land(
      segments: List<RenderedSegment>,
      rejected: Boolean,
    ) = mainHandler.post {
      if (renderId == currentRenderId) {
        val applied = landRenderedSegments(segments, renderId, request.markdown)
        if (renderId == currentRenderId) {
          onRenderResult?.invoke(rejected || !applied, request.markdown)
        }
      }
    }
    try {
      val renderable =
        if (request.streaming) parser.renderableForStreaming(request.markdown, request.flags) else request.markdown
      val ast = parser.parseMarkdown(renderable, request.flags)
      if (ast == null) {
        // Blank text (a stream whose start is still held back) is nothing to show, not a rejection.
        land(emptyList(), rejected = renderable.isNotBlank())
        return
      }
      if (renderId != currentRenderId) return
      val renderedSegments = request.renderSegments(ast)
      if (renderId != currentRenderId) return
      land(renderedSegments, rejected = false)
    } catch (e: Throwable) {
      // Errors too (a stack or memory exhausted by a document): the render thread must live on.
      runCatching { Log.e(TAG, "Render failed: ${e.message}", e) }
      land(emptyList(), rejected = true)
    }
  }

  private fun landRenderedSegments(
    renderedSegments: List<RenderedSegment>,
    renderId: Long,
    markdown: String,
  ): Boolean =
    if (isAttachedToWindow) {
      tryApplyRenderedSegments(renderedSegments, renderId, markdown)
    } else {
      pendingSegments = PendingSegments(renderId, markdown, renderedSegments)
      true
    }

  /**
   * Prism: main-thread view creation/layout (tables, text spans, custom segments) can fail on
   * pathological inputs; catch and clear cleanly so the caller can fall back to plain text.
   */
  private fun tryApplyRenderedSegments(
    renderedSegments: List<RenderedSegment>,
    renderId: Long,
    markdown: String,
  ): Boolean =
    renderGuard.runApply(
      renderId = renderId,
      markdown = markdown,
      hasWidth = width > 0,
      hasSegments = renderedSegments.isNotEmpty(),
      clearOnFailure = { clearSegmentsAfterFailure(renderId) },
    ) {
      applyRenderedSegments(renderedSegments)
    }

  private fun clearSegmentsAfterFailure(failedRenderId: Long? = null) {
    needsSegmentReset = true
    if (failedRenderId != null && pendingSegments?.renderId == failedRenderId) {
      pendingSegments = null
    }
    runCatching { applySegments(emptyList(), reset = true) }
    segmentViews.clear()
    segmentSignatures.clear()
    runCatching { if (childCount > 0) removeAllViews() }
    runCatching {
      if (isInLayout) {
        mainHandler.post { requestLayout() }
      } else {
        requestLayout()
      }
    }
  }

  @VisibleForTesting
  internal fun applyRenderedSegments(renderedSegments: List<RenderedSegment>) {
    val reset = needsSegmentReset
    needsSegmentReset = false
    val topologyChanged = applySegments(renderedSegments, reset)
    arrivals.rendered(segmentViews, isStreaming)

    if (width > 0) {
      val heightBefore = computeSegmentsTotalHeight()
      layoutSegments()
      val heightAfter = computeSegmentsTotalHeight()
      if (topologyChanged || heightBefore != heightAfter) requestLayout()
    } else {
      requestLayout()
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    pendingSegments?.let { pending ->
      pendingSegments = null
      if (pending.renderId == currentRenderId &&
        !tryApplyRenderedSegments(pending.segments, pending.renderId, pending.markdown) &&
        pending.renderId == currentRenderId
      ) {
        onRenderResult?.invoke(true, pending.markdown)
      }
    }
  }

  override fun onMeasure(
    widthMeasureSpec: Int,
    heightMeasureSpec: Int,
  ) {
    val installedRenderId = renderGuard.installedRenderId
    renderGuard.runMeasureOrLayout(
      phase = "measure",
      currentRenderId = { currentRenderId },
      clearOnFailure = { clearSegmentsAfterFailure(installedRenderId) },
      onFailureFallback = {
        setMeasuredDimension(
          resolveSize(paddingLeft + paddingRight, widthMeasureSpec),
          resolveSize(paddingTop + paddingBottom, heightMeasureSpec),
        )
      },
      onRenderFailed = { failedMarkdown -> onRenderResult?.invoke(true, failedMarkdown) },
    ) {
      val widthMode = MeasureSpec.getMode(widthMeasureSpec)
      val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
      val width =
        if (widthMode == MeasureSpec.EXACTLY) {
          availableWidth
        } else {
          // wrap_content: children decide the width, capped by the parent's bound when it has one.
          // An UNSPECIFIED parent carries no bound - its size is 0 - so children measure unbounded.
          val childWidthSpec =
            if (widthMode == MeasureSpec.UNSPECIFIED) {
              MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            } else {
              MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST)
            }
          val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
          var desired = 0
          segmentViews.forEach { child ->
            child.measure(childWidthSpec, childHeightSpec)
            desired = max(desired, child.measuredWidth)
          }
          if (widthMode == MeasureSpec.AT_MOST) min(desired, availableWidth) else desired
        }

      measureSegmentChildren(width)
      setMeasuredDimension(width, resolveSize(computeSegmentsTotalHeight(), heightMeasureSpec))
    }
  }

  override fun onLayout(
    changed: Boolean,
    l: Int,
    t: Int,
    r: Int,
    b: Int,
  ) {
    val installedRenderId = renderGuard.installedRenderId
    renderGuard.runMeasureOrLayout(
      phase = "layout",
      currentRenderId = { currentRenderId },
      clearOnFailure = { clearSegmentsAfterFailure(installedRenderId) },
      onRenderFailed = { failedMarkdown -> onRenderResult?.invoke(true, failedMarkdown) },
    ) {
      layoutSegments()
    }
  }

  /**
   * Flips the tapped item's checkbox and its checked-text decoration, then
   * reports the new state. The toggle is view-local — the markdown handed to
   * [setMarkdownContent] is never mutated — so persist it from the callback
   * if it has to survive a new source string.
   */
  private fun toggleTaskListItem(
    view: EnrichedMarkdownInternalText,
    hit: TaskListHitTestResult,
  ) {
    val newChecked = !hit.checked
    taskListToggles[hit.taskIndex] = newChecked

    val toggledInPlace =
      TaskListTapUtils.updateTaskListItemCheckedState(view, hit.span, newChecked, markdownStyle)
    if (toggledInPlace) {
      view.accessibilityHelper.invalidateAccessibilityItems()
    } else {
      // The span is gone, taken by a render that landed mid-gesture. Re-render
      // instead, from a source that now carries the toggle.
      scheduleRender()
    }

    onTaskListItemPressCallback?.invoke(
      TaskListItemToggle(index = hit.taskIndex, checked = newChecked, text = hit.itemText),
    )
  }

  private fun segmentViewConfig(): SegmentViewConfig =
    SegmentViewConfig(
      context = context,
      style = markdownStyle,
      selectable = isSelectable,
      selectionColor = selectionColor,
      selectionHandleColor = selectionHandleColor,
      selectionMenuConfig = selectionMenuConfig,
      enableTaskListItemToggle = enableTaskListItemToggle,
      spoilerOverlay = spoilerOverlay,
      onTaskListItemTap = ::toggleTaskListItem,
      onLinkPress = onLinkPressCallback,
      onLinkLongPress = onLinkLongPressCallback,
      onPluginEvent = pluginEventSink,
      onCodeBlockCopy = onCodeBlockCopyCallback,
    )

  private inner class RootFactory : SegmentViewFactory {
    override fun matchesKind(
      view: View,
      segment: RenderedSegment,
    ): Boolean =
      when (segment) {
        is RenderedSegment.Text -> view is EnrichedMarkdownInternalText
        is RenderedSegment.Table -> view is TableContainerView
        is RenderedSegment.CodeBlock -> view is CodeBlockContainerView
        is RenderedSegment.Custom<*> -> segment.matchesView(view)
      }

    override fun createView(segment: RenderedSegment): View =
      when (segment) {
        is RenderedSegment.Text -> SegmentViewCreators.createTextView(segment, segmentViewConfig())
        is RenderedSegment.Table -> SegmentViewCreators.createTableView(segment, segmentViewConfig())
        is RenderedSegment.CodeBlock -> SegmentViewCreators.createCodeBlockView(segment, segmentViewConfig())
        is RenderedSegment.Custom<*> -> segment.createView(segmentViewConfig())
      }

    override fun updateView(
      view: View,
      segment: RenderedSegment,
    ) {
      when (segment) {
        is RenderedSegment.Text -> SegmentViewCreators.updateTextView(view as EnrichedMarkdownInternalText, segment)
        is RenderedSegment.Table -> SegmentViewCreators.updateTableView(view as TableContainerView, segment, segmentViewConfig())
        is RenderedSegment.CodeBlock -> SegmentViewCreators.updateCodeBlockView(view as CodeBlockContainerView, segment)
        is RenderedSegment.Custom<*> -> segment.updateView(view, segmentViewConfig())
      }
    }
  }

  companion object {
    private const val TAG = "EnrichedMarkdown"
    private const val MAX_REPORTED_PLUGIN_EVENTS = 256
  }
}

/**
 * Prism: guards main-thread segment application and subsequent deferred measurement/layout passes
 * so any exception from view creation, text layout, spans, or tables clears the view cleanly and
 * notifies the host to fall back to plain text instead of crashing. Tracks which render installed
 * the displayed segments so a stale deferred failure from render A can never reject a newer
 * queued render B.
 */
class SegmentRenderGuard(
  private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
  var hasDeferredMeasurement: Boolean = false
    private set

  var failedCurrentRender: Boolean = false
    private set

  var installedRenderId: Long? = null
    private set

  var installedMarkdown: String? = null
    private set

  fun reset() {
    hasDeferredMeasurement = false
    failedCurrentRender = false
    installedRenderId = null
    installedMarkdown = null
  }

  fun runApply(
    renderId: Long,
    markdown: String,
    hasWidth: Boolean,
    hasSegments: Boolean = true,
    clearOnFailure: () -> Unit,
    block: () -> Unit,
  ): Boolean {
    failedCurrentRender = false
    hasDeferredMeasurement = false
    return try {
      block()
      installedRenderId = if (hasSegments) renderId else null
      installedMarkdown = if (hasSegments) markdown else null
      hasDeferredMeasurement = hasSegments && !hasWidth
      true
    } catch (e: Throwable) {
      installedRenderId = null
      installedMarkdown = null
      hasDeferredMeasurement = false
      failedCurrentRender = true
      runCatching { onError("Applying rendered segments failed: ${e.message}", e) }
      runCatching { clearOnFailure() }
      false
    }
  }

  fun runMeasureOrLayout(
    phase: String,
    currentRenderId: () -> Long,
    clearOnFailure: () -> Unit,
    onFailureFallback: () -> Unit = {},
    onRenderFailed: (String) -> Unit,
    block: () -> Unit,
  ): Boolean =
    try {
      block()
      if (phase == "layout") {
        hasDeferredMeasurement = false
      }
      true
    } catch (e: Throwable) {
      val failedRenderId = installedRenderId
      val failedMarkdown = installedMarkdown
      val wasAlreadyFailed = failedCurrentRender
      val isCurrentBeforeClear = failedRenderId != null && failedRenderId == currentRenderId()
      installedRenderId = null
      installedMarkdown = null
      hasDeferredMeasurement = false
      if (isCurrentBeforeClear) {
        failedCurrentRender = true
      }
      runCatching { onError("Segment $phase failed: ${e.message}", e) }
      runCatching { clearOnFailure() }
      runCatching { onFailureFallback() }
      val isCurrentRender = failedRenderId != null && failedRenderId == currentRenderId()
      if (isCurrentBeforeClear && !isCurrentRender && installedRenderId == null) {
        failedCurrentRender = false
      }
      if (!wasAlreadyFailed && isCurrentRender && failedMarkdown != null) {
        onRenderFailed(failedMarkdown)
      }
      false
    }
}
