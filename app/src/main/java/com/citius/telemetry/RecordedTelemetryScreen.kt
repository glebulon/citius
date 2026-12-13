@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.citius.telemetry

import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.citius.*
import java.util.Locale
import kotlin.math.*

private fun n(v:Double?,digits:Int=1)=v?.takeIf { it.isFinite() }?.let { String.format(Locale.US,"%.${digits}f",it) } ?: "—"
private fun clock(v:Double?):String {
    if(v==null || !v.isFinite())return "—:——.———"
    val ms=(v*1000).roundToLong().coerceAtLeast(0)
    return String.format(Locale.US,"%d:%02d.%03d",ms/60000,ms/1000%60,ms%1000)
}
private fun signed(v:Double?)=v?.let { "${if(it<=0)"▼ −" else "▲ +"}${n(abs(it),3)}s" } ?: "NO REFERENCE"

@Composable
fun RecordedTelemetryScreen(dark:Boolean,laps:List<TelemetryLap>,report:SectorReport?,busy:Boolean,
    status:String,notes:String,warnings:String,mode:String,table:LinearLayout,
    onBack:()->Unit,onTheme:()->Unit,onSessions:()->Unit,onImport:()->Unit,onClear:()->Unit,
    onRefresh:()->Unit,onReference:()->Unit,onMode:()->Unit,onSector:(SectorDefinition)->Unit) {
    var chosenId by rememberSaveable { mutableStateOf<String?>(null) }
    var progress by rememberSaveable { mutableFloatStateOf(0f) }
    var playing by rememberSaveable { mutableStateOf(false) }
    var showLaps by remember { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    var showNotes by rememberSaveable { mutableStateOf(false) }
    val active=laps.firstOrNull { it.id==chosenId } ?: laps.lastOrNull()
    val reference=laps.firstOrNull { it.id==report?.referenceLapId && it.id!=active?.id }
    val timeline=remember(active,reference) { active?.let { RecordedTimeline(it,reference) } }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playing,timeline,lifecycle) {
        val data=timeline ?: return@LaunchedEffect
        if(playing)lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var previous=withFrameNanos { it }
            var elapsed=data.at(progress)?.let(data::elapsed) ?: 0.0
            while(playing) {
                val now=withFrameNanos { it }
                if(!playing)break
                elapsed+=((now-previous)/1e9).coerceAtMost(.1)
                previous=now
                progress=data.progressAtTime(elapsed)
                if(elapsed>=data.duration)playing=false
            }
        }
    }
    val seek:(Float)->Unit={progress=it.coerceIn(0f,1f);playing=false}
    CitiusTelemetryTheme(dark) {
        val scheme=MaterialTheme.colorScheme
        Scaffold(containerColor=scheme.background,topBar={
            Column(Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    CockpitTextButton(onClick=onBack,modifier=Modifier.size(48.dp)) { Text("‹",fontSize=30.sp,modifier=Modifier.semantics {contentDescription="Back to recorder"}) }
                    Column(Modifier.weight(1f)) {
                        Text("CITIUS",fontSize=19.sp,fontFamily=BrandFontFamily,fontWeight=FontWeight.ExtraBold)
                        CockpitLabel("TELEMETRY ANALYSIS")
                    }
                    CockpitActionSurface(color=scheme.surfaceVariant,shape=RoundedCornerShape(12.dp),border=BorderStroke(1.dp,scheme.outline),onClick=onReference) {
                        Column(Modifier.padding(8.dp),horizontalAlignment=Alignment.End) {
                            CockpitLabel("VS REF ${reference?.label?.take(18) ?: "SELECT LAP"}")
                            CockpitNumber(clock(timeline?.referenceDuration),12)
                        }
                    }
                    CockpitTextButton(onClick=onTheme) { Text(if(dark)"DAY" else "NIGHT",fontSize=10.sp) }
                }
                HorizontalDivider(color=scheme.outline)
            }
        },bottomBar={
            if(timeline!=null && timeline.samples.size>1)Surface(color=scheme.surface) {
                Column {
                    HorizontalDivider(color=scheme.outline)
                    Row(Modifier.navigationBarsPadding().padding(horizontal=16.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                        CockpitOutlinedButton(onClick={if(progress>=1)progress=0f;playing=!playing},modifier=Modifier.size(48.dp),
                            shape=RoundedCornerShape(12.dp),contentPadding=PaddingValues(0.dp)) {
                            Text(if(playing)"Ⅱ" else "▶",modifier=Modifier.semantics {contentDescription=if(playing)"Pause replay" else "Play recorded lap"})
                        }
                        Slider(value=progress,onValueChange=seek,thumb={
                            Box(Modifier.size(22.dp).border(2.dp,scheme.outline,RoundedCornerShape(11.dp)).padding(4.dp).background(scheme.primary,RoundedCornerShape(8.dp)))
                        },track={ state ->
                            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                                drawLine(scheme.outline,Offset(0f,center.y),Offset(size.width,center.y),size.height,cap=StrokeCap.Round)
                                drawLine(scheme.primary,Offset(0f,center.y),Offset(size.width*state.value,center.y),size.height,cap=StrokeCap.Round)
                            }
                        },modifier=Modifier.weight(1f).padding(horizontal=10.dp).semantics {contentDescription="Lap distance"})
                        CockpitNumber("${(progress*100).roundToInt()}%",12)
                    }
                }
            }
        }) { insets ->
            Box(Modifier.fillMaxSize().padding(insets),contentAlignment=Alignment.TopCenter) {
                LazyColumn(Modifier.widthIn(max=700.dp).fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    item {
                        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            CockpitOutlinedButton(onClick=onSessions,enabled=!busy,modifier=Modifier.weight(1f),contentPadding=PaddingValues(6.dp)) { Text("SESSIONS",fontSize=10.sp) }
                            CockpitOutlinedButton(onClick=onImport,enabled=!busy,modifier=Modifier.weight(1f),contentPadding=PaddingValues(6.dp)) { Text("IMPORT CSV",fontSize=10.sp) }
                            CockpitOutlinedButton(onClick=onRefresh,enabled=!busy,modifier=Modifier.weight(1f),contentPadding=PaddingValues(6.dp)) { Text("REFRESH",fontSize=10.sp) }
                        }
                    }
                    if(status.isNotBlank())item { Text(status,fontSize=12.sp,color=scheme.onSurfaceVariant) }
                    if(busy)item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if(timeline==null || timeline.samples.size<2) {
                        item { CockpitPanel {
                            CockpitLabel("YOUR RECORDED TELEMETRY")
                            CockpitNumber("NO LAP LOADED",22)
                            Text("Choose a recorded session or import lap CSVs to see the GPS heatmap, sector splits and synchronized traces.",fontSize=14.sp)
                            Text("Unavailable vehicle channels stay blank.",fontSize=12.sp,color=scheme.onSurfaceVariant)
                        } }
                    } else {
                        item {
                            Box {
                                CockpitOutlinedButton(onClick={showLaps=true},modifier=Modifier.fillMaxWidth()) { Text(active?.label ?: "SELECT LAP",fontSize=12.sp) }
                                DropdownMenu(expanded=showLaps,onDismissRequest={showLaps=false}) {
                                    laps.forEach { lap -> DropdownMenuItem(text={Text(lap.label)},onClick={chosenId=lap.id;seek(0f);showLaps=false}) }
                                }
                            }
                        }
                        item { RecordedSplit(timeline,progress,report,seek) }
                        item { RecordedTrack(timeline,progress,report,seek) }
                        item { RecordedCharts(timeline,progress,report,seek) }
                        if(report!=null)item {
                            SectorDeltaTable(timeline,report,onSector)
                        }
                        item {
                            CockpitOutlinedButton(onClick={details=!details},modifier=Modifier.fillMaxWidth()) { Text(if(details)"HIDE COMPARISON TABLE" else "FULL COMPARISON TABLE") }
                        }
                        if(details) {
                            item { CockpitOutlinedButton(onClick=onMode) { Text("TABLE: $mode") } }
                            item { AndroidView(factory={ context ->
                                (table.parent as? ViewGroup)?.removeView(table)
                                HorizontalScrollView(context).apply { addView(table) }
                            },modifier=Modifier.fillMaxWidth().wrapContentHeight()) }
                        }
                    }
                    item {
                        CockpitTextButton(onClick={showNotes=!showNotes}) { Text(if(showNotes)"HIDE SOURCE NOTES" else "SOURCE NOTES & WARNINGS",fontSize=11.sp) }
                        if(showNotes)Text(listOf(notes,warnings).filter {it.isNotBlank()}.joinToString("\n\n"),fontSize=11.sp,color=scheme.onSurfaceVariant)
                    }
                    item { CockpitTextButton(onClick=onClear,enabled=!busy) { Text("CLEAR IMPORTED SELECTION",fontSize=11.sp) } }
                }
            }
        }
    }
}

@Composable
private fun RecordedSplit(data:RecordedTimeline,progress:Float,report:SectorReport?,seek:(Float)->Unit) {
    val c=LocalTelemetryColors.current;val scheme=MaterialTheme.colorScheme
    val point=data.at(progress);val delta=data.delta(progress)
    val tone=if(delta!=null && delta>0)c.slower else c.faster
    val result=report?.laps?.firstOrNull {it.lapId==data.lap.id}
    val refResult=report?.laps?.firstOrNull {it.lapId==data.reference?.id}
    val sector=report?.sectors?.firstOrNull { point!=null && point.distanceMeters<=it.endDistanceM }
    CockpitPanel {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                CockpitLabel(if(progress>=1)"RECORDED DURATION" else "ELAPSED SPLIT${sector?.let { " • ${it.label}" } ?: ""}")
                CockpitNumber(clock(point?.let(data::elapsed)),28)
                CockpitLabel("Recorded total: ${clock(data.duration)}")
            }
            if(delta!=null)Column(horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Surface(color=tone.copy(alpha=.15f),shape=RoundedCornerShape(12.dp),border=BorderStroke(1.dp,tone)) {
                    Box(Modifier.padding(9.dp)) { CockpitNumber(signed(delta),15,tone) }
                }
                CockpitLabel(if(delta<=0)"FASTER THAN REF" else "SLOWER THAN REF")
            }
        }
        if(!report?.sectors.isNullOrEmpty()) {
            HorizontalDivider(color=scheme.outline)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                report!!.sectors.forEach { s ->
                    val metrics=result?.sectors?.firstOrNull {it.sectorIndex==s.index}
                    val ref=refResult?.sectors?.firstOrNull {it.sectorIndex==s.index}
                    val diff=metrics?.timeSeconds?.let {t->ref?.timeSeconds?.let {t-it}}
                    val best=report.bests.any {it.sectorIndex==s.index && it.lapId==data.lap.id}
                    val color=if(best)c.sessionBest else if(diff!=null && diff>0)c.slower else c.faster
                    CockpitActionSurface(onClick={seek(data.progressAtDistance(s.apexDistanceM))},modifier=Modifier.width(104.dp),
                        color=color.copy(alpha=.12f),shape=RoundedCornerShape(12.dp),border=BorderStroke(1.dp,color)) {
                        Column(Modifier.padding(9.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            CockpitLabel("S${s.index+1} ${if(best)"★" else if(diff!=null && diff>0)"▲" else ""}")
                            CockpitNumber("${n(metrics?.timeSeconds,3)}s",13)
                            CockpitNumber(if(diff==null)"—" else signed(diff),10,color)
                        }
                    }
                }
            }
        }
    }
}

private fun trackPosition(point:TelemetryPoint,data:RecordedTimeline,w:Float,h:Float):Offset {
    val latitudeScale=cos(Math.toRadians((data.minLatitude+data.maxLatitude)/2))
    val dx=((data.maxLongitude-data.minLongitude)*latitudeScale).coerceAtLeast(1e-7)
    val dy=(data.maxLatitude-data.minLatitude).coerceAtLeast(1e-7)
    val scale=min((w-40)/dx,(h-44)/dy)
    return Offset(((w-dx*scale)/2+(point.position.longitude-data.minLongitude)*latitudeScale*scale).toFloat(),
        ((h-dy*scale)/2+(data.maxLatitude-point.position.latitude)*scale).toFloat())
}

@Composable
private fun RecordedTrack(data:RecordedTimeline,progress:Float,report:SectorReport?,seek:(Float)->Unit) {
    val c=LocalTelemetryColors.current;val scheme=MaterialTheme.colorScheme
    val speeds=data.samples.mapNotNull {it.speedMps};val low=speeds.minOrNull() ?: 0.0;val high=speeds.maxOrNull() ?: 1.0
    val current=data.at(progress)
    fun speedTone(speed:Double?):Color {
        if(speed==null)return c.reference
        val fraction=((speed-low)/(high-low).coerceAtLeast(.01)).toFloat().coerceIn(0f,1f)
        return if(fraction<.5f)lerp(c.heatLow,c.heatMid,fraction*2) else lerp(c.heatMid,c.heatHigh,(fraction-.5f)*2)
    }
    CockpitPanel {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
            CockpitLabel("GPS TRACK HEATMAP")
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                CockpitNumber(n(speeds.minOrNull()?.times(2.236936),0),9)
                Box(Modifier.size(50.dp,5.dp).background(Brush.horizontalGradient(listOf(c.heatLow,c.heatMid,c.heatHigh))))
                CockpitNumber("${n(speeds.maxOrNull()?.times(2.236936),0)} MPH",9)
            }
        }
        Canvas(Modifier.fillMaxWidth().height(180.dp).background(scheme.surfaceVariant,RoundedCornerShape(12.dp))
            .border(1.dp,scheme.outline,RoundedCornerShape(12.dp)).semantics {
                contentDescription="Recorded GPS track. Position ${(progress*100).roundToInt()} percent. Use lap distance slider to navigate."
            }.pointerInput(data) { detectTapGestures { tap ->
                data.samples.minByOrNull { (trackPosition(it,data,size.width.toFloat(),size.height.toFloat())-tap).getDistanceSquared() }?.let {seek(data.progress(it))}
            } }) {
            repeat(7) { i ->
                drawLine(scheme.outline.copy(alpha=.3f),Offset(i*size.width/6,0f),Offset(i*size.width/6,size.height),.5.dp.toPx())
                drawLine(scheme.outline.copy(alpha=.3f),Offset(0f,i*size.height/6),Offset(size.width,i*size.height/6),.5.dp.toPx())
            }
            data.samples.zipWithNext().forEach { (a,b) ->
                val from=trackPosition(a,data,size.width,size.height);val to=trackPosition(b,data,size.width,size.height)
                drawLine(c.casing,from,to,9.dp.toPx(),cap=StrokeCap.Round)
                drawLine(speedTone(b.speedMps),from,to,5.dp.toPx(),cap=StrokeCap.Round)
            }
            val start=trackPosition(data.samples.first(),data,size.width,size.height)
            drawLine(scheme.onSurface,start-Offset(0f,8.dp.toPx()),start+Offset(0f,8.dp.toPx()),2.dp.toPx())
            drawLabel("START",start+Offset(4.dp.toPx(),15.dp.toPx()),scheme.onSurfaceVariant)
            // Sector gates get dots always but labels only where they do not
            // collide — on tight circuits full labels pile up into unreadable
            // noise. Numbers only; the sector list below carries the names.
            val placed=mutableListOf<Offset>()
            report?.sectors?.forEach { s ->
                data.at(data.progressAtDistance(s.endDistanceM))?.let {
                    val o=trackPosition(it,data,size.width,size.height)
                    drawCircle(scheme.onSurface,2.5.dp.toPx(),o)
                    val anchor=o+Offset(5.dp.toPx(),-4.dp.toPx())
                    val crowded=placed.any { p -> abs(p.x-anchor.x)<14.dp.toPx() && abs(p.y-anchor.y)<10.dp.toPx() }
                    if(!crowded) {
                        drawLabel("${s.index+1}",anchor,scheme.onSurfaceVariant)
                        placed+=anchor
                    }
                }
            }
            current?.let {
                val o=trackPosition(it,data,size.width,size.height)
                drawCircle(c.faster.copy(alpha=.3f),12.dp.toPx(),o)
                drawCircle(c.faster,5.5.dp.toPx(),o)
                drawCircle(Color.White,5.5.dp.toPx(),o,style=Stroke(2.dp.toPx()))
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            listOf("SPEED MPH" to n(current?.speedMps?.times(2.236936)),"LAT G" to n(current?.lateralG,2),
                "GEAR" to "—","LAP DIST" to "${n(progress*100.0)}%").forEach { (label,value) ->
                Surface(Modifier.weight(1f),color=scheme.surfaceVariant,shape=RoundedCornerShape(12.dp),border=BorderStroke(1.dp,scheme.outline)) {
                    Column(Modifier.padding(vertical=10.dp,horizontal=3.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        CockpitLabel(label);CockpitNumber(value,12)
                    }
                }
            }
        }
    }
}

private fun Modifier.recordedScrub(data:RecordedTimeline,seek:(Float)->Unit):Modifier =
    pointerInput(data) { detectTapGestures { seek(((it.x-8.dp.toPx())/(size.width-16.dp.toPx())).coerceIn(0f,1f)) } }
        .pointerInput(data) { detectHorizontalDragGestures(onDragStart={ seek(((it.x-8.dp.toPx())/(size.width-16.dp.toPx())).coerceIn(0f,1f)) },
            onHorizontalDrag={ change,_->change.consume();seek(((change.position.x-8.dp.toPx())/(size.width-16.dp.toPx())).coerceIn(0f,1f)) }) }

@Composable
private fun RecordedCharts(data:RecordedTimeline,progress:Float,report:SectorReport?,seek:(Float)->Unit) {
    val c=LocalTelemetryColors.current;val scheme=MaterialTheme.colorScheme
    val active=data.at(progress);val ref=data.referenceAt(progress)
    CockpitPanel {
        CockpitLabel("━ SPEED   ┄ REFERENCE   ▧ Δ TIME")
        CockpitNumber("${n(active?.speedMps?.times(2.236936))} vs ${n(ref?.speedMps?.times(2.236936))} MPH",12,c.faster)
        RecordedChart(data,progress,report,seek,false)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            CockpitLabel("ACCELERATOR PEDAL")
            CockpitNumber("${n(active?.pedalPercent,0)}%",12,c.faster)
        }
        RecordedChart(data,progress,report,seek,true)
        Text("Brake pressure and gear are not present in this telemetry source. Missing channels are shown as —.",fontSize=10.sp,color=scheme.onSurfaceVariant)
        CockpitLabel("DRAG EITHER CHART TO SCRUB • DISTANCE 0–100%")
    }
}

@Composable
private fun RecordedChart(data:RecordedTimeline,progress:Float,report:SectorReport?,seek:(Float)->Unit,pedal:Boolean) {
    val c=LocalTelemetryColors.current;val scheme=MaterialTheme.colorScheme
    val maxSpeed=remember(data) {(data.samples.mapNotNull {it.speedMps}+data.reference?.samples.orEmpty().mapNotNull {it.speedMps}).maxOrNull()?.coerceAtLeast(1.0) ?: 1.0}
    val deltaSamples=remember(data) {data.samples.map { data.progress(it) }.map {it to data.delta(it)}}
    val maxDelta=remember(deltaSamples) {deltaSamples.mapNotNull {it.second?.let(::abs)}.maxOrNull()?.coerceAtLeast(.01) ?: .01}
    Canvas(Modifier.fillMaxWidth().height(116.dp).background(scheme.surfaceVariant,RoundedCornerShape(12.dp))
        .border(1.dp,scheme.outline,RoundedCornerShape(12.dp)).semantics {
            contentDescription=if(pedal)"Recorded accelerator pedal chart" else "Recorded speed and delta chart"
        }.recordedScrub(data,seek)) {
        val left=8.dp.toPx();val width=size.width-2*left;val top=12.dp.toPx();val height=size.height-28.dp.toPx();val bottom=top+height
        fun x(p:Float)=left+p*width
        fun y(v:Double)=top+(1-v/(if(pedal)100.0 else maxSpeed)).toFloat()*height*(if(pedal)1f else .64f)
        val zero=top+height*.74f
        fun dy(v:Double)=zero+(v/maxDelta).toFloat()*height*.20f
        val dash=PathEffect.dashPathEffect(floatArrayOf(10f,8f))
        repeat(3) { i -> drawLine(scheme.outline,Offset(left,top+height*i/2),Offset(left+width,top+height*i/2),1.dp.toPx()) }
        report?.sectors?.dropLast(1)?.forEach { s ->
            val at=x(data.progressAtDistance(s.endDistanceM))
            drawLine(scheme.onSurfaceVariant.copy(alpha=.4f),Offset(at,top),Offset(at,bottom),1.dp.toPx(),pathEffect=dash)
        }
        fun drawSegments(points:List<Pair<Float,Double?>>,color:Color,dashed:Boolean=false,delta:Boolean=false) {
            points.zipWithNext().forEach { (a,b) ->
                if(a.second!=null && b.second!=null) {
                    val from=Offset(x(a.first),if(delta)dy(a.second!!) else y(a.second!!))
                    val to=Offset(x(b.first),if(delta)dy(b.second!!) else y(b.second!!))
                    if(delta || pedal) {
                        val base=if(delta)zero else bottom
                        val path=Path().apply {moveTo(from.x,base);lineTo(from.x,from.y);lineTo(to.x,to.y);lineTo(to.x,base);close()}
                        if(delta) {
                            clipRect(left,top,left+width,zero) {drawPath(path,c.faster.copy(alpha=.24f))}
                            clipRect(left,zero,left+width,bottom) {drawPath(path,c.slower.copy(alpha=.3f))}
                        } else drawPath(path,Brush.verticalGradient(listOf(color.copy(alpha=.25f),Color.Transparent),top,bottom))
                    }
                    drawLine(color,from,to,if(dashed || delta)1.5.dp.toPx() else 2.dp.toPx(),pathEffect=if(dashed)dash else null)
                }
            }
        }
        val points=data.samples.map {data.progress(it) to if(pedal)it.pedalPercent else it.speedMps}
        if(!pedal) {
            drawLine(scheme.onSurfaceVariant.copy(alpha=.4f),Offset(left,zero),Offset(left+width,zero),1.dp.toPx())
            drawSegments(deltaSamples,scheme.onSurfaceVariant,delta=true)
            val refs=data.samples.map {val p=data.progress(it);p to data.referenceAt(p)?.speedMps}
            // One continuous dashed path, preserving dash cadence along the full reference trace.
            val path=Path();var started=false
            refs.forEach { (p,v) ->if(v==null)started=false else if(!started) {path.moveTo(x(p),y(v));started=true} else path.lineTo(x(p),y(v)) }
            drawPath(path,c.reference,style=Stroke(1.5.dp.toPx(),pathEffect=dash))
        }
        drawSegments(points,c.faster)
        if(points.none {it.second!=null})drawLabel("CHANNEL NOT RECORDED",Offset(left+12.dp.toPx(),top+height*.5f),scheme.onSurfaceVariant)
        val scrub=x(progress)
        drawLine(scheme.onSurface,Offset(scrub,top),Offset(scrub,bottom),1.dp.toPx())
        val at=data.at(progress);val value=if(pedal)at?.pedalPercent else at?.speedMps
        value?.let {drawCircle(scheme.surface,4.dp.toPx(),Offset(scrub,y(it)));drawCircle(c.faster,3.dp.toPx(),Offset(scrub,y(it)),style=Stroke(2.dp.toPx()))}
        if(!pedal)data.delta(progress)?.let {drawCircle(if(it<=0)c.faster else c.slower,3.dp.toPx(),Offset(scrub,dy(it)))}
        listOf(0f,.5f,1f).forEach { p ->drawLabel("${(p*100).toInt()}%",Offset(x(p)-(if(p==1f)25.dp.toPx() else 0f),size.height-4.dp.toPx()),scheme.onSurfaceVariant)}
    }
}

private fun DrawScope.drawLabel(text:String,at:Offset,color:Color) {
    drawContext.canvas.nativeCanvas.drawText(text,at.x,at.y,android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color=color.toArgb();textSize=9.sp.toPx();typeface=Typeface.MONOSPACE;fontFeatureSettings="tnum"
    })
}

/**
 * Compact per-sector comparison of the active lap against the reference:
 * sector time each and the delta between them, one line per sector.
 * Tapping a row opens the sector detail dialog. Replaces the old
 * one-big-card-per-sector breakdown, which did not scale past a few sectors.
 */
@Composable
private fun SectorDeltaTable(data:RecordedTimeline,report:SectorReport,onSector:(SectorDefinition)->Unit) {
    val c=LocalTelemetryColors.current;val scheme=MaterialTheme.colorScheme
    val activeResult=report.laps.firstOrNull {it.lapId==data.lap.id}
    val refResult=report.laps.firstOrNull {it.lapId==data.reference?.id}
    fun delta(v:Double?):String=v?.let { (if(it<=0)"−" else "+")+n(abs(it),2) } ?: "—"
    CockpitPanel {
        CockpitLabel("SECTORS • ${data.lap.label.uppercase()} VS ${data.reference?.label?.uppercase() ?: "NO REF"} • TAP FOR DETAILS")
        Row(Modifier.fillMaxWidth().padding(top=4.dp),verticalAlignment=Alignment.CenterVertically) {
            CockpitLabel("SECTOR",Modifier.weight(1.4f))
            CockpitLabel(data.lap.label.uppercase().take(10),Modifier.weight(1f))
            CockpitLabel("REF",Modifier.weight(1f))
            CockpitLabel("Δ",Modifier.weight(1f))
        }
        report.sectors.forEach { s ->
            val cur=activeResult?.sectors?.firstOrNull {it.sectorIndex==s.index}
            val ref=refResult?.sectors?.firstOrNull {it.sectorIndex==s.index}
            val diff=cur?.timeSeconds?.let {t->ref?.timeSeconds?.let {t-it}}
            val tone=if(diff==null)scheme.onSurfaceVariant else if(diff>0)c.slower else c.faster
            Row(Modifier.fillMaxWidth().clickable { onSector(s) }.padding(vertical=5.dp),
                verticalAlignment=Alignment.CenterVertically) {
                Text("S${s.index+1} ${s.sectorType}",fontSize=11.sp,modifier=Modifier.weight(1.4f),
                    maxLines=1,color=scheme.onSurface)
                Box(Modifier.weight(1f)) { CockpitNumber(n(cur?.timeSeconds,2),11,scheme.onSurface) }
                Box(Modifier.weight(1f)) { CockpitNumber(n(ref?.timeSeconds,2),11,scheme.onSurfaceVariant) }
                Box(Modifier.weight(1f)) { CockpitNumber(delta(diff),11,tone) }
            }
            HorizontalDivider(color=scheme.outline.copy(alpha=.35f))
        }
        if(refResult==null)Text("Pick a reference lap (VS REF, top right) to see per-sector deltas.",
            fontSize=10.sp,color=scheme.onSurfaceVariant)
    }
}
