package com.xmu.assistant

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun RollcallStatusPage(
    events: List<RollcallEvent>,
    openedEventId: String,
    loading: Boolean,
    refreshError: String,
    updatedAtMillis: Long,
    historyItems: List<RollcallHistoryItem>,
    historyLoading: Boolean,
    historyError: String,
    historyUpdatedAtMillis: Long,
    loggedIn: Boolean = false,
    monitorRunning: Boolean = false,
    coordinateStore: RadarCoordinateStore? = null,
    oneTapBusy: Boolean = false,
    onOneTapSignIn: (() -> Unit)? = null,
    onOpenStrategy: (() -> Unit)? = null,
    onManageCoordinates: (String, String) -> Unit = { _, _ -> },
    onOpenCoordinatesHome: () -> Unit = { onManageCoordinates("", "") },
    onRefresh: () -> Unit,
) {
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    LaunchedEffect(openedEventId, events) {
        if (openedEventId.isNotBlank()) {
            val activeIndex = events.indexOfFirst { it.id == openedEventId }
            if (activeIndex >= 0) {
                // index 0 = top sync card, index 1 = section header, index 2 + activeIndex = card
                listState.animateScrollToItem(2 + activeIndex)
            }
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        item {
            AppCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val lastSyncMillis = maxOf(updatedAtMillis, historyUpdatedAtMillis)
                            Text(
                                if (loading || historyLoading) {
                                    "正在同步…"
                                } else {
                                    "上次同步 ${if (lastSyncMillis > 0L) formatMonitorTime(lastSyncMillis) else "刚刚"}"
                                },
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            StatusBadge(
                                if (monitorRunning) "监控中" else "未监控",
                                if (monitorRunning) BadgeTone.GREEN else BadgeTone.AMBER,
                            )
                        }
                        Text(
                            "进行中 ${events.size} 项 · 最近记录 ${historyItems.size} 条",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = onRefresh,
                        enabled = !loading && !historyLoading,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(if (loading || historyLoading) "刷新中" else "刷新", style = MaterialTheme.typography.labelMedium)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onOneTapSignIn != null) {
                        Button(
                            onClick = onOneTapSignIn,
                            enabled = loggedIn && !oneTapBusy,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(if (oneTapBusy) "签到中…" else "一键签到", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                    if (onOpenStrategy != null) {
                        OutlinedButton(
                            onClick = onOpenStrategy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text("签到策略", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    OutlinedButton(
                        onClick = onOpenCoordinatesHome,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text("雷达坐标", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (loading || historyLoading || refreshError.isNotBlank()) {
                    RefreshStateBanner(
                        loading = loading || historyLoading,
                        errorMessage = refreshError,
                        hasData = events.isNotEmpty() || historyItems.isNotEmpty(),
                    )
                }
                notificationEventLabel(openedEventId, events, historyItems)?.let { label ->
                    Text(label, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (events.isNotEmpty()) {
            item { SectionHeader("正在签到", "${events.size} 项") }
            // Same rollcall id can appear in both active and history lists, so keys are namespaced.
            items(events, key = { "active:${it.id}" }) { event ->
                val places = if (event.type == "雷达签到") {
                    coordinateStore?.placesFor(event.courseId, event.courseTitle).orEmpty()
                } else emptyList()
                ActiveRollcallCard(
                    event = event,
                    places = places,
                    highlighted = openedEventId.isNotBlank() && event.id == openedEventId,
                    onManageCoordinates = { onManageCoordinates(event.courseId, event.courseTitle) },
                )
            }
        }
        item {
            SectionHeader(
                "最近签到记录",
                if (historyItems.isNotEmpty()) "最近 ${historyItems.size} 次" else "",
            )
        }
        if (historyLoading) {
            item {
                Text(
                    "正在读取最近签到…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        } else if (historyError.isNotBlank()) {
            item { RefreshStateBanner(loading = false, errorMessage = historyError, hasData = historyItems.isNotEmpty()) }
        }
        if (historyItems.isEmpty()) {
            item {
                if (!loggedIn) EmptyState("请先登录", "登录后拉取最近签到记录。")
                else EmptyState("暂无签到记录", "点击顶部刷新即可读取最近记录。")
            }
        } else {
            items(historyItems, key = { "history:${it.rollcallId}" }) { item ->
                RollcallHistoryCard(item = item)
            }
        }
    }
}

@Composable
internal fun ActiveRollcallCard(
    event: RollcallEvent,
    places: List<RadarCoordinate> = emptyList(),
    highlighted: Boolean = false,
    onManageCoordinates: () -> Unit = {},
) {
    val context = LocalContext.current
    val resolvedStatus = event.ownStatus ?: event.status
    val isSigned = isTerminalRollcallStatus(resolvedStatus)
    val statusBadgeText = when {
        isSigned -> "本人已签"
        event.type == "二维码签到" -> "需扫码"
        else -> "待处理"
    }
    val statusBadgeTone = if (isSigned) BadgeTone.GREEN else BadgeTone.AMBER

    AppCard(soft = highlighted) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(event.courseTitle, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("发起人：${event.teacher}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            StatusBadge(event.type)
            StatusBadge(statusBadgeText, statusBadgeTone)
        }
        val progress = event.progress
        when (event.type) {
            "数字签到" -> {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (progress != null && progress.total > 0) "${progress.present} / ${progress.total} 人已签到" else "签到人数暂未获取",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            event.numberCode.takeIf { it.isNotBlank() }?.let { "签到码 $it" } ?: "签到码暂未获取",
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (event.numberCode.isNotBlank()) {
                            Surface(
                                onClick = { copyRollcallCode(context, event.numberCode) },
                                color = themePrimarySoft(),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    "复制",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = themePrimary(),
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
                if (progress != null && progress.total > 0) {
                    LinearProgressIndicator(
                        progress = { (progress.present.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            "雷达签到" -> {
                if (progress != null && progress.total > 0) {
                    Text(
                        "${progress.present} / ${progress.total} 人已签到",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(
                        progress = { (progress.present.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (places.isNotEmpty()) {
                        Text("地点：", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            places.forEach { place ->
                                Text(
                                    place.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else {
                        Text(
                            "未配置课程坐标（配置后自动签到才会提交）",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = themeWarning(),
                        )
                    }
                    Text(
                        "坐标管理 ›",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = themePrimary(),
                        modifier = Modifier.clickable(onClick = onManageCoordinates).padding(start = 6.dp),
                    )
                }
            }
            else -> {
                if (progress != null && progress.total > 0) {
                    Text(
                        "${progress.present} / ${progress.total} 人已签到",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(
                        progress = { (progress.present.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun RollcallHistoryCard(item: RollcallHistoryItem) {
    val context = LocalContext.current
    val displayStatus = historyRollcallDisplayStatus(item.ownStatus)
    val isAbsent = displayStatus == "缺勤" || displayStatus == "未签"
    val progressText = item.progress?.takeIf { it.total > 0 }?.let { "${it.present} / ${it.total} 人" }
    val digitalCode = if (item.type == "数字签到") item.numberCode.trim() else ""
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(
                color = if (isAbsent) themeSoftRed() else themeSoftGreen(),
                shape = RoundedCornerShape(11.dp),
            ) {
                Text(
                    if (isAbsent) "!" else "✓",
                    color = if (isAbsent) themeWarning() else themeSuccess(),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(item.courseTitle, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${item.timeDisplay} · ${item.type}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (digitalCode.isNotBlank()) {
                    Surface(
                        onClick = { copyRollcallCode(context, digitalCode) },
                        color = themePrimarySoft(),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            "签到码 $digitalCode",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = themePrimary(),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusBadge(displayStatus, if (isAbsent) BadgeTone.RED else BadgeTone.GREEN)
                if (progressText != null) {
                    Text(
                        progressText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun copyRollcallCode(context: Context, code: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("rollcall_code", code))
    Toast.makeText(context, "已复制签到码 $code", Toast.LENGTH_SHORT).show()
}

internal fun notificationEventLabel(
    openedEventId: String,
    events: List<RollcallEvent>,
    historyItems: List<RollcallHistoryItem>,
): String? {
    if (openedEventId.isBlank()) return null
    val known = events.any { it.id == openedEventId } || historyItems.any { it.rollcallId == openedEventId }
    if (!known) return "从通知打开的签到未在当前记录中"
    val safeId = openedEventId.filterNot { it == '\r' || it == '\n' || it.isISOControl() }.take(64)
    return "从通知打开：$safeId"
}
