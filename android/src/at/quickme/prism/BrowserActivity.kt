// The assistant's browser in front of the owner (browser_show,
// assistant/Browser.kt): the page the assistant was working on, live, with
// what it asks them to do (solve a CAPTCHA, approve a sign-in, type a
// password it doesn't know). Done, Close or Back hands the page back to the
// assistant, which goes on from where the owner left it; started from the
// overlay, the overlay stays underneath and shows again.

package at.quickme.prism

import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import at.quickme.prism.assistant.Browser
import at.quickme.prism.ui.CodeFamily
import at.quickme.prism.ui.PrismTheme
import kotlinx.coroutines.delay

class BrowserActivity : ComponentActivity() {
    private var box: FrameLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val reason = Browser.reason()
        if (reason == null) {
            finish()
            return
        }
        val frame = FrameLayout(this)
        if (!Browser.attach(this, frame)) {
            finish()
            return
        }
        box = frame
        setContent { PrismTheme { BrowserScreen(reason, frame, onDone = ::finish) } }
    }

    override fun onDestroy() {
        if (box != null) Browser.detach(this, finished = isFinishing)
        box = null
        super.onDestroy()
    }
}

@androidx.compose.runtime.Composable
private fun BrowserScreen(reason: String, page: FrameLayout, onDone: () -> Unit) {
    var url by remember { mutableStateOf(Browser.url().orEmpty()) }
    LaunchedEffect(Unit) {
        while (true) {
            url = Browser.url().orEmpty()
            delay(500)
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(reason, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(
                            url.substringAfter("://").substringBefore('/'), maxLines = 1,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = CodeFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.Rounded.Close, "Back to Prism") } },
                actions = { Button(onClick = onDone, modifier = Modifier.padding(end = 8.dp)) { Text("Done") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
    ) { padding ->
        AndroidView(
            factory = { page },
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
        )
    }
}
