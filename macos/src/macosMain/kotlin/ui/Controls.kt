// The controls that the popout, the dialogs and the panels share.

package at.quickme.prism.mac.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.epochNow
import at.quickme.prism.mac.visible
import at.quickme.prism.mac.visibleLines
import kotlinx.coroutines.delay

@Composable
fun Label(
    text: String,
    style: TextStyle = Type.body,
    color: Color = colors.primary,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    align: TextAlign? = null,
) {
    BasicText(text, modifier, style.copy(color = color, textAlign = align ?: TextAlign.Unspecified), maxLines = maxLines, overflow = overflow)
}

/** Text that the owner can select and copy. */
@Composable
fun SelectableLabel(text: String, style: TextStyle, color: Color = colors.primary, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    SelectionContainer(modifier) { Label(text, style, color, maxLines = maxLines) }
}

/** A symbol in front of text. */
@Composable
fun SymbolLabel(
    text: String,
    symbol: String,
    style: TextStyle = Type.caption,
    color: Color = colors.secondary,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    Row(modifier, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        Symbol(symbol, style.fontSize.value.dp, color)
        Label(text, style, color, maxLines = maxLines)
    }
}

@Composable
fun Warning(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    SymbolLabel(text, "exclamationmark.triangle.fill", Type.caption, colors.orange, modifier, maxLines)

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) = Label(text, Type.section, colors.secondary, modifier, maxLines = 1)

/** A list's title and how many it has. */
@Composable
fun SectionHeading(title: String, count: Int = 0, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 3.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        SectionLabel(title)
        if (count > 0) Label("$count", Type.caption.semibold.tabular, colors.tertiary)
        Box(Modifier.weight(1f))
        trailing()
    }
}

@Composable
fun Separator(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(1.dp).background(colors.separator))

@Composable
fun InteractionSource.isHovered(): Boolean = collectIsHoveredAsState().value

/** What a control does, for VoiceOver. AppKit shows it when the pointer rests on the control. */
fun Modifier.tip(text: String): Modifier = composed {
    val tips = LocalTips.current
    val interaction = remember { MutableInteractionSource() }
    val isHovered = interaction.isHovered()
    LaunchedEffect(isHovered, text) { tips(if (isHovered) text else null) }
    hoverable(interaction).semantics { contentDescription = text }
}

/** The capsule of a button, in the size of the dialogs or the smaller one of the popout. */
@Composable
fun PillButton(
    onClick: () -> Unit,
    text: String,
    modifier: Modifier = Modifier,
    symbol: String? = null,
    isCompact: Boolean = false,
    isEnabled: Boolean = true,
    width: Dp? = null,
    tint: Color? = null,
    fill: Color? = null,
    trailing: @Composable () -> Unit = {},
) {
    val interaction = remember { MutableInteractionSource() }
    val isHovered = interaction.isHovered() && isEnabled
    val isPressed by interaction.collectIsPressedAsState()
    val style = (if (isCompact) Type.callout else Type.body).medium
    val ink = tint ?: if (fill != null) Color.White else colors.primary
    Row(
        modifier
            .alpha(if (!isEnabled) 0.5f else if (isPressed) 0.6f else 1f)
            .then(if (width != null) Modifier.width(width) else Modifier)
            .height(if (isCompact) 24.dp else 30.dp)
            .background(fill ?: colors.fill, CircleShape)
            .background(colors.primary.copy(alpha = if (isHovered) 0.07f else 0f), CircleShape)
            .border(1.dp, if (isHovered) colors.primary.copy(alpha = 0.22f) else colors.separator, CircleShape)
            .clickable(interaction, null, isEnabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (isCompact) 10.dp else 16.dp),
        Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        if (symbol != null) Symbol(symbol, style.fontSize.value.dp, ink)
        Label(text, style, ink, maxLines = 1)
        trailing()
    }
}

/** The small capsule around chips such as "Open in T3". */
@Composable
fun Chip(isHovered: Boolean, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.height(20.dp)
            .background(colors.fill, CircleShape)
            .background(colors.primary.copy(alpha = if (isHovered) 0.07f else 0f), CircleShape)
            .border(1.dp, if (isHovered) colors.primary.copy(alpha = 0.22f) else colors.separator, CircleShape)
            .padding(horizontal = 8.dp),
        Arrangement.spacedBy(4.dp), Alignment.CenterVertically, content = content,
    )
}

@Composable
fun ChipButton(onClick: () -> Unit, text: String, symbol: String, isEnabled: Boolean = true, tip: String = text) {
    val interaction = remember { MutableInteractionSource() }
    Chip(
        interaction.isHovered() && isEnabled,
        Modifier.alpha(if (isEnabled) 1f else 0.5f).tip(tip).clickable(interaction, null, isEnabled, role = Role.Button, onClick = onClick),
    ) {
        Symbol(symbol, 10.dp, colors.primary)
        Label(text, Type.caption.medium, maxLines = 1)
    }
}

/** A symbol that is a button, with what it does for VoiceOver and the pointer. */
@Composable
fun SymbolButton(
    onClick: () -> Unit,
    symbol: String,
    tip: String,
    modifier: Modifier = Modifier,
    size: Dp = 12.dp,
    tint: Color = colors.secondary,
    isEnabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val isHovered = interaction.isHovered() && isEnabled
    Box(
        modifier.size(20.dp).alpha(if (isEnabled) 1f else 0.4f)
            .background(colors.primary.copy(alpha = if (isHovered) 0.08f else 0f), RoundedCornerShape(5.dp))
            .tip(tip).clickable(interaction, null, isEnabled, role = Role.Button, onClick = onClick),
        Alignment.Center,
    ) { Symbol(symbol, size, if (isHovered) colors.primary else tint) }
}

/** Text that is a button, as the borderless ones of AppKit. */
@Composable
fun TextButton(onClick: () -> Unit, text: String, tip: String = text, color: Color = colors.accent) {
    Label(text, Type.caption.medium, color, Modifier.tip(tip).clickable(role = Role.Button, onClick = onClick).padding(2.dp))
}

/** A row that lights up under the pointer and stays lit while it is open. */
@Composable
fun HoverRow(modifier: Modifier = Modifier, isOpen: Boolean = false, content: @Composable ColumnScope.(isHovered: Boolean) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val isHovered = interaction.isHovered()
    val shade = if (isOpen) 0.05f else if (isHovered) 0.04f else 0f
    Column(modifier.fillMaxWidth().background(colors.primary.copy(alpha = shade)).hoverable(interaction)) { content(isHovered) }
}

/** Content that a row opens and closes. */
@Composable
fun Reveal(isOpen: Boolean, content: @Composable () -> Unit) {
    val motion = tween<IntSize>(220)
    AnimatedVisibility(
        isOpen, enter = expandVertically(motion, Alignment.Top) + fadeIn(tween(220)), exit = shrinkVertically(motion, Alignment.Top) + fadeOut(tween(120)),
    ) { content() }
}

/** Points down while the row is open. */
@Composable
fun Chevron(isOpen: Boolean) {
    val turn by animateFloatAsState(if (isOpen) 90f else 0f, tween(220))
    Symbol("chevron.right", 9.dp, colors.tertiary, Modifier.rotate(turn), FontWeight.SemiBold)
}

/** What fills a tab that has nothing to list. */
@Composable
fun EmptyState(title: String, detail: String? = null, symbol: String? = null, tint: Color = colors.secondary) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 22.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally,
    ) {
        if (symbol == null) Spinner(22.dp) else Symbol(symbol, 24.dp, tint)
        Label(title, Type.callout.medium)
        if (detail != null) Label(detail, Type.caption, colors.secondary, align = TextAlign.Center)
    }
}

@Composable
fun Spinner(size: Dp, color: Color = colors.secondary) {
    val turn by rememberInfiniteTransition().animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)))
    Canvas(Modifier.size(size)) {
        val line = (this.size.minDimension / 9).coerceAtLeast(1f)
        val inset = line / 2
        drawArc(
            color, turn, 260f, false, Offset(inset, inset), Size(this.size.width - line, this.size.height - line),
            style = Stroke(line, cap = StrokeCap.Round),
        )
    }
}

@Composable
fun HostBadge(host: String, isLarge: Boolean = false) {
    Row(
        Modifier.background(hostColor(host), CircleShape).padding(horizontal = if (isLarge) 10.dp else 6.dp, vertical = if (isLarge) 4.dp else 2.dp),
        Arrangement.spacedBy(if (isLarge) 6.dp else 4.dp), Alignment.CenterVertically,
    ) {
        Symbol("server.rack", if (isLarge) 11.dp else 8.dp, Color.White, weight = FontWeight.Bold)
        Label(visible(host), (if (isLarge) Type.body else Type.subheadline).semibold, Color.White, maxLines = 1)
    }
}

/** A box for code and logs that scrolls past [maxHeight], from the end if [startsAtEnd]. */
@Composable
fun CodeBox(text: String, maxHeight: Dp, startsAtEnd: Boolean = false, style: TextStyle = Type.code, wraps: Boolean = false) {
    val shape = RoundedCornerShape(8.dp)
    val vertical = rememberScrollState()
    if (startsAtEnd) LaunchedEffect(vertical.maxValue) { vertical.scrollTo(vertical.maxValue) }
    Box(
        Modifier.fillMaxWidth().heightIn(max = maxHeight).background(colors.field, shape).border(1.dp, colors.separator, shape)
            .verticalScroll(vertical)
            .then(if (wraps) Modifier else Modifier.horizontalScroll(rememberScrollState()))
            .padding(8.dp),
    ) { SelectableLabel(visibleLines(text), style) }
}

/** A text field; [onSubmit] is Return and [onCancel] Esc. */
@Composable
fun TextInputField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    isSecret: Boolean = false,
    isEnabled: Boolean = true,
    focus: FocusRequester? = null,
    onSubmit: () -> Unit = {},
    onCancel: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(6.dp)
    PlainTextField(
        value, onChange, placeholder,
        modifier.background(colors.field, shape).border(if (isFocused) 1.5.dp else 1.dp, if (isFocused) colors.accent else colors.separator, shape)
            .padding(horizontal = 7.dp, vertical = 4.dp),
        isSecret, isEnabled, focus, interaction, onSubmit, onCancel,
    )
}

@Composable
fun PlainTextField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    isSecret: Boolean = false,
    isEnabled: Boolean = true,
    focus: FocusRequester? = null,
    interaction: MutableInteractionSource = remember { MutableInteractionSource() },
    onSubmit: () -> Unit = {},
    onCancel: (() -> Unit)? = null,
) {
    BasicTextField(
        value, onChange,
        modifier.semantics {
            contentDescription = placeholder
            if (isSecret) password()
        }.then(if (focus != null) Modifier.focusRequester(focus) else Modifier).onPreviewKeyEvent {
            if (onCancel == null || it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            onCancel()
            true
        },
        enabled = isEnabled, singleLine = true, textStyle = Type.callout.copy(color = colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { onSubmit() }),
        visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
        interactionSource = interaction, cursorBrush = SolidColor(colors.accent),
    ) { field ->
        Box(contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Label(placeholder, Type.callout, colors.tertiary, maxLines = 1)
            field()
        }
    }
}

/** Scrolls once the content is higher than [maxHeight], with a thumb only then. */
@Composable
fun ScrollColumn(modifier: Modifier = Modifier, maxHeight: Dp = Dp.Unspecified, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val thumb = colors.primary.copy(alpha = if (scroll.isScrollInProgress) 0.35f else 0f)
    Column(
        modifier.fillMaxWidth().heightIn(max = maxHeight).drawWithContent {
            drawContent()
            if (scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE) {
                val full = size.height + scroll.maxValue
                val length = (size.height * size.height / full).coerceAtLeast(24.dp.toPx())
                val top = (size.height - length) * scroll.value / scroll.maxValue
                val width = 5.dp.toPx()
                drawRoundRect(thumb, Offset(size.width - width - 2.dp.toPx(), top), Size(width, length), CornerRadius(width / 2))
            }
        }.verticalScroll(scroll),
        content = content,
    )
}

/** Now, in seconds since 1970, read again every [seconds] while it is shown. */
@Composable
fun now(seconds: Int): Long {
    var now by remember { mutableLongStateOf(epochNow()) }
    LaunchedEffect(seconds) {
        while (true) {
            delay(seconds * 1000L)
            now = epochNow()
        }
    }
    return now
}
