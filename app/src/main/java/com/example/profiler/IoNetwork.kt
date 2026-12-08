package com.example.profiler

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import java.util.Locale

/** One byte column of a binned table as a rate per second; null if any row is malformed. */
internal fun rateSeries(table: MetricTable, column: String, bytesPerUnit: Double): List<ChartPoint>? {
    val points = table.rows.mapNotNull { row ->
        val start = row["start_ns"]?.toLongOrNull() ?: return@mapNotNull null
        val end = row["end_ns"]?.toLongOrNull() ?: return@mapNotNull null
        val bytes = row[column]?.toDoubleOrNull() ?: return@mapNotNull null
        if (start < 0 || end <= start || bytes < 0) return@mapNotNull null
        ChartPoint(start, bytes / bytesPerUnit / ((end - start) / 1e9))
    }
    return points.takeIf { it.size == table.rows.size }
}

/** Network traffic (250 ms bins, results "network_bins"). */
@Composable
internal fun NetworkTimeline(table: MetricTable, spanNs: Long) {
    val colors = MaterialTheme.colorScheme
    RateCard("Network over time", table, spanNs, "KB", 1e3, listOf(
        Line("App received", "target_rx_bytes", colors.primary),
        Line("App sent", "target_tx_bytes", colors.tertiary),
        Line("Device received", "device_rx_bytes", colors.outline),
    ))
}

/** Disk traffic (1 s bins, results "io_bins"). Android does not report it per app here. */
@Composable
internal fun DiskTimeline(table: MetricTable, spanNs: Long) {
    val colors = MaterialTheme.colorScheme
    RateCard("Disk IO over time · whole device", table, spanNs, "MB", 1e6, listOf(
        Line("Read", "disk_read_bytes", colors.primary),
        Line("Write", "disk_write_bytes", colors.tertiary),
    ))
}

private data class Line(val label: String, val column: String, val color: Color)

@Composable
private fun RateCard(
    title: String, table: MetricTable, spanNs: Long, unit: String, bytesPerUnit: Double, lines: List<Line>,
) {
    ChartCard(title) {
        val series = lines.map { line -> rateSeries(table, line.column, bytesPerUnit) }
        when {
            table.error != null -> Text(table.error)
            table.rows.isEmpty() -> Text("No samples recorded")
            series.any { it == null } -> Text("Invalid data returned by the phone")
            else -> {
                val totals = lines.joinToString(" · ") { line ->
                    val bytes = table.rows.sumOf { it[line.column]!!.toDouble() }
                    String.format(Locale.US, "%s %.2f MB", line.label, bytes / 1e6)
                }
                Text(totals)
                LineChart(
                    lines.zip(series).map { (line, points) -> ChartSeries(line.label, line.color, points!!) },
                    spanNs, "$unit/s", "$title: $totals",
                )
            }
        }
    }
}
