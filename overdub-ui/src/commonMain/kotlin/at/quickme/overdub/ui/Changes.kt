package at.quickme.overdub.ui

import at.quickme.overdub.Module

/**
 * What an update changes in the app.
 *
 * @property functions their names, without packages and parameters
 * @property files images, fonts and other files of Compose
 */
class Changes(val functions: List<String>, val texts: Int, val files: List<String>) {
    val isEmpty: Boolean get() = functions.isEmpty() && texts == 0 && files.isEmpty()

    /** "3 functions, 1 text and 2 files" */
    override fun toString(): String {
        val parts = listOfNotNull(count(functions.size, "function"), count(texts, "text"), count(files.size, "file"))
        return when (parts.size) {
            0 -> "nothing"
            1 -> parts.single()
            else -> parts.dropLast(1).joinToString() + " and " + parts.last()
        }
    }

    private fun count(number: Int, name: String): String? =
        if (number == 0) null else if (number == 1) "1 $name" else "$number ${name}s"
}

/** An update has pairs: a function of the app, and the one of the update that takes its place. */
internal fun Module.changes() = Changes(
    functions = entries.filterIndexed { i, _ -> i % 2 == 1 }.mapNotNull { shortName(fns[it].name) }.distinct().sorted(),
    texts = texts.size,
    files = files.map { it.path.substringAfterLast('/') }.distinct().sorted(),
)

/**
 * `<anonymous>@org.example.Theme.colors(kotlin.Int)` is `Theme.colors`, the function around it that
 * has a name. Null for what the compiler of Compose adds.
 */
internal fun shortName(name: String): String? {
    val path = name.substringBefore('(').substringAfterLast('@').substringAfterLast('/')
    if ('$' in path) return null
    val parts = path.split('.')
    return parts.dropWhile { it.firstOrNull()?.isLowerCase() == true }.ifEmpty { parts.takeLast(1) }.joinToString(".")
}
