// The app actions page, from the Phone tab (docs/app-actions.md, ADR 0008):
// which apps the assistant may use through the actions they offer, each with
// a switch that also takes it back, and the switch for the way to them that
// goes around Android's list of agents, off until the owner turns it on.

package at.quickme.prism

import android.app.AppInteractionManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import at.quickme.prism.assistant.AppActions
import at.quickme.prism.assistant.core.ActionApp
import at.quickme.prism.assistant.core.AppActionText
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingGroup
import at.quickme.prism.ui.SettingToggle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AppActionsActivity : ComponentActivity() {
    companion object {
        fun intent(c: Context): Intent = Intent(c, AppActionsActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PrismTheme { AppActionsScreen(onBack = ::finish) } }
    }
}

@Composable
private fun AppActionsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val changes by AppActions.changes.collectAsStateWithLifecycle()
    var apps by remember { mutableStateOf<List<ActionApp>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(changes) {
        try {
            apps = withContext(Dispatchers.IO) { AppActions.apps(context) }
            problem = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            apps = null
            problem = e.message ?: "Android didn't list the apps' actions"
        }
    }
    AppActionsContent(
        apps, problem,
        throughShell = remember(changes) { AppActions.throughShell(context) },
        onThroughShell = { AppActions.setThroughShell(context, it) },
        onAllow = { app, on ->
            try {
                AppActions.allow(context, app.pkg, on)
            } catch (e: IllegalStateException) {
                problem = e.message
            }
        },
        onAndroid = {
            // Android's own page of the apps this one may use (37.2, with Android's own way only).
            try {
                context.startActivity(
                    Intent(AppInteractionManager.ACTION_MANAGE_INTERACTOR_ACCESS)
                        .putExtra(AppInteractionManager.EXTRA_INTERACTOR_PACKAGE_NAME, context.packageName),
                )
            } catch (_: ActivityNotFoundException) {
                problem = "Android has no page for this"
            }
        },
        onBack = onBack,
    )
}

/** The page as it shows [apps] (null: none known, [problem] saying why, or still reading). */
@Composable
internal fun AppActionsContent(
    apps: List<ActionApp>?,
    problem: String?,
    throughShell: Boolean,
    onThroughShell: (Boolean) -> Unit,
    onAllow: (ActionApp, Boolean) -> Unit,
    onAndroid: () -> Unit,
    onBack: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("App actions") },
                subtitle = { Text("What the assistant may do inside your apps") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingToggle(
                    title = "Go around Android's agent list",
                    detail = "Android lets only assistants on its own list use other apps' actions, and Prism isn't on it. " +
                        "On, Prism uses them through its shell access instead, which Android doesn't check against that list. " +
                        "Prism still uses only the apps you switch on below.",
                    checked = throughShell,
                    onCheckedChange = onThroughShell,
                )
            }
            item { SectionHeader("Apps", Modifier.padding(start = 4.dp, top = 8.dp)) }
            when {
                problem != null -> item { Panel { Text(problem, style = MaterialTheme.typography.bodyMedium, color = quiet) } }
                apps == null -> item { Panel { LoadingIndicator(Modifier.size(36.dp).align(Alignment.CenterHorizontally)) } }
                apps.isEmpty() -> item { Panel { Text("No app on this phone offers actions.", style = MaterialTheme.typography.bodyMedium, color = quiet) } }
                apps.any { it.androidAsks } -> item {
                    Panel {
                        Text("Android asks you before Prism uses an app the first time, and keeps your answers.", style = MaterialTheme.typography.bodyMedium, color = quiet)
                        TextButton(onClick = onAndroid, shapes = ButtonDefaults.shapes()) { Text("See them in Android's settings") }
                    }
                }
                else -> {
                    item {
                        SettingGroup(apps.size) { i, shape ->
                            val app = apps[i]
                            SettingToggle(app.name, about(app), app.allowed, { onAllow(app, it) }, shape = shape)
                        }
                    }
                    item {
                        Text(
                            "Switched on, the assistant can run these without asking each time. The names and descriptions are the apps' own.",
                            style = MaterialTheme.typography.bodySmall, color = quiet, modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/** "play, searchFilms and 3 more · com.example" */
private fun about(app: ActionApp): String {
    val names = app.functions.map(AppActionText::name)
    return names.take(4).joinToString(", ") + (if (names.size > 4) " and ${names.size - 4} more" else "") + " · ${app.pkg}"
}
