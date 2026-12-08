package com.shelfie.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * One-time, dismissible feature tour shown over the working app on first launch.
 *
 * Deliberately an overlay above the real shell rather than another full-screen
 * onboarding step: by the time it shows, the app is usable, so the tour sits on top
 * of it and the final step points at the live navigation bar. Every step is
 * skippable, which is the whole contract — a tour the user cannot escape is worse
 * than no tour.
 *
 * @param navBarBounds bounds of the navigation bar in root coordinates, used to cut a
 *   spotlight into the scrim for the step that introduces the tabs. Null (not yet
 *   measured, or the rail layout) falls back to a plain scrim, so the tour is never
 *   broken by a missing measurement.
 */
@Composable
fun WalkthroughOverlay(
    navBarBounds: Rect?,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val steps = walkthroughSteps()
    var index by rememberSaveable { mutableStateOf(0) }
    val step = steps[index]
    val isLast = index == steps.lastIndex

    val scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.78f)
    val spotlightBorder = MaterialTheme.colorScheme.primary
    val highlight = if (step.highlightNav) navBarBounds?.takeUnless { it.isEmpty } else null

    Box(
        modifier = modifier
            .fillMaxSize()
            // Swallow every gesture so the app underneath cannot be operated while the
            // tour is up — taps advance nothing except the tour's own buttons.
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                // Required for BlendMode.Clear to punch a real hole rather than
                // compositing against an opaque backdrop.
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
        ) {
            drawRect(color = scrimColor)

            if (highlight != null) {
                val pad = 4.dp.toPx()
                val topLeft = Offset(highlight.left - pad, highlight.top - pad)
                val boxSize = Size(highlight.width + pad * 2, highlight.height + pad * 2)
                val radius = CornerRadius(22.dp.toPx())

                drawRoundRect(
                    color = Color.Black,
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = radius,
                    blendMode = BlendMode.Clear,
                )
                drawRoundRect(
                    color = spotlightBorder,
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = radius,
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }

        Card(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
                .widthIn(max = 360.dp),
            shape = MaterialTheme.shapes.extraLarge,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = step.icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    text = step.title,
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = step.body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                StepDots(count = steps.size, current = index)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onFinish) {
                        Text(stringResource(R.string.walkthrough_skip))
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    if (index > 0) {
                        TextButton(onClick = { index-- }) {
                            Text(stringResource(R.string.walkthrough_back))
                        }
                    }
                    Button(onClick = { if (isLast) onFinish() else index++ }) {
                        Text(
                            stringResource(
                                if (isLast) R.string.walkthrough_done else R.string.walkthrough_next,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepDots(count: Int, current: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(count) { i ->
            val on = i == current
            Box(
                modifier = Modifier
                    .size(if (on) 8.dp else 6.dp)
                    .background(
                        color = if (on) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                        shape = CircleShape,
                    ),
            )
        }
    }
}

private data class WalkStep(
    val icon: ImageVector,
    val title: String,
    val body: String,
    val highlightNav: Boolean = false,
)

@Composable
private fun walkthroughSteps(): List<WalkStep> = listOf(
    WalkStep(
        icon = Icons.Outlined.Search,
        title = stringResource(R.string.walkthrough_search_title),
        body = stringResource(R.string.walkthrough_search_body),
    ),
    WalkStep(
        icon = Icons.Outlined.AutoAwesome,
        title = stringResource(R.string.walkthrough_sort_title),
        body = stringResource(R.string.walkthrough_sort_body),
    ),
    WalkStep(
        icon = Icons.Outlined.Dashboard,
        title = stringResource(R.string.walkthrough_tabs_title),
        body = stringResource(R.string.walkthrough_tabs_body),
        highlightNav = true,
    ),
)
