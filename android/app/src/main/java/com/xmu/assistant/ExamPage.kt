package com.xmu.assistant

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExamPage(
    summary: XmuTermExamSummary?,
    validTerms: List<String>,
    selectedTerm: String,
    loading: Boolean,
    refreshError: String,
    loggedIn: Boolean,
    onSelectTerm: (String) -> Unit,
    onRefresh: () -> Unit,
    autoUpdated: Boolean = false,
) {
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    var showFinished by rememberSaveable(selectedTerm) { mutableStateOf(false) }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            val now = System.currentTimeMillis()
            delay(60_000 - now % 60_000)
            nowMillis = System.currentTimeMillis()
        }
    }
    val termSummary = remember(summary, selectedTerm) { summary?.takeIf { it.termCode == selectedTerm } }
    val upcoming = remember(termSummary, nowMillis) {
        termSummary?.exams?.filter { exam -> examEndEpochMillis(exam) > nowMillis }
            ?.sortedBy { it.date + it.timeRange } ?: emptyList()
    }
    val finished = remember(termSummary, nowMillis) {
        termSummary?.exams?.filter { exam -> examEndEpochMillis(exam) <= nowMillis }
            ?.sortedByDescending { it.date + it.timeRange } ?: emptyList()
    }
    val unarranged = remember(termSummary) { termSummary?.unarranged.orEmpty() }
    val today = LocalDate.now()

    PullToRefreshBox(
        isRefreshing = loading,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            item {
                AppCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(selectedTerm.ifBlank { "考试安排" }, fontWeight = FontWeight.Bold)
                            Text(
                                "即将 ${upcoming.size} 场 · 已结束 ${finished.size} 场",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(onClick = onRefresh, enabled = !loading) { Text(if (loading) "刷新中" else "刷新") }
                    }
                    if (validTerms.isNotEmpty()) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            validTerms.forEach { term ->
                                val active = term == selectedTerm
                                Surface(
                                    onClick = { onSelectTerm(term) },
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(
                                        termLabelShort(term),
                                        color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                    RefreshStateBanner(loading, refreshError, summary != null)
                    if (autoUpdated) {
                        Text(
                            "检测到考试安排变化，已自动更新",
                            style = MaterialTheme.typography.bodySmall,
                            color = themePrimary(),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            if (summary == null && loading) {
                item { ExamSkeleton() }
            } else if (summary == null && !loading) {
                item {
                    EmptyState(
                        if (!loggedIn) "请先登录" else "暂无考试安排",
                        if (!loggedIn) "登录后刷新即可读取考试。" else "当前学期没有读取到考试。",
                    )
                }
            } else {
                if (upcoming.isNotEmpty()) {
                    item { SectionHeader("即将考试", "${upcoming.size} 场") }
                    items(upcoming, key = { "up:${it.id}:${it.courseName}" }) { exam ->
                        ExamCard(exam = exam, today = today, finished = false)
                    }
                }
                if (finished.isNotEmpty()) {
                    item {
                        Surface(
                            onClick = { showFinished = !showFinished },
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(11.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (showFinished) "已结束（点击收起）" else "已结束（点击展开）",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    "${finished.size} 场 ${if (showFinished) "▴" else "▾"}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (showFinished) {
                        items(finished, key = { "done:${it.id}:${it.courseName}" }) { exam ->
                            ExamCard(exam = exam, today = today, finished = true)
                        }
                    }
                }
                if (unarranged.isNotEmpty()) {
                    item { SectionHeader("暂无安排", "${unarranged.size} 门") }
                    items(unarranged, key = { "un:${it.courseName}" }) { item ->
                        AppCard(soft = true) { Text(item.courseName, fontWeight = FontWeight.Bold) }
                    }
                }
                if (upcoming.isEmpty() && finished.isEmpty() && unarranged.isEmpty()) {
                    item { EmptyState("本学期暂无考试安排", "刷新后如教务公布考试时间会自动更新。") }
                }
            }
        }
    }
}

@Composable
private fun ExamSkeleton(rows: Int = 3) {
    val transition = rememberInfiniteTransition(label = "exam-skeleton")
    val pulse by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 0.14f,
        animationSpec = infiniteRepeatable(animation = tween(700), repeatMode = RepeatMode.Reverse),
        label = "exam-pulse",
    )
    val blockColor = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        repeat(rows) {
            AppCard {
                Box(Modifier.fillMaxWidth(0.7f).height(16.dp).alpha(pulse).background(blockColor, RoundedCornerShape(6.dp)))
                Box(Modifier.fillMaxWidth(0.45f).height(12.dp).alpha(pulse).background(blockColor, RoundedCornerShape(6.dp)))
            }
        }
    }
}

@Composable
private fun ExamCard(exam: XmuExam, today: LocalDate, finished: Boolean) {
    val parts = exam.date.split('-')
    val day = parts.lastOrNull().orEmpty().trimStart('0').ifBlank { "—" }
    val month = parts.getOrNull(parts.lastIndex - 1)?.trimStart('0').orEmpty()
    val daysUntil = remember(exam.date, today) {
        runCatching { ChronoUnit.DAYS.between(today, LocalDate.parse(exam.date)) }.getOrNull()
    }
    val countdownLabel = when {
        finished -> "已结束"
        daysUntil == null -> ""
        daysUntil <= 0L -> "今天"
        daysUntil == 1L -> "明天"
        else -> "${daysUntil}天后"
    }
    val countdownTone = when {
        finished -> BadgeTone.BLUE
        daysUntil != null && daysUntil <= 3L -> BadgeTone.RED
        else -> BadgeTone.AMBER
    }
    AppCard(modifier = Modifier.alpha(if (finished) 0.65f else 1f)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Surface(color = themePrimarySoft(), shape = RoundedCornerShape(11.dp)) {
                Column(Modifier.size(56.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(day, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = themePrimary())
                    Text("${month}月", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(exam.courseName, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (countdownLabel.isNotBlank()) StatusBadge(countdownLabel, countdownTone)
                }
                Text(exam.timeRange, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val locationLine = listOfNotNull(
                    exam.room.takeIf { it.isNotBlank() },
                    exam.mode.takeIf { it.isNotBlank() && it !in exam.room },
                ).joinToString(" · ")
                if (locationLine.isNotBlank()) {
                    Surface(color = themePrimarySoft(), shape = RoundedCornerShape(7.dp)) {
                        Text(
                            locationLine,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = themePrimary(),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/** End timestamp (epoch millis) for an exam; rolls past midnight if end < start. */
internal fun examEndEpochMillis(exam: XmuExam): Long {
    val date = runCatching { LocalDate.parse(exam.date) }.getOrNull() ?: return Long.MAX_VALUE
    val parts = exam.timeRange.split("-").map { it.trim() }
    if (parts.size != 2) return Long.MAX_VALUE
    val start = runCatching { java.time.LocalTime.parse(parts[0]) }.getOrNull() ?: return Long.MAX_VALUE
    val end = runCatching { java.time.LocalTime.parse(parts[1]) }.getOrNull() ?: return Long.MAX_VALUE
    val effectiveDate = if (end < start) date.plusDays(1) else date
    return java.time.LocalDateTime.of(effectiveDate, end)
        .atZone(java.time.ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()
}

/** Short term label: 2025-2026-2 -> 25-26第二学期. */
internal fun termLabelShort(termCode: String): String {
    val match = Regex("""^(\d{4})-(\d{4})-(\d)$""").find(termCode) ?: return termCode
    val shortYear = match.groupValues[1].takeLast(2)
    val semester = when (match.groupValues[3]) {
        "1" -> "一"
        "2" -> "二"
        else -> "三"
    }
    return "${shortYear}-${match.groupValues[2].takeLast(2)}第${semester}学期"
}
