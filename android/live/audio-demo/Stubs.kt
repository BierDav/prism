// What Live's audio needs of the app, without the app: logcat alone.
package at.quickme.prism

object Log {
    fun i(tag: String, message: String) = android.util.Log.i(tag, message)
    fun w(tag: String, message: String, error: Throwable? = null) = android.util.Log.w(tag, message, error)
}
