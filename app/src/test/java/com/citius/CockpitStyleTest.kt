package com.citius

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.util.DisplayMetrics
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class CockpitStyleTest {
    private fun prefs(dark: Boolean): SharedPreferences {
        val editor = mock<SharedPreferences.Editor>()
        whenever(editor.putBoolean("dark", !dark)).thenReturn(editor)
        return mock {
            on { getBoolean("dark", true) } doReturn dark
            on { edit() } doReturn editor
        }
    }

    private fun context(dark: Boolean): Context {
        val sharedPrefs = prefs(dark) // Hoisted: stubbing inside doReturn would nest.
        val metrics = DisplayMetrics().apply { density = 2f }
        val resources = mock<Resources> {
            on { displayMetrics } doReturn metrics
        }
        return mock {
            on { getSharedPreferences("appearance", Context.MODE_PRIVATE) } doReturn sharedPrefs
            on { getResources() } doReturn resources
        }
    }

    @Test fun paletteFollowsTheDarkPreference() {
        val dark = CockpitStyle(context(dark = true))
        assertTrue(dark.dark)

        val light = CockpitStyle(context(dark = false))
        assertFalse(light.dark)
    }

    @Test fun shapeBuildsAStrokeDrawable() {
        assertNotNull(CockpitStyle(context(dark = true)).shape(context(dark = true), 0xFF38BDF8.toInt()))
    }

    @Test fun typographyAppliesTypefaceAndTabularNumbers() {
        val text = mock<TextView>()
        CockpitStyle.typography(text, heading = true, numeric = true)
        verify(text).setFontFeatureSettings("tnum")

        CockpitStyle.typography(text)
        verify(text, org.mockito.kotlin.times(2)).setFontFeatureSettings("tnum")
    }

    @Test fun prepareSelectsTheThemeAndToggleFlipsThePreference() {
        val activity = mock<Activity>()
        val editor = mock<SharedPreferences.Editor>()
        whenever(editor.putBoolean("dark", false)).thenReturn(editor)
        val prefs = mock<SharedPreferences>()
        whenever(prefs.getBoolean("dark", true)).thenReturn(true)
        whenever(prefs.edit()).thenReturn(editor)
        whenever(activity.getSharedPreferences("appearance", Context.MODE_PRIVATE)).thenReturn(prefs)

        CockpitStyle.prepare(activity)
        verify(activity).setTheme(R.style.Theme_Citius)

        CockpitStyle.toggle(activity)
        verify(editor).putBoolean("dark", false)
        verify(activity).recreate()
    }
}
