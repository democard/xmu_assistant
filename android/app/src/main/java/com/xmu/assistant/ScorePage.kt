package com.xmu.assistant

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun ScorePage(
    records: List<XmuScoreRecord>,
    loading: Boolean,
    refreshError: String,
    loggedIn: Boolean = false,
    updatedAtMillis: Long,
    onRefresh: () -> Unit,
    onShareScore: () -> Unit,
    rankLabel: String = "尚未获取",
    onOpenRank: (() -> Unit)? = null,
) {
    var simulationRows by rememberSaveable(stateSaver = ScoreSimulationRowsSaver) {
        mutableStateOf<List<Pair<String, String>>>(emptyList())
    }
    val validSimulationCount = remember(simulationRows) {
        simulationRows.count { (score, credit) -> xmuSimulatedScoreRecord(score, credit) != null }
    }
    val currentSummary = remember(records) { xmuScoreSummary(records) }
    val summary = remember(records, simulationRows) { xmuSimulatedSummary(records, simulationRows) }
    val recordsByTerm = remember(records) {
        records.groupBy { it.term.ifBlank { "未标注学期" } }
            .entries
            .sortedByDescending { entry ->
                entry.value.firstOrNull()?.termCode?.takeIf { it.isNotBlank() } ?: entry.key
            }
            .map { (term, termRecords) -> term to termRecords.sortedBy { it.courseName } }
    }
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppCard {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("成绩概览", fontWeight = FontWeight.Bold)
                    Text(
                        if (updatedAtMillis > 0L) "上次更新 ${formatMonitorTime(updatedAtMillis)}" else "尚未更新",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusBadge(
                    if (validSimulationCount > 0) "${records.size} 已出 · $validSimulationCount 模拟"
                    else "${records.size} 门",
                )
            }
            if (records.isNotEmpty() || validSimulationCount > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    CompactScoreMetric("加权平均分", scoreMetricText(summary.weightedScore), Modifier.weight(1f), prominent = true)
                    CompactScoreMetric("加权 GPA", scoreMetricText(summary.weightedGpa), Modifier.weight(1f), prominent = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    CompactScoreMetric("算术平均分", scoreMetricText(summary.averageScore), Modifier.weight(1f), prominent = false)
                    CompactScoreMetric("已修总学分", scoreMetricText(summary.completedCredits), Modifier.weight(1f), prominent = false)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onRefresh,
                    enabled = !loading,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                ) { Text(if (loading) "刷新中" else "刷新成绩", maxLines = 1) }
                OutlinedButton(
                    onClick = onShareScore,
                    enabled = records.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                ) { Text("分享长图", maxLines = 1) }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                            listState.animateScrollToItem(target)
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                ) { Text("模拟 ↓", maxLines = 1) }
            }
            if (loading || refreshError.isNotBlank()) {
                RefreshStateBanner(loading = loading, errorMessage = refreshError, hasData = records.isNotEmpty())
            }
            if (onOpenRank != null) {
                Surface(
                    onClick = onOpenRank,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("专业排名与绩点证明", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        Text("$rankLabel ›", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = themePrimary())
                    }
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (records.isEmpty()) {
                item {
                    if (!loggedIn) {
                        EmptyState("请先登录", "登录后点击刷新即可读取成绩。")
                    } else {
                        EmptyState("暂无成绩", "刷新后显示百分制成绩和及格制等非百分制结果。")
                    }
                }
            } else {
                recordsByTerm.forEach { (term, termRecords) ->
                    val termCredits = termRecords.sumOf { it.credit }
                    item(key = "term:$term") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(term, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text(
                                "${termRecords.size} 门 · ${String.format(Locale.US, "%.1f", termCredits)} 学分",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    // Index keys are intentional because retakes can share courseCode + courseName.
                    items(count = termRecords.size) { index ->
                        ScoreRecordCard(termRecords[index])
                    }
                }
            }
            item(key = "score-simulation") {
                ScoreSimulationSection(
                    currentSummary = currentSummary,
                    simulatedSummary = summary,
                    simulationRows = simulationRows,
                    onRowsChanged = { simulationRows = it },
                )
            }
        }
    }
}

@Composable
private fun CompactScoreMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    prominent: Boolean = true,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (prominent) 0.72f else 0.42f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        if (prominent) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                Text(value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

private val ScoreSimulationRowsSaver = listSaver<List<Pair<String, String>>, String>(
    save = { rows -> rows.flatMap { listOf(it.first, it.second) } },
    restore = { flat -> List(flat.size / 2) { index -> flat[2 * index] to flat[2 * index + 1] } },
)

private fun List<Pair<String, String>>.withRowReplaced(
    index: Int,
    row: Pair<String, String>,
): List<Pair<String, String>> = mapIndexed { i, current -> if (i == index) row else current }

@Composable
private fun ScoreSimulationSection(
    currentSummary: XmuScoreSummary,
    simulatedSummary: XmuScoreSummary,
    simulationRows: List<Pair<String, String>>,
    onRowsChanged: (List<Pair<String, String>>) -> Unit,
) {
    val validRowCount = simulationRows.count { (score, credit) -> xmuSimulatedScoreRecord(score, credit) != null }
    AppCard {
        Text("模拟成绩", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            "填入预计成绩与学分，平均和加权四项都会实时更新；模拟课不计入已修总学分。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        simulationRows.forEachIndexed { index, (scoreText, creditText) ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = scoreText,
                    onValueChange = { onRowsChanged(simulationRows.withRowReplaced(index, it to creditText)) },
                    label = { Text("预计成绩") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(
                    value = creditText,
                    onValueChange = { onRowsChanged(simulationRows.withRowReplaced(index, scoreText to it)) },
                    label = { Text("学分") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedButton(
                    onClick = { onRowsChanged(simulationRows.filterIndexed { i, _ -> i != index }) },
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text("删除") }
            }
        }
        OutlinedButton(onClick = { onRowsChanged(simulationRows + ("" to "")) }) {
            Text("+ 添加一门")
        }
        if (simulationRows.isNotEmpty() && validRowCount == 0) {
            Text(
                "当前行尚未计入：成绩需在 0–100、学分需大于 0",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        ScoreSimulationSummaryPanel(currentSummary, simulatedSummary)
    }
}
