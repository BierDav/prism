package com.swmansion.enriched.markdown

import android.animation.ValueAnimator
import android.os.SystemClock
import android.text.Spannable
import android.text.Spanned
import android.view.View
import android.widget.TextView
import com.swmansion.enriched.markdown.spans.FadeInSpan

/**
 * Prism: while a document arrives ([EnrichedMarkdown.setStreaming]), what each render adds at its
 * end fades in: the new words of a text, and a table or code block as a whole. The text is laid
 * out in full at once, so nothing moves as it fades, and what is there already never fades again.
 * The first render doesn't fade (the app's row does), nor does any with animations off.
 */
internal class TextArrivals(
  private val host: View,
) {
  private class Arrival(
    val from: Int,
    val at: Long,
  )

  private class Fading(
    val arrival: Arrival,
    val view: TextView,
    val start: Int,
    val end: Int,
  ) {
    val span = FadeInSpan()
  }

  private val arrivals = ArrayList<Arrival>()
  private val fading = ArrayList<Fading>()
  private var known = emptyList<View>()
  private var length = 0
  private var wasArriving = false
  private val frame = Runnable { step() }

  /** [views] show the newest render now; [arriving] while more is to come. */
  fun rendered(
    views: List<View>,
    arriving: Boolean,
  ) {
    clearSpans()
    val before = length
    length = views.sumOf(::lengthOf)
    // What was fading and is gone again, should the text get shorter.
    arrivals.removeAll { it.from >= length }
    // The last words come with the render that ends the stream.
    if ((arriving || wasArriving) && before > 0 && ValueAnimator.areAnimatorsEnabled()) {
      if (length > before) arrivals += Arrival(before, SystemClock.uptimeMillis())
      for (view in views) {
        if (view is TextView || view in known) continue
        view.alpha = 0f
        view.animate().alpha(1f).duration = FADE_MS
      }
    }
    known = views.toList()
    wasArriving = arriving
    placeSpans(views)
    step()
  }

  fun reset() {
    clearSpans()
    arrivals.clear()
    known = emptyList()
    length = 0
    wasArriving = false
  }

  private fun placeSpans(views: List<View>) {
    arrivals.forEachIndexed { i, arrival ->
      val until = arrivals.getOrNull(i + 1)?.from ?: length
      var offset = 0
      for (view in views) {
        val end = offset + lengthOf(view)
        if (view is TextView && arrival.from < end && until > offset) {
          fading += Fading(arrival, view, (arrival.from - offset).coerceAtLeast(0), minOf(until, end) - offset)
        }
        offset = end
      }
    }
  }

  private fun step() {
    host.removeCallbacks(frame)
    val now = SystemClock.uptimeMillis()
    // Off the screen no frame comes to finish it.
    val over = { arrival: Arrival -> now - arrival.at >= FADE_MS || !host.isAttachedToWindow }
    fading.removeAll { one ->
      val text = one.view.text as? Spannable
      val gone = text == null || one.end > text.length || over(one.arrival)
      if (gone) {
        text?.removeSpan(one.span)
      } else {
        val left = 1f - (now - one.arrival.at).toFloat() / FADE_MS
        one.span.alpha = 1f - left * left
        // Set again, the text view draws it anew.
        text?.setSpan(one.span, one.start, one.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
      gone
    }
    arrivals.removeAll(over)
    if (fading.isNotEmpty()) host.postOnAnimation(frame)
  }

  private fun clearSpans() {
    host.removeCallbacks(frame)
    fading.forEach { (it.view.text as? Spannable)?.removeSpan(it.span) }
    fading.clear()
  }

  /** A table or a code block counts as one character. */
  private fun lengthOf(view: View): Int = (view as? TextView)?.text?.length ?: 1

  private companion object {
    const val FADE_MS = 220L
  }
}
