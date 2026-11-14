package com.citius.telemetry

import android.widget.LinearLayout
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.citius.*
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.*

class RecordedTelemetryTest {
    @get:Rule val rule=createAndroidComposeRule<SectorAnalysisActivity>()
    // Test-only recorded-input fixture; no fixture or demo generator ships in the application.
    private fun fixture() {
        val ref=TelemetryLap("ref","Reference",(0..100).map {i ->
            val a=i*2*PI/100
            TelemetryPoint(i*.6,i*3.0,GeoPoint(42+sin(a)*.001,-71+cos(a)*.001),speedMps=20.0)
        })
        val lap=ref.copy(id="active",label="Recorded lap",samples=ref.samples.map {it.copy(timeSeconds=it.timeSeconds*.98)})
        val sector=SectorDefinition(0,"S1",0.0,300.0,150.0,1,"CORNER")
        val report=SectorReport("ref",listOf(sector),emptyList(),emptyList(),null,null,emptyList(),emptyList())
        rule.activity.runOnUiThread {
            rule.activity.setContent {
                var dark by remember {mutableStateOf(true)}
                RecordedTelemetryScreen(dark,listOf(ref,lap),report,false,"","","","SECTORS",remember {LinearLayout(rule.activity)},
                    {},{dark=!dark},{},{},{},{},{},{},{})
            }
        }
        rule.waitForIdle()
    }
    private fun seek(p:Float)=rule.onNodeWithContentDescription("Lap distance")
        .performSemanticsAction(SemanticsActions.SetProgress) {it(p)}
    private fun assertProgress(p:Float)=rule.onNodeWithContentDescription("Lap distance")
        .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,ProgressBarRangeInfo(p,0f..1f)))

    @Test fun emptyAnalysisDoesNotShowInventedTelemetry() {
        rule.onNodeWithText("NO LAP LOADED").assertIsDisplayed()
        rule.onNodeWithContentDescription("Lap distance").assertDoesNotExist()
        rule.onNodeWithText("IMPORT CSV").assertIsDisplayed()
    }
    @Test fun sliderUsesRecordedTimeAndUpdatesMap() {
        fixture();seek(.25f)
        assertProgress(.25f)
        rule.onNodeWithText("0:14.700").assertIsDisplayed()
        rule.onNode(hasContentDescription("Position 25 percent",substring=true)).assertExists()
    }
    @Test fun chartAndSectorShareDistanceState() {
        fixture()
        rule.onNode(hasContentDescription("Recorded speed and delta chart"))
            .performScrollTo().performTouchInput {click(center)}
        assertProgress(.5f)
        val sector=hasContentDescription("S1. Jump to sector")
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(sector)
        rule.onNode(sector).performClick()
        assertProgress(.5f)
    }
    @Test fun manualScrubbingImmediatelyPausesPlayback() {
        fixture();seek(.25f)
        rule.mainClock.autoAdvance=false
        rule.onNodeWithContentDescription("Play recorded lap").performClick()
        rule.mainClock.advanceTimeBy(1000)
        val p=rule.onNodeWithContentDescription("Lap distance").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertTrue(p>.25f)
        seek(.46f);rule.mainClock.advanceTimeBy(100)
        assertProgress(.46f)
        rule.onNodeWithContentDescription("Play recorded lap").assertExists()
        rule.mainClock.autoAdvance=true
    }
}
