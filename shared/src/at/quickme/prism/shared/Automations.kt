package at.quickme.prism.shared

import kotlinx.serialization.Serializable

/** Optional micro-app card metadata attached to an automation or registered micro-app. */
@Serializable
data class MicroAppCard(
    val title: String = "",
    val subtitle: String = "",
    val url: String = "",
    val icon: String = "",
    val status: String = "",
)

/** A background automation script with optional micro-app card metadata. */
@Serializable
data class Automation(
    val id: String,
    val name: String = "",
    val description: String = "",
    val triggerKind: String = "daemon",
    val intervalSecs: Long = 0,
    val microApp: MicroAppCard? = null,
    val enabled: Boolean = true,
    val host: String = "",
    val status: String = "stopped",
    val lastError: String = "",
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = microApp?.title?.ifBlank { null } ?: name.ifBlank { id }

    val displaySubtitle: String
        get() = microApp?.subtitle?.ifBlank { null } ?: description

    val displayStatus: String
        get() = microApp?.status?.ifBlank { null } ?: status

    val displayUrl: String
        get() = microApp?.url?.trim().orEmpty()
}

/** A project micro-app exposed through Prism. */
@Serializable
data class MicroApp(
    val name: String,
    val machine: String = "",
    val kind: String = "http",
    val port: Int = 0,
    val auth: String = "owner",
    val card: MicroAppCard = MicroAppCard(),
    val spaceId: String? = null,
    val ephemeral: Boolean = false,
    val state: String = "active",
    val url: String = "",
) {
    val displayTitle: String
        get() = card.title.ifBlank { name }

    val displaySubtitle: String
        get() = card.subtitle.ifBlank { machine }
}

/** A T3 thread attached to a Space. */
@Serializable
data class SpaceThread(
    val threadId: String,
    val title: String = "",
    val status: String = "",
    val link: String = "",
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = title.ifBlank { threadId }
}

/** An isolated Space workspace with its micro-app URL and attached T3 threads. */
@Serializable
data class SpaceOverview(
    val id: String,
    val name: String = "",
    val host: String = "",
    val status: String = "creating",
    val workPath: String = "",
    val repoUrl: String = "",
    val branch: String = "",
    val microAppUrl: String = "",
    val threads: List<SpaceThread> = emptyList(),
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = name.ifBlank { id }
}
