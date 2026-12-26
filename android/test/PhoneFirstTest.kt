// Where the watch's costly work runs (core/PhoneFirst.kt) on a plain JVM:
// a watch and a phone that share the tasks, and a link between them.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.PhoneAway
import at.quickme.prism.core.PhoneFirst
import at.quickme.prism.core.PhoneTask
import at.quickme.prism.core.PhoneTaskFailed
import at.quickme.prism.core.Wire
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

@Serializable
private data class Order(val what: String, val times: Int = 1)

/** A device and what ran on it. */
private class Device(val watch: Boolean) {
    val ran = ArrayList<String>()
}

private fun work(name: String, alsoHere: Boolean) = PhoneTask<Device, Order, String?>(
    name, Wire.json(Order.serializer()), Wire.json(kotlinx.serialization.serializer<String?>()), alsoHere,
) { device, order ->
    device.ran += order.what
    if (order.what == "refused") throw IllegalStateException("not today")
    if (order.what == "nothing") null else order.what.repeat(order.times)
}

internal fun phoneFirstChecks() = runBlocking {
    val watch = Device(watch = true)
    val phone = Device(watch = false)
    val either = work("either", alsoHere = true)
    val phoneOnly = work("phone-only", alsoHere = false)
    var near = true
    val first = PhoneFirst<Device>({ it.watch }) { _, asked, payload ->
        val task = listOf(either, phoneOnly).firstOrNull { it.name == asked.name }
        if (!near || task == null) return@PhoneFirst null
        try {
            task.serve(phone, payload)
        } catch (e: IllegalStateException) {
            throw PhoneTaskFailed(e.message!!)
        }
    }
    suspend fun fails(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (e: Exception) {
        e
    }

    check(first.run(watch, either, Order("a", 3)) == "aaa" && phone.ran == listOf("a") && watch.ran.isEmpty(), "in range: the phone works, the watch doesn't")
    check(first.run(watch, either, Order("nothing")) == null && watch.ran.isEmpty(), "an answer of nothing is an answer: the watch doesn't do it again")
    check(fails { first.run(watch, either, Order("refused")) }?.message == "not today" && watch.ran.isEmpty(), "what failed on the phone isn't tried again on the watch")

    near = false
    check(first.run(watch, either, Order("b")) == "b" && watch.ran == listOf("b"), "out of range: the watch does it itself")
    check(fails { first.run(watch, phoneOnly, Order("c")) } is PhoneAway && watch.ran == listOf("b"), "out of range, what only the phone can: the watch says so")

    near = true
    check(first.run(watch, work("newer", alsoHere = true), Order("d")) == "d" && watch.ran.last() == "d", "a phone that doesn't know the task: the watch does it")
    check(first.byPhone == 2L && first.byWatch == 2L, "counted: ${first.byPhone} by the phone, ${first.byWatch} by the watch")

    val garbled = PhoneFirst<Device>({ it.watch }) { _, _, _ -> "{".toByteArray() }
    check(fails { garbled.run(watch, either, Order("f")) } is PhoneTaskFailed, "an answer of a version that can't be read: the task failed, not the app")

    val before = phone.ran.size
    check(first.run(phone, phoneOnly, Order("e")) == "e" && phone.ran.size == before + 1, "on the phone the same call just runs")
    println(if (failed == 0) "all phone first checks passed" else "$failed phone first check(s) failed")
    kotlin.check(failed == 0) { "Phone first: $failed failed" }
}
