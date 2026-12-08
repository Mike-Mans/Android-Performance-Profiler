package com.example.profiler

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Which checks of a detector were needed to reach its answer. A "no" ends the chain; in the
 * playback detector the second power rail is only asked when the first does not pass.
 */
internal fun checksOnPath(detector: Detector): List<Boolean> {
    var done = false
    return detector.checks.mapIndexed { index, check ->
        val used = !done
        val either = detector.workload == Workload.PLAYBACK
        done = done || when {
            either && index == 1 -> check.passed == true   // one rail is enough
            else -> check.passed == false
        }
        used
    }
}

/** One decision chain per detector: question nodes from top to bottom, then the answer. */
@Composable
internal fun DecisionTrees(detectors: List<Detector>) {
    for (detector in detectors) {
        Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("${detector.workload.label}?", style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold)
            val used = checksOnPath(detector)
            detector.checks.forEachIndexed { index, check ->
                Text("↓", Modifier.alpha(if (used[index]) 1f else 0.35f))
                Node(check, used[index])
            }
            Text("↓")
            Answer(detector.fired)
        }
    }
}

@Composable
private fun Node(check: Check, used: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (mark, color) = when {
        !used -> "–" to colors.outlineVariant
        check.passed == true -> "✓" to colors.primary
        check.passed == false -> "✗" to colors.error
        else -> "?" to colors.outline
    }
    Surface(
        Modifier.fillMaxWidth().alpha(if (used) 1f else 0.45f),
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(if (used) 2.dp else 1.dp, color),
    ) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(mark, color = color, fontWeight = FontWeight.Bold)
            Column {
                Text(check.name, style = MaterialTheme.typography.bodyMedium)
                Text(if (used) "measured ${check.observed}" else "not needed · ${check.observed}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Answer(fired: Boolean?) {
    val colors = MaterialTheme.colorScheme
    val (text, background) = when (fired) {
        true -> "Yes" to colors.primaryContainer
        false -> "No" to colors.surfaceVariant
        null -> "Unknown · data missing" to colors.surfaceVariant
    }
    Surface(shape = MaterialTheme.shapes.extraLarge, color = background) {
        Text(text, Modifier.padding(horizontal = 20.dp, vertical = 6.dp), fontWeight = FontWeight.SemiBold)
    }
}
