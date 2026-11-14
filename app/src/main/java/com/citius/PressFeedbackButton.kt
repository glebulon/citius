package com.citius

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.Button
import androidx.core.graphics.ColorUtils

/** Acknowledges input immediately; the flash does not imply command completion. */
class PressFeedbackButton(context: Context) : Button(context) {
    private val clearFeedback = Runnable { isActivated = false }

    init {
        val style = CockpitStyle(context)
        val highlight = style.shape(context, ColorUtils.blendARGB(style.surface, style.primary, .28f)).apply {
            setStroke((2 * resources.displayMetrics.density).toInt(), style.primary)
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), style.shape(context, style.surface))
            addState(intArrayOf(android.R.attr.state_pressed), highlight)
            addState(intArrayOf(android.R.attr.state_activated), highlight.constantState!!.newDrawable().mutate())
            addState(intArrayOf(android.R.attr.state_focused), highlight.constantState!!.newDrawable().mutate())
            addState(intArrayOf(), style.shape(context, style.surface))
        }
        backgroundTintList = null
        background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(style.primary, 90)),
            states, style.shape(context, android.graphics.Color.WHITE))
    }

    override fun performClick(): Boolean {
        if (isEnabled) {
            removeCallbacks(clearFeedback)
            isActivated = true
            postDelayed(clearFeedback, 220)
        }
        return super.performClick()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(clearFeedback)
        isActivated = false
        super.onDetachedFromWindow()
    }
}
