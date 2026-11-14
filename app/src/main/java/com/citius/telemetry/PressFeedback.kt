package com.citius.telemetry

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class PressFeedback(
    val source: MutableInteractionSource,
    val modifier: Modifier,
    val acknowledge: (() -> Unit) -> Unit,
)

/** Keep quick taps visible, including keyboard and accessibility activation. */
@Composable
private fun pressFeedback(enabled: Boolean, shape: Shape, ink: Color): PressFeedback {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    var flash by remember { mutableStateOf(false) }
    var clearJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val visible = enabled && (pressed || flash)
    return PressFeedback(source, Modifier.drawWithContent {
        drawContent()
        if (visible) {
            val outline = shape.createOutline(size, layoutDirection, this)
            drawOutline(outline, ink.copy(alpha = .22f))
            drawOutline(outline, ink, style = Stroke(2.dp.toPx()))
        }
    }) { action ->
        clearJob?.cancel()
        flash = true
        clearJob = scope.launch { delay(220); flash = false }
        action()
    }
}

@Composable
internal fun CockpitButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape = ButtonDefaults.shape,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val feedback = pressFeedback(enabled, shape, MaterialTheme.colorScheme.onPrimary)
    Button(onClick = { feedback.acknowledge(onClick) }, modifier = modifier.then(feedback.modifier),
        enabled = enabled, shape = shape, contentPadding = contentPadding,
        interactionSource = feedback.source, content = content)
}

@Composable
internal fun CockpitOutlinedButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape = ButtonDefaults.outlinedShape,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val feedback = pressFeedback(enabled, shape, MaterialTheme.colorScheme.primary)
    OutlinedButton(onClick = { feedback.acknowledge(onClick) }, modifier = modifier.then(feedback.modifier),
        enabled = enabled, shape = shape, contentPadding = contentPadding,
        interactionSource = feedback.source, content = content)
}

@Composable
internal fun CockpitTextButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val feedback = pressFeedback(enabled, ButtonDefaults.textShape, MaterialTheme.colorScheme.primary)
    TextButton(onClick = { feedback.acknowledge(onClick) }, modifier = modifier.then(feedback.modifier),
        enabled = enabled, contentPadding = contentPadding, interactionSource = feedback.source, content = content)
}

@Composable
internal fun CockpitActionSurface(
    onClick: () -> Unit, modifier: Modifier = Modifier, shape: Shape,
    color: Color = MaterialTheme.colorScheme.surface, border: BorderStroke? = null,
    content: @Composable () -> Unit,
) {
    val feedback = pressFeedback(true, shape, MaterialTheme.colorScheme.primary)
    Surface(onClick = { feedback.acknowledge(onClick) }, modifier = modifier.then(feedback.modifier),
        shape = shape, color = color, border = border, interactionSource = feedback.source, content = content)
}
