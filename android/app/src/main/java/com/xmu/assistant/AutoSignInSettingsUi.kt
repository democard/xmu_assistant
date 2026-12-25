package com.xmu.assistant

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * 策略页「签到监控」共用设置项（StrategyPage 与 StrategyPreviewPage 复用）：
 * - 自动数字/自动雷达开关（默认关闭，沿用 alkali210 仅在 status=absent 时提交的行为）
 * - 等待人数/比例门槛（支持手动「立即提交」跳过）与监控网络退避重试开关
 * - 全局雷达位置列表（每行 纬度,经度,备注）
 * - Socket.IO 数字码实时推送连接状态
 */
@Composable
internal fun AutoSignInMonitorFields(
    settings: AssistantSettings,
    current: RollcallSettings,
    onSaved: (RollcallSettings) -> Unit,
) {
    val context = LocalContext.current
    val pushStatus by RollcallMonitorService.pushStatusFlow.collectAsState()

    var interval by rememberSyncedText(current.pollIntervalSeconds.toString())
    val intervalInvalid = !pollIntervalSecondsValid(interval)
    var autoNumber by rememberSyncedBoolean(current.autoAnswerNumber)
    var autoRadar by rememberSyncedBoolean(current.autoAnswerRadar)
    var waitMode by rememberSyncedText(current.waitBeforeAnswerMode)
    var waitCount by rememberSyncedText(current.waitBeforeAnswerCount.toString())
    var waitPercent by rememberSyncedText(current.waitBeforeAnswerPercent.toString())
    var disableRetry by rememberSyncedBoolean(current.disableMonitorRetry)
    var radarText by rememberSaveable {
        mutableStateOf(formatRadarLocations(RadarLocationStore(context).load()))
    }

    val countInvalid = waitMode == WAIT_BEFORE_ANSWER_COUNT &&
        (waitCount.toIntOrNull()?.let { it >= 1 } != true)
    val percentInvalid = waitMode == WAIT_BEFORE_ANSWER_PERCENT &&
        (waitPercent.toIntOrNull()?.let { it in 1..100 } != true)
    val parsedRadar = runCatching { parseRadarLocations(radarText) }
    val radarParseFailed = parsedRadar.isFailure
    val radarLocations = parsedRadar.getOrDefault(emptyList())
    val radarMissingWhenEnabled = autoRadar && !radarParseFailed && radarLocations.isEmpty()
    val saveEnabled = !intervalInvalid && !countInvalid && !percentInvalid &&
        !radarParseFailed && !radarMissingWhenEnabled

    val hasUnsavedChanges = interval != current.pollIntervalSeconds.toString() ||
        autoNumber != current.autoAnswerNumber ||
        autoRadar != current.autoAnswerRadar ||
        waitMode != current.waitBeforeAnswerMode ||
        (waitCount.toIntOrNull() ?: -1) != current.waitBeforeAnswerCount ||
        (waitPercent.toIntOrNull() ?: -1) != current.waitBeforeAnswerPercent ||
        disableRetry != current.disableMonitorRetry ||
        (radarText.trim() != formatRadarLocations(RadarLocationStore(context).load()).trim())

    Text(
        "支持按 alkali210/XMU-Rollcall-Bot 逻辑自动签到：数字码取自 /schoolTimeTable 实时推送，雷达按下方位置顺序提交。默认全部关闭，请自行评估校规与账号风险。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = interval,
        onValueChange = { interval = it.filter(Char::isDigit) },
        label = { Text("默认轮询间隔（1-300 秒）") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = intervalInvalid,
        supportingText = {
            if (intervalInvalid) Text("请输入 1-300 的整数；留空将使用默认 30 秒")
        },
    )
    AutoSwitchRow("数字签到自动处理", autoNumber, "switch_auto_number") { autoNumber = it }
    AutoSwitchRow("雷达签到自动处理", autoRadar, "switch_auto_radar") { autoRadar = it }

    Text("提交前等待策略", style = MaterialTheme.typography.bodyMedium)
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            WAIT_BEFORE_ANSWER_NONE to "不等待",
            WAIT_BEFORE_ANSWER_COUNT to "按人数",
            WAIT_BEFORE_ANSWER_PERCENT to "按比例",
        ).forEach { (value, label) ->
            if (waitMode == value) {
                Button(onClick = { waitMode = value }, modifier = Modifier.weight(1f)) { Text(label) }
            } else {
                OutlinedButton(onClick = { waitMode = value }, modifier = Modifier.weight(1f)) { Text(label) }
            }
        }
    }
    if (waitMode == WAIT_BEFORE_ANSWER_COUNT) {
        OutlinedTextField(
            value = waitCount,
            onValueChange = { waitCount = it.filter(Char::isDigit) },
            label = { Text("提交前等待人数（≥1 人）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = countInvalid,
            supportingText = {
                if (countInvalid) Text("请输入不小于 1 的整数人数")
            },
        )
    }
    if (waitMode == WAIT_BEFORE_ANSWER_PERCENT) {
        OutlinedTextField(
            value = waitPercent,
            onValueChange = { waitPercent = it.filter(Char::isDigit) },
            label = { Text("提交前等待比例（1-100%）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = percentInvalid,
            supportingText = {
                if (percentInvalid) Text("请输入 1-100 的整数百分比")
            },
        )
    }
    if (waitMode != WAIT_BEFORE_ANSWER_NONE) {
        Text(
            "每 5 秒查询已签人数，最多等待 5 分钟（超时本轮不提交）；等待时可用通知栏「立即提交」跳过。已签人数只统计 rollcall_status=on_call_fine。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    OutlinedTextField(
        value = radarText,
        onValueChange = { radarText = it },
        label = { Text("雷达位置列表（每行：纬度,经度,备注）") },
        modifier = Modifier.fillMaxWidth(),
        minLines = 3,
        isError = radarParseFailed || radarMissingWhenEnabled,
        supportingText = {
            when {
                radarParseFailed -> Text(parsedRadar.exceptionOrNull()?.message ?: "雷达坐标格式错误")
                radarMissingWhenEnabled -> Text("开启雷达签到自动处理至少需要 1 个有效位置")
                else -> Text("已配置 ${radarLocations.size} 个位置；也支持「纬度 经度 备注」空格分隔，或 # 注释行")
            }
        },
    )
    AutoSwitchRow("监控网络错误不重试", disableRetry, "switch_disable_retry") { disableRetry = it }
    Text(
        if (disableRetry) "网络出错将直接停止监控并提醒，不做退避重试。"
        else "网络退避重试已开启：5/10/20/40/60 秒（封顶 60 秒），最多重试 10 次；推送或轮询中断后自动恢复。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        when {
            pushStatus?.namespaceConnected == true ->
                "实时推送：已连接 /schoolTimeTable（候选码 ${pushStatus?.candidateCount ?: 0} 个）"
            pushStatus?.authRefreshRequired == true -> "实时推送：会话鉴权过期，等待自动续登（冷却 5 分钟）"
            pushStatus != null -> "实时推送：${pushStatus?.stage ?: "连接中"}"
            else -> "实时推送：未启动（开启课堂监听后自动连接）"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Button(
        onClick = {
            if (!saveEnabled) return@Button
            val saved = current.copy(
                pollIntervalSeconds = (interval.toIntOrNull() ?: 30).coerceIn(1, 300),
                autoAnswerNumber = autoNumber,
                autoAnswerRadar = autoRadar,
                waitBeforeAnswerMode = waitMode,
                waitBeforeAnswerCount = (waitCount.toIntOrNull() ?: 5).coerceAtLeast(1),
                waitBeforeAnswerPercent = (waitPercent.toIntOrNull() ?: 15).coerceIn(1, 100),
                disableMonitorRetry = disableRetry,
            )
            settings.saveRollcall(saved)
            RadarLocationStore(context).save(radarLocations)
            onSaved(saved)
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = saveEnabled,
    ) { Text("保存监控与签到设置") }
    Text(
        if (hasUnsavedChanges) "当前修改尚未保存；点击“保存监控与签到设置”后生效。"
        else "当前显示已保存设置。修改开关后需重启课堂监听（如正在运行可停止再开启）。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AutoSwitchRow(label: String, checked: Boolean, tag: String, onChanged: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { onChanged(!checked) }.testTag(tag),
    ) {
        Switch(checked = checked, onCheckedChange = onChanged)
        Text(label, modifier = Modifier.padding(start = 12.dp), fontWeight = FontWeight.Bold)
    }
}
