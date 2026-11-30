// Package-name lists from the settings (BackgroundPolicy: background_exempt,
// background_restricted, …), the part that needs no Android. The names reach
// `sh -c` through the shell server, so anything that isn't a package name is
// dropped here, before any command is built.

package at.quickme.prism.core

object PackageNames {
    /** An Android package name: two or more segments of letters, digits and `_`, separated by dots. */
    private val NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")

    fun valid(name: String): Boolean = NAME.matches(name)

    /**
     * A setting's list: names separated by commas, new lines or spaces;
     * entries that aren't package names (`com.x;reboot`) are dropped.
     */
    fun parse(raw: String): List<String> =
        raw.split(',', '\n', '\r', '\t', ' ').map { it.trim() }.filter { it.isNotEmpty() && valid(it) }.distinct()

    /** The entries of [raw] that [parse] drops, for a warning. */
    fun rejected(raw: String): List<String> =
        raw.split(',', '\n', '\r', '\t', ' ').map { it.trim() }.filter { it.isNotEmpty() && !valid(it) }.distinct()

    /**
     * The new list for setUserControlDisabledPackages, which replaces the
     * whole list: [current] without what Prism put there before ([ours]) and
     * no longer [want]s, plus [want]. Entries someone else put there stay.
     */
    fun userControlDisabled(current: Collection<String>, ours: Collection<String>, want: Collection<String>): List<String> {
        val wanted = want.toSet()
        val dropped = ours.filter { it !in wanted }.toSet()
        return (current.filter { it !in dropped } + want).distinct()
    }
}
