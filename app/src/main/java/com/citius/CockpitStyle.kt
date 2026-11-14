package com.citius

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import androidx.core.view.WindowCompat

/** Shared palette for Compose, device setup, session dialogs, and map chrome. */
class CockpitStyle(context: Context) {
    val dark = context.getSharedPreferences("appearance",Context.MODE_PRIVATE).getBoolean("dark",true)
    val background = Color.parseColor(if(dark)"#0E1116" else "#F8FAFC")
    val surface = Color.parseColor(if(dark)"#161B22" else "#FFFFFF")
    val inset = Color.parseColor(if(dark)"#1F2630" else "#F1F5F9")
    val outline = Color.parseColor(if(dark)"#2B3440" else "#CBD5E1")
    val text = Color.parseColor(if(dark)"#F1F5F9" else "#0F172A")
    val muted = Color.parseColor(if(dark)"#94A3B8" else "#475569")
    val primary = Color.parseColor(if(dark)"#38BDF8" else "#0369A1")
    val slower = Color.parseColor(if(dark)"#FB923C" else "#C2410C")
    val best = Color.parseColor(if(dark)"#FACC15" else "#854D0E")
    val teal = Color.parseColor(if(dark)"#2DD4BF" else "#0F766E")

    fun shape(context:Context,color:Int) = GradientDrawable().apply {
        setColor(color);cornerRadius=14*context.resources.displayMetrics.density
        setStroke((context.resources.displayMetrics.density+.5f).toInt(),outline)
    }
    fun applyWindow(activity:Activity) {
        @Suppress("DEPRECATION")
        activity.window.statusBarColor=background
        @Suppress("DEPRECATION")
        activity.window.navigationBarColor=background
        WindowCompat.getInsetsController(activity.window,activity.window.decorView).apply {
            isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark
        }
    }
    companion object {
        fun prepare(activity:Activity) {
            val dark=CockpitStyle(activity).dark
            activity.setTheme(if(dark)R.style.Theme_Citius else R.style.Theme_Citius_Daylight)
        }
        fun toggle(activity:Activity) {
            activity.getSharedPreferences("appearance",Context.MODE_PRIVATE).edit()
                .putBoolean("dark",!CockpitStyle(activity).dark).apply()
            activity.recreate()
        }
        fun typography(view:TextView,heading:Boolean=false,numeric:Boolean=false) {
            view.typeface=Typeface.create(if(numeric)"monospace" else "sans-serif",if(heading)Typeface.BOLD else Typeface.NORMAL)
            view.fontFeatureSettings="tnum"
        }
    }
}
