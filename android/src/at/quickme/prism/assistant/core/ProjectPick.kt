// The phone picks a new thread's project itself, the way the leader picks an
// `auto` one (worker/src/magic.rs, pick_project: the same prompt and the
// same reading of the answer), through the assistant's gateway with a fast
// model. A project on one machine (`host:<machine>/<id>`) then names that
// machine, so the request is written pre-claimed for its live `prism host`
// and skips the leader and its own model call (docs/direct-fix.md, "How a
// device routes a request"). Free of Android imports, for the JVM tests.

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.CatalogProject

object ProjectPick {
    /** The model's instructions: worker/src/magic.rs's, word for word. */
    const val SYSTEM =
        "You route a task to the software project it is about. Reply with exactly one project ID (the first column of the list) as written, and nothing else: no name, no machines. Reply none when the task is about no project in the list."

    /** The projects of [catalog] an agent can work in on [machine] (empty: any). */
    fun on(machine: String, catalog: List<CatalogProject>): List<CatalogProject> =
        if (machine.isEmpty()) catalog
        else catalog.filter { !it.id.startsWith("host:") || it.id.startsWith("host:$machine/", ignoreCase = true) }

    /** The user message for [request] over [catalog]; null when there is no project to pick. */
    fun prompt(catalog: List<CatalogProject>, request: String): String? {
        val projects = catalog.filter { it.id.isNotEmpty() }
        if (projects.isEmpty()) return null
        val list = projects.joinToString("") { "${it.id}\t${it.name}\t${it.machines.joinToString(", ")}\n" }
        return "Projects (ID, name, machines):\n$list\nTask:\n$request"
    }

    /**
     * The project the model's [answer] names: its ID, "" for scratch (`none`,
     * or an answer that names no project in the catalog), or null when it
     * said nothing (the leader picks then).
     */
    fun parse(answer: String, catalog: List<CatalogProject>): String? {
        if (answer.isBlank()) return null
        val words = answer.split(' ', '\t', '\r', '\n', '`', '"', '\'', ',', ';').filter { it.isNotEmpty() }
        if (words.firstOrNull()?.trim('.')?.equals("none", ignoreCase = true) == true) return ""
        val ids = catalog.map { it.id }.filter { it.isNotEmpty() }.toSet()
        for (w in words) {
            val trimmed = w.trimEnd('.')
            if (trimmed in ids) return trimmed
        }
        val name = answer.trim().trim('`', '"', '\'', ' ', '.')
        return catalog.firstOrNull { it.id.isNotEmpty() && it.name.equals(name, ignoreCase = true) }?.id ?: ""
    }
}
