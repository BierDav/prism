// The main screen: each tab with its sample data, as a whole screen and, for
// the tabs that scroll, as tall as all of it; the assistant composer, with
// attachments and its + menu; and the larger windows: an unfolded foldable,
// a tablet and a TV, with the rail and an alert beside the list.

package at.quickme.prism.previews

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import at.quickme.prism.AlertsState
import at.quickme.prism.AssistantContent
import at.quickme.prism.AssistantState
import at.quickme.prism.AlertsTab
import at.quickme.prism.AssistComposer
import at.quickme.prism.AttachActions
import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.Attached
import at.quickme.prism.HomeNav
import at.quickme.prism.HomeScaffold
import at.quickme.prism.MachinesState
import at.quickme.prism.MachinesTab
import at.quickme.prism.PhoneContent
import at.quickme.prism.PlacementSection
import at.quickme.prism.QuestionsState
import at.quickme.prism.Sample
import at.quickme.prism.SubscriptionsContent
import at.quickme.prism.SubscriptionsState
import at.quickme.prism.Tab
import at.quickme.prism.shared.Approval
import at.quickme.prism.ui.Appearance

/** The main screen on [tab] with the sample data; [pending] approvals and [questions] in its badges and subtitle. */
@Composable
internal fun SampleHome(
    tab: Tab,
    alerts: AlertsState = remember { sampleAlerts() },
    /** An alert open beside the list (Sample.alerts' ids). */
    alert: Long? = null,
    pending: List<Approval> = emptyList(),
    questions: QuestionsState = remember { QuestionsState() },
    enrolled: Boolean = true,
    subscriptions: SubscriptionsState = remember { sampleSubscriptions() },
    threads: AssistantState = remember { AssistantState().apply { this.threads = Sample.runningThreads() } },
) {
    val machines = remember { sampleMachines() }
    val nav = remember { HomeNav(HomeNav.start(tab)).apply { alert?.let(::openAlert) } }
    HomeScaffold(
        nav, alerts, pending, questions,
        subscriptions = subscriptions,
        threads = threads,
        snackbar = remember { SnackbarHostState() },
        tabContent = { t, padding -> SampleTab(t, padding, alerts, machines, subscriptions, threads, enrolled, nav.alert) },
        alertContent = { id -> SampleAlert(id) },
    )
}

@Composable
private fun SampleTab(
    t: Tab,
    padding: PaddingValues,
    alerts: AlertsState,
    machines: MachinesState,
    subscriptions: SubscriptionsState,
    threads: AssistantState,
    enrolled: Boolean,
    alert: Long?,
) {
    when (t) {
        Tab.Alerts -> AlertsTab(
            alerts, padding, show = {}, onOpen = {}, selected = alert, enrolled = enrolled,
            notifications = subscriptions.list,
        )
        Tab.Assistant -> AssistantContent(
            threads.threads, threads.error, loading = false, enrolled = enrolled, padding = padding,
            draft = "", onDraft = {}, sending = false, onSend = {}, onOpen = {},
        )
        Tab.Machines -> MachinesTab(machines, padding, enrolled = enrolled)
        Tab.Subscriptions -> SubscriptionsContent(
            subscriptions.list, subscriptions.error, subscriptions.loading, enrolled, padding, onOpen = {},
        )
        Tab.Phone -> PhoneContent(
            padding, remember { Sample.phoneStatus("vps-falkenstein") }, "1.0 (1)",
            onNetbird = {}, onCheckUpdates = {}, onRelease = {},
            deviceKey = remember { sampleDeviceKey() },
            placementSettings = {
                androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                    at.quickme.prism.ui.SectionHeader("Placement", Modifier.padding(start = 4.dp, top = 8.dp))
                    PlacementSection(
                        placement = remember { Sample.placement() },
                        onOpenProfile = {},
                        onOpenActions = {},
                    )
                }
            },
        )
    }
}

/** Taller than the phone: the whole of a tab that scrolls. */
@Preview(name = "whole", device = PHONE, heightDp = 1800)
annotation class WholePreview

@ScreenPreviews
@WholePreview
@Composable
private fun AlertsTabPreview() = Themed { SampleHome(Tab.Alerts) }

@Preview(name = "not-connected", device = PHONE)
@Composable
private fun AlertsTabNotConnectedPreview() = Themed { SampleHome(Tab.Alerts, alerts = remember { AlertsState() }, enrolled = false) }

@ScreenPreviews
@WholePreview
@Composable
private fun AssistantTabPreview() = Themed { SampleHome(Tab.Assistant) }

@ScreenPreviews
@WholePreview
@Composable
private fun MachinesTabPreview() = Themed { SampleHome(Tab.Machines) }

@ScreenPreviews
@WholePreview
@Composable
private fun SubscriptionsTabPreview() = Themed { SampleHome(Tab.Subscriptions) }

/** Nothing watched yet: how subscriptions come about. */
@Preview(name = "empty", device = PHONE)
@Composable
private fun SubscriptionsEmptyPreview() = Themed {
    SampleHome(Tab.Subscriptions, subscriptions = remember { SubscriptionsState().apply { list = at.quickme.prism.shared.SubscriptionList() } })
}

/** One subscription opened (the tab's sheet): a failing one, with its error and script. */
@PartPreviews
@Preview(name = "whole", widthDp = 412, heightDp = 1500)
@Composable
private fun SubscriptionDetailPreview() = Part {
    val s = remember { Sample.subscriptionList().subscriptions.first { it.failing } }
    at.quickme.prism.SubscriptionDetail(s, busy = false, onEnabled = {}, onRun = {}, onDelete = {}, onUrgency = {})
}

/** A ringing subscription opened. */
@PartPreviews
@Composable
private fun SubscriptionRingDetailPreview() = Part {
    val s = remember { Sample.subscriptionList().subscriptions.first { it.urgency == at.quickme.prism.shared.Urgency.RING } }
    at.quickme.prism.SubscriptionDetail(s, busy = true, onEnabled = {}, onRun = {}, onDelete = {}, onUrgency = {})
}

@ScreenPreviews
@WholePreview
@Composable
private fun PhoneTabPreview() = Themed { SampleHome(Tab.Phone) }

/** The assistant composer over the live app, with a draft. */
@ScreenPreviews
@Composable
private fun AssistantPreview() = Themed {
    Box(Modifier.fillMaxSize()) {
        SampleHome(Tab.Alerts)
        Box(Modifier.fillMaxSize().background(BottomSheetDefaults.ScrimColor))
        at.quickme.prism.GeminiColors {
        AssistComposer(
            text = "Fix the stale Paperless backup", onText = {}, canSend = true, sending = false,
            onSend = {}, animate = false,
            selectors = {},
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).fillMaxWidth(),
        )
        }
    }
}

/** The overlay after a send: the agent at work above the composer, which now takes a follow-up. */
@ScreenPreviews
@Composable
private fun AssistantConversationPreview() = Themed {
    Box(Modifier.fillMaxSize()) {
        SampleHome(Tab.Alerts)
        Box(Modifier.fillMaxSize().background(BottomSheetDefaults.ScrimColor))
        val agent = at.quickme.prism.shared.Agent(id = "a3", title = "Clean up old images on david-server", target = "david-server")
        fun item(n: Int, type: String, text: String, status: String = "completed", title: String = "") =
            at.quickme.prism.shared.ActivityItem("i$n", n.toLong(), "r1", type, status, title, text)
        val activity = at.quickme.prism.shared.AgentActivity(agent, "running", listOf(
            item(1, "user_message", "Free up disk space on david-server"),
            item(2, "assistant_message", "Looking at what fills the disk first."),
            item(3, "command_execution", "$ df -h /var/lib/containerd"),
            item(4, "command_execution", "$ crictl rmi --prune", status = "running"),
        ))
        at.quickme.prism.GeminiColors {
            AssistComposer(
                text = "", onText = {}, canSend = true, sending = false, onSend = {}, animate = false,
                placeholder = "Reply to the agent", onMic = {},
                selectors = {
                    // The overlay shows the thread's status only (ThreadView.kt).
                    at.quickme.prism.assistant.ThreadStatusView(
                        at.quickme.prism.assistant.FollowedAgent("a3", "Free up disk space", activity, emptyList(), null, onOpen = null, onStop = null),
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).fillMaxWidth(),
            )
        }
    }
}

/** A picture for the samples: a sky over a hill, in [top] and [hill]. */
private fun samplePicture(top: Color, hill: Color, sun: Color): ImageBitmap {
    val image = ImageBitmap(160, 160)
    val canvas = androidx.compose.ui.graphics.Canvas(image)
    val paint = Paint()
    paint.shader = LinearGradientShader(Offset(0f, 0f), Offset(0f, 160f), listOf(top, Color.White))
    canvas.drawRect(0f, 0f, 160f, 160f, paint)
    canvas.drawCircle(Offset(110f, 50f), 22f, Paint().apply { color = sun })
    canvas.drawCircle(Offset(40f, 200f), 110f, Paint().apply { color = hill })
    return image
}

private fun sampleImage(name: String, top: Color, hill: Color, sun: Color, screenshot: Boolean = false) =
    Attached(AssistAttachment(ByteArray(0), "image/jpeg", name, screenshot), samplePicture(top, hill, sun))

private fun sampleAttachments(): List<Attached> = listOf(
    sampleImage("IMG_2041.jpg", Color(0xFF7FB2F0), Color(0xFF3F7D3A), Color(0xFFFFD54F)),
    sampleImage("Screenshot.jpg", Color(0xFF263238), Color(0xFF546E7A), Color(0xFFB0BEC5), screenshot = true),
    sampleImage("IMG_2042.jpg", Color(0xFFF4A261), Color(0xFF6D4C41), Color(0xFFFFF3E0)),
    Attached(AssistAttachment(ByteArray(0), "application/pdf", "paperless-backup-report.pdf"), null),
)

/** The overlay as the samples show it: the live app under the scrim, the composer at the bottom. */
@Composable
private fun AssistantSample(
    text: String,
    attachments: List<Attached>,
    menuOpen: Boolean = false,
) = Themed {
    Box(Modifier.fillMaxSize()) {
        SampleHome(Tab.Alerts)
        Box(Modifier.fillMaxSize().background(BottomSheetDefaults.ScrimColor))
        at.quickme.prism.GeminiColors {
            AssistComposer(
                text = text, onText = {}, canSend = true, sending = false, onSend = {}, animate = false,
                onMic = {},
                attachments = attachments,
                attach = remember { AttachActions({}, {}, {}) },
                menuOpen = menuOpen,
                selectors = {},
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp, vertical = 16.dp).fillMaxWidth(),
            )
        }
    }
}

/** The composer with a photo attached and a question about it. */
@ScreenPreviews
@Composable
private fun AssistantImagePreview() = AssistantSample(
    "What plant is this?",
    remember { sampleAttachments().take(1) },
)

/** Several pictures, the screen and a file attached, nothing typed: send is on all the same. */
@ScreenPreviews
@Composable
private fun AssistantAttachmentsPreview() = AssistantSample("", remember { sampleAttachments() })

/** The + menu open above the card: Camera, Screen, Photos, Files. */
@ScreenPreviews
@Composable
private fun AssistantAttachMenuPreview() = AssistantSample("", emptyList(), menuOpen = true)

// --- Larger windows ---

/** A foldable, open: Pixel 9 Pro Fold's inner screen. */
@Preview(name = "foldable", widthDp = 851, heightDp = 882)
annotation class FoldablePreview

/** A tablet on its side. */
@Preview(name = "tablet", widthDp = 1280, heightDp = 800)
annotation class TabletPreview

/** A TV (1080p at 320 dpi). */
@Preview(name = "tv", widthDp = 960, heightDp = 540, uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_TELEVISION)
annotation class TvPreview

/** A phone on its side: short, so the rail and a small top bar. */
@Preview(name = "phone-landscape", widthDp = 892, heightDp = 412)
annotation class LandscapePreview

/** The Alerts list and an alert side by side. */
@FoldablePreview
@TabletPreview
@TvPreview
@Composable
private fun AlertsListDetailPreview() = Themed { SampleHome(Tab.Alerts, alert = 412) }

/** The Alerts list with no alert open: the detail pane waits. */
@TabletPreview
@Composable
private fun AlertsNoDetailPreview() = Themed { SampleHome(Tab.Alerts) }

/** The machines in columns. */
@TabletPreview
@TvPreview
@Composable
private fun MachinesWidePreview() = Themed { SampleHome(Tab.Machines) }

/** The device's tab in readable width. */
@TvPreview
@LandscapePreview
@Composable
private fun PhoneWidePreview() = Themed { SampleHome(Tab.Phone) }
