// The Models page, from the Phone tab: which model on the assistant's gateway
// (CLIProxyAPI, assistant_url with assistant_api_key) the phone asks, one for
// the assistant's turns and one for short text and icons (the recent chats'
// labels, drafted messages). The gateway's own list (GET /v1/models,
// core/ModelList.kt) is offered; any other ID can be typed (such as one with
// a reasoning level, "…(low)"). A pick is this phone's (Settings.pickModel)
// and wins over a published assistant_model.

package at.quickme.prism

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.assistant.core.ModelList
import at.quickme.prism.ui.CodeStyle
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import java.io.IOException
import kotlinx.coroutines.ensureActive

class ModelsActivity : ComponentActivity() {
    companion object {
        fun intent(c: Context): Intent = Intent(c, ModelsActivity::class.java)

        /** The Phone tab's line for the models: the assistant's, and the text one when it differs. */
        fun summary(c: Context): String {
            val assistant = Settings.assistantModel(c)
            val text = Settings.textModel(c)
            return when {
                assistant.isEmpty() && text.isEmpty() -> "No assistant model: the assistant doesn't run"
                assistant.isEmpty() -> "No assistant model · text: $text"
                text.isEmpty() || text == assistant -> assistant
                else -> "$assistant · text: $text"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PrismTheme { ModelsScreen(onBack = ::finish) } }
    }
}

/** What the page shows; the activity and the previews pass it in. */
internal data class ModelsState(
    /** The picks on this phone, "" for none. */
    val assistant: String,
    val text: String,
    /** The published assistant_model, "" when there is none. */
    val published: String,
    /** The gateway's models; null while they load or when they couldn't be read. */
    val available: List<String>?,
    /** Why the list couldn't be read. */
    val error: String? = null,
    /** The phone has no gateway key (assistant_api_key). */
    val noKey: Boolean = false,
)

@Composable
private fun ModelsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val sample = Sample.on(context)
    var picks by remember { mutableIntStateOf(0) }
    var reload by remember { mutableIntStateOf(0) }
    var available by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val key = Settings.assistantApiKey(context)
    LaunchedEffect(reload) {
        error = null
        if (sample) {
            available = Sample.MODELS
            return@LaunchedEffect
        }
        if (key.isEmpty()) return@LaunchedEffect
        available = null
        try {
            val body = Http.request(
                "GET",
                Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1") + "/v1/models",
                headers = mapOf("Authorization" to "Bearer $key"),
            )
            available = ModelList.ids(body)
        } catch (e: HttpException) {
            ensureActive() // a reload replaced this request: its failure is old
            error = if (e.status == 401 || e.status == 403) "The gateway refused this phone's key (HTTP ${e.status})."
                else "The gateway failed (HTTP ${e.status})."
        } catch (e: IOException) {
            ensureActive()
            error = "No connection to the gateway."
        } catch (e: IllegalArgumentException) {
            ensureActive()
            error = e.message
        }
    }
    val state = remember(picks, available, error) {
        ModelsState(
            Settings.pickedModel(context, Settings.MODEL_ASSISTANT),
            Settings.pickedModel(context, Settings.MODEL_TEXT),
            Settings.value(context, "assistant_model"),
            available,
            error,
            noKey = !sample && key.isEmpty(),
        )
    }
    ModelsContent(
        state,
        onPick = { role, model ->
            Settings.pickModel(context, role, model)
            picks++
        },
        onReload = { reload++ },
        onBack = onBack,
    )
}

/** The page as it shows [s]; [onPick] sets a role's model (null: no pick). */
@Composable
internal fun ModelsContent(
    s: ModelsState,
    onPick: (role: String, model: String?) -> Unit,
    onReload: () -> Unit,
    onBack: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("Models") },
                subtitle = {
                    Text(
                        when {
                            s.noKey -> "No gateway key on this phone"
                            s.available == null && s.error == null -> "Loading the gateway's models…"
                            s.available == null -> "The gateway's models couldn't be read"
                            else -> "${s.available.size} models on the gateway"
                        },
                    )
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                actions = {
                    if (!s.noKey) IconButton(onClick = onReload) { Icon(Icons.Rounded.Refresh, "Load the models again") }
                },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            // Below the top bar, not under it: D-pad focus moves down from the bar's buttons
            // only into what lies wholly below them (the list counts as one block).
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp,
                bottom = padding.calculateBottomPadding() + 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (s.noKey || s.error != null) {
                item {
                    Text(
                        if (s.noKey) "Without a gateway key (assistant_api_key) the phone can't list the models or ask one. A model can still be typed."
                        else "${s.error} A model can still be typed.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
            item { SectionHeader("Assistant", Modifier.padding(start = 4.dp)) }
            // Keyed: the error line above mustn't move a picker's typed text to the other.
            item(key = Settings.MODEL_ASSISTANT) {
                ModelPicker(
                    what = "Assistant model",
                    about = "Runs the assistant's turns: it reads, uses the tools and answers.",
                    picked = s.assistant,
                    fallback = when {
                        s.published.isNotEmpty() -> "Without a pick: ${s.published} (published for this phone)"
                        else -> "Without a pick there is none, and the assistant doesn't run."
                    },
                    available = s.available,
                    onPick = { onPick(Settings.MODEL_ASSISTANT, it) },
                )
            }
            item { SectionHeader("Text and icons", Modifier.padding(start = 4.dp, top = 8.dp)) }
            item(key = Settings.MODEL_TEXT) {
                ModelPicker(
                    what = "Text model",
                    about = "Writes short text: the recent chats' icons and words, and drafted messages. A small, fast model is enough.",
                    picked = s.text,
                    fallback = "Without a pick: the assistant's model for the icons, dictation's for drafted messages.",
                    available = s.available,
                    onPick = { onPick(Settings.MODEL_TEXT, it) },
                )
            }
        }
    }
}

/** One role's model: a field that finds among [available] as it's typed, and saves what it holds. */
@Composable
private fun ModelPicker(
    what: String,
    about: String,
    picked: String,
    fallback: String,
    available: List<String>?,
    onPick: (String?) -> Unit,
) {
    var draft by rememberSaveable(picked) { mutableStateOf(picked) }
    var open by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val found = remember(draft, picked, available) {
        // The whole list until something other than the pick is typed.
        available?.let { ModelList.search(it, if (draft == picked) "" else draft).take(60) }.orEmpty()
    }
    val edited = draft.trim() != picked
    val unknown = draft.isNotBlank() && available != null && draft.trim() !in available
    Panel {
        Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ExposedDropdownMenuBox(expanded = open && found.isNotEmpty(), onExpandedChange = { open = it }, modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    open = true
                },
                label = { Text(what) },
                placeholder = { Text("None picked") },
                singleLine = true,
                textStyle = CodeStyle,
                supportingText = {
                    Text(
                        when {
                            unknown -> "The gateway doesn't list this model; it's saved as typed."
                            picked.isEmpty() -> fallback
                            else -> "Picked on this phone"
                        },
                    )
                },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open && found.isNotEmpty()) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    open = false
                    focus.clearFocus()
                    if (edited) onPick(draft)
                }),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable).fillMaxWidth(),
            )
            ExposedDropdownMenu(expanded = open && found.isNotEmpty(), onDismissRequest = { open = false }, shape = MaterialTheme.shapes.large) {
                for (id in found) {
                    DropdownMenuItem(text = { Text(id, style = CodeStyle) }, onClick = {
                        open = false
                        draft = id
                        onPick(id)
                    })
                }
            }
        }
        if (edited || picked.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (edited) {
                    FilledTonalButton(onClick = { open = false; onPick(draft) }, shapes = ButtonDefaults.shapes()) {
                        Text(if (draft.isBlank()) "Clear" else "Save")
                    }
                    TextButton(onClick = { open = false; draft = picked }, shapes = ButtonDefaults.shapes()) { Text("Undo") }
                } else {
                    TextButton(onClick = { open = false; onPick(null) }, shapes = ButtonDefaults.shapes()) { Text("Clear the pick") }
                }
            }
        }
    }
}
