package com.citius.telemetry

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import com.citius.R

data class RecorderReadout(
    val title:String="READY TO RECORD",val clock:String="READY",val delta:String="",
    val detail:String="Choose a track to start a session.",val log:String="",
    val speed:String="—",val gpsRate:String="—",val satellites:String="—",val best:String="—",
    val gps:String="GPS · OFF",val obd:String="OBD · OFF",val camera:String="CAM · OFF",
    val active:Boolean=false,val stage:String?=null,val canStage:Boolean=false,val sessions:String="SESSIONS",
)

@Composable
fun RecorderDashboard(dark:Boolean, read:()->RecorderReadout, onTheme:()->Unit,
    onSession:()->Unit,onTracks:()->Unit,onSessions:()->Unit,onAnalyze:()->Unit,
    onSetup:()->Unit,onStage:()->Unit,onResults:()->Unit) {
    var state by remember { mutableStateOf(read()) }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        while(true) { state=read();delay(50) }
    } }
    CitiusTelemetryTheme(dark) {
        val colors=MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Image(
                    painter=painterResource(R.drawable.citius_logo),
                    contentDescription="Citius logo",
                    modifier=Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
                )
                Column(Modifier.weight(1f).padding(start=10.dp)) {
                    Text("CITIUS",fontSize=21.sp,fontFamily=BrandFontFamily,fontWeight=FontWeight.ExtraBold)
                    CockpitLabel(if(state.active)"● SESSION ACTIVE" else "PIT WALL • RECORDER")
                }
                CockpitTextButton(onClick=onTheme) { Text(if(dark)"DAYLIGHT" else "CARBON",fontSize=10.sp) }
                CockpitTextButton(onClick=onSetup) { Text("SETUP",fontSize=11.sp) }
            }
            CockpitPanel {
                Row(verticalAlignment=Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        CockpitLabel(state.title)
                        CockpitNumber(state.clock,30)
                    }
                    Column(horizontalAlignment=Alignment.End) {
                        CockpitLabel("SESSION BEST")
                        CockpitNumber(state.best,14)
                        if(state.delta.isNotEmpty())CockpitNumber("${if(state.delta.startsWith("-"))"▼" else "▲"} ${state.delta}s",16,
                            if(state.delta.startsWith("-"))LocalTelemetryColors.current.faster else LocalTelemetryColors.current.slower)
                    }
                }
                Text(state.detail,fontSize=12.sp,color=colors.onSurfaceVariant)
                if(state.stage!=null)CockpitOutlinedButton(onClick=onStage,enabled=state.canStage,modifier=Modifier.fillMaxWidth()) { Text(state.stage!!) }
                CockpitButton(onClick=onSession,modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(12.dp)) {
                    Text(if(state.active)"■  END SESSION" else "▶  START SESSION",fontWeight=FontWeight.Bold)
                }
                if(state.active)CockpitTextButton(onClick=onResults) { Text("SESSION RESULTS") }
            }
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                listOf("SPEED MPH" to state.speed,"GPS Hz" to state.gpsRate,"SATELLITES" to state.satellites).forEach { (label,value) ->
                    Surface(Modifier.weight(1f),shape=RoundedCornerShape(12.dp),color=colors.surfaceVariant,border=BorderStroke(1.dp,colors.outline)) {
                        Column(Modifier.padding(10.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                            CockpitLabel(label);CockpitNumber(value,17)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                listOf("TRACKS" to onTracks,state.sessions to onSessions,"ANALYZE" to onAnalyze).forEach { (label,action) ->
                    CockpitOutlinedButton(onClick=action,modifier=Modifier.weight(1f),contentPadding=PaddingValues(5.dp),shape=RoundedCornerShape(10.dp)) {
                        Text(label,fontSize=10.sp)
                    }
                }
            }
            CockpitPanel {
                CockpitLabel("EQUIPMENT • TAP TO CONFIGURE")
                CockpitActionSurface(onClick=onSetup,modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(10.dp)) {
                    Column(Modifier.fillMaxWidth().padding(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Text("${state.gps}    ${state.obd}",fontSize=11.sp,color=colors.primary)
                        Text(state.camera,fontSize=11.sp,color=colors.primary)
                    }
                }
                Text(state.log,fontSize=11.sp,color=colors.onSurfaceVariant,style=NumericStyle)
            }
        }
    }
}

@Composable
internal fun CockpitPanel(content:@Composable ColumnScope.()->Unit) {
    Surface(modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp),
        border=BorderStroke(1.dp,MaterialTheme.colorScheme.outline),shadowElevation=0.dp) {
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
    }
}
@Composable
internal fun CockpitLabel(text:String,modifier:Modifier=Modifier) {
    Text(text,modifier,fontSize=10.sp,fontWeight=FontWeight.Bold,color=MaterialTheme.colorScheme.onSurfaceVariant,style=NumericStyle)
}
@Composable
internal fun CockpitNumber(text:String,size:Int=14,color:androidx.compose.ui.graphics.Color=MaterialTheme.colorScheme.onSurface) {
    Text(text,fontSize=size.sp,fontWeight=FontWeight.ExtraBold,color=readableTelemetryInk(color),style=NumericStyle)
}
