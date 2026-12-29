// The models page, from the Phone tab: which model on the assistant's gateway
// (CLIProxyAPI, assistant_url with assistant_api_key) the phone asks, one that
// writes down what is dictated (ClaudeVoice), one for the assistant's turns and
// one for short text and icons (the recent chats' labels, drafted messages). The gateway's own list (GET /v1/models,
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.assistant.core.ModelList
import at.quickme.prism.core.ClaudeSpeech
import at.quickme.prism.ui.CodeStyle
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingChoice
import at.quickme.prism.ui.SettingGroup
import java.io.IOException
import kotlinx.coroutines.ensureActive

class ModelsActivity : ComponentActivity() {
    companion object {
        fun intent(c: Context): Intent = Intent(c, ModelsActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PrismTheme { ModelsScreen(onBack = ::finish) } }
    }
}

/** The Phone tab's line: the assistant's model, and who writes down what is dictated. */
internal fun modelsStatus(assistant: String, speech: String): Pair<Health, String> {
    val dictation = if (speech == ClaudeSpeech.GEMINI) "Gemini" else "Claude"
    return if (assistant.isEmpty()) Health.Busy to "No assistant model · dictation by $dictation"
    else Health.Good to "$assistant · dictation by $dictation"
}

/** What the page shows; the activity and the previews pass it in. */
internal data class ModelsState(
    /** The picks on this phone, "" for none. */
    val assistant: String,
    val text: String,
    /** What writes down what is dictated. */
    val speech: String,
    /** The published assistant_model, "" when there is none. */
    val published: String,
    /** The gateway's models; null while they load or when they couldn't be read. */
    val available: List<String>?,
    /** Why the list couldn't be read. */
    val error: String? = null,
    /** The phone has no gateway key (assistant_api_key). */
    val noKey: Boolean = false,
)

/**
 * The gateway's models as last read, with the gateway and key they were read
 * with: the page doesn't ask again when it is opened again unless those changed.
 */
private var catalog: Pair<String, List<String>>? = null

/** The picks, and the gateway's models read once (and on Reload). */
@Composable
private fun ModelsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val sample = Sample.on(context)
    val picks by Settings.modelPicks.collectAsStateWithLifecycle()
    var reload by remember { mutableIntStateOf(0) }
    val key = Settings.assistantApiKey(context)
    val gateway = Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1")
    var available by remember { mutableStateOf(catalog?.takeIf { it.first == "$gateway $key" && key.isNotEmpty() }?.second) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        error = null
        if (sample) {
            available = Sample.MODELS
            return@LaunchedEffect
        }
        if (key.isEmpty() || (reload == 0 && available != null)) return@LaunchedEffect
        available = null
        try {
            val body = Http.request(
                "GET",
                "$gateway/v1/models",
                headers = mapOf("Authorization" to "Bearer $key"),
            )
            available = ModelList.ids(body).also { catalog = "$gateway $key" to it }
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
            Settings.speechModel(context),
            Settings.value(context, "assistant_model"),
            available,
            error,
            noKey = !sample && key.isEmpty(),
        )
    }
    ModelsContent(
        state,
        onPick = { role, model -> Settings.pickModel(context, role, model) },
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
                subtitle = { Text("Who writes down, answers and drafts") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                actions = {
                    if (!s.noKey) IconButton(onClick = onReload) { Icon(Icons.Rounded.Refresh, "Load the gateway's models again") }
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
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 32.dp),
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
            // Without the key, Google's recognizer on the phone writes it down (Voice.kt).
            if (!s.noKey) {
                item { SectionHeader("Dictation", Modifier.padding(start = 4.dp, top = 8.dp)) }
                item {
                    SettingGroup(SPEECH.size) { i, shape ->
                        val (id, name, about) = SPEECH[i]
                        SettingChoice(name, about, s.speech == id, { onPick(Settings.MODEL_SPEECH, id) }, shape = shape)
                    }
                }
            }
            item { SectionHeader("Assistant", Modifier.padding(start = 4.dp, top = 8.dp)) }
            // Keyed: what is typed stays when the line above comes or goes.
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
            item(key = Settings.MODEL_TEXT) {
                ModelPicker(
                    what = "Text model",
                    about = "Writes short text: the recent chats' icons and words, and drafted messages. A small, fast model is enough.",
                    picked = s.text,
                    fallback = "Without a pick: the assistant's model for the icons, the one that cleans up dictations for drafted messages.",
                    available = s.available,
                    onPick = { onPick(Settings.MODEL_TEXT, it) },
                )
            }
        }
    }
}

/** What can write down what is dictated: the model, its name and what sets it apart. */
private val SPEECH = listOf(
    Triple(ClaudeSpeech.MODEL, "Claude", "Shows the words while you speak"),
    Triple(ClaudeSpeech.GEMINI, "Gemini", "Leaves out filler words. The text comes once you stop. If Gemini fails, Claude takes over."),
)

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
