package at.quickme.overdub.ui

/** Where the page keeps what was chosen on it. */
interface OverdubPreferences {
    operator fun get(name: String): String?

    /** Null removes it. */
    operator fun set(name: String, value: String?)
}

/** Forgets everything when the app ends, for previews and tests. */
class TemporaryPreferences : OverdubPreferences {
    private val values = mutableMapOf<String, String>()

    override fun get(name: String): String? = values[name]

    override fun set(name: String, value: String?) {
        if (value == null) values.remove(name) else values[name] = value
    }
}
