package com.xmu.assistant

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Local saveable copy that resyncs whenever the persisted value changes while
 * this destination is kept off-screen by PageStateHost.
 */
@Composable
internal fun rememberSyncedBoolean(saved: Boolean): MutableState<Boolean> {
    val state = rememberSaveable { mutableStateOf(saved) }
    LaunchedEffect(saved) { state.value = saved }
    return state
}

@Composable
internal fun rememberSyncedText(saved: String): MutableState<String> {
    val state = rememberSaveable { mutableStateOf(saved) }
    LaunchedEffect(saved) { state.value = saved }
    return state
}

internal fun strategyWaitInputError(mode: String, countText: String, percentText: String): String? = when (mode) {
    WAIT_BEFORE_ANSWER_COUNT ->
        if (countText.toIntOrNull()?.let { it >= 1 } == true) null else "请输入至少 1 的整数"
    WAIT_BEFORE_ANSWER_PERCENT ->
        if (percentText.toIntOrNull()?.let { it in 1..100 } == true) null else "请输入 1-100 的整数比例"
    else -> null
}

internal fun strategyRollcallSaveEnabled(
    intervalText: String,
    mode: String,
    countText: String,
    percentText: String,
): Boolean = pollIntervalSecondsValid(intervalText) && strategyWaitInputError(mode, countText, percentText) == null

@Composable
internal fun StrategyPage(
    settings: AssistantSettings,
    termCode: String,
    current: RollcallSettings,
    themeMode: String,
    onThemeModeChanged: (String) -> Unit,
    onSaved: (RollcallSettings) -> Unit,
    onWidgetToggle: (Boolean) -> Unit,
    onAddWidget: () -> Unit,
    onManualWeekSet: (Int) -> Unit,
    examReminder: ExamReminderSettings = ExamReminderSettings(),
    onExamReminderChanged: (ExamReminderSettings) -> Unit = {},
    onOpenExamAlarmSettings: () -> Unit = {},
    onOpenFullScreenSettings: () -> Unit = {},
) {
    var interval by rememberSyncedText(current.pollIntervalSeconds.toString())
    val number = rememberSyncedBoolean(current.autoAnswerNumber)
    val radar = rememberSyncedBoolean(current.autoAnswerRadar)
    var waitMode by rememberSyncedText(current.waitBeforeAnswerMode)
    var waitCount by rememberSyncedText(current.waitBeforeAnswerCount.toString())
    var waitPercent by rememberSyncedText(current.waitBeforeAnswerPercent.toString())

    val intervalInvalid = !pollIntervalSecondsValid(interval)
    val waitError = strategyWaitInputError(waitMode, waitCount, waitPercent)
    val validRollcallInputs = strategyRollcallSaveEnabled(interval, waitMode, waitCount, waitPercent)

    fun persistRollcall(
        intervalText: String = interval,
        numberEnabled: Boolean = number.value,
        radarEnabled: Boolean = radar.value,
        mode: String = waitMode,
        countText: String = waitCount,
        percentText: String = waitPercent,
    ) {
        if (!strategyRollcallSaveEnabled(intervalText, mode, countText, percentText)) return
        val count = if (mode == WAIT_BEFORE_ANSWER_COUNT) countText.toIntOrNull() ?: return else current.waitBeforeAnswerCount
        val percent = if (mode == WAIT_BEFORE_ANSWER_PERCENT) percentText.toIntOrNull() ?: return else current.waitBeforeAnswerPercent
        val next = current.copy(
            pollIntervalSeconds = (intervalText.toIntOrNull() ?: 30).coerceIn(1, 300),
            autoAnswerNumber = numberEnabled,
            autoAnswerRadar = radarEnabled,
            waitBeforeAnswerMode = mode,
            waitBeforeAnswerCount = count.coerceAtLeast(1),
            waitBeforeAnswerPercent = percent.coerceIn(1, 100),
        )
        if (next == current) return
        settings.saveRollcall(next)
        onSaved(next)
    }

    val numericDirty = interval != current.pollIntervalSeconds.toString() ||
        (waitMode == WAIT_BEFORE_ANSWER_COUNT && waitCount != current.waitBeforeAnswerCount.toString()) ||
        (waitMode == WAIT_BEFORE_ANSWER_PERCENT && waitPercent != current.waitBeforeAnswerPercent.toString())

    LaunchedEffect(interval, waitMode, waitCount, waitPercent) {
        if (!numericDirty || !validRollcallInputs) return@LaunchedEffect
        delay(500)
        persistRollcall()
    }

    var reminderEnabled by rememberSyncedBoolean(examReminder.enabled)
    var reminderMinutes by rememberSyncedText(examReminder.advanceMinutes.toString())
    var fullScreen by rememberSyncedBoolean(examReminder.fullScreenEnabled)
    val reminderMinutesInvalid = reminderMinutes.isNotBlank() && reminderMinutes.toIntOrNull()?.let { it in 0..60 } != true

    fun emitReminder(
        enabled: Boolean = reminderEnabled,
        minutesText: String = reminderMinutes,
        fullScreenFlag: Boolean = fullScreen,
    ) {
        onExamReminderChanged(
            ExamReminderSettings(
                enabled = enabled,
                advanceMinutes = minutesText.toIntOrNull()?.coerceIn(0, 60) ?: 30,
                fullScreenEnabled = fullScreenFlag,
            ),
        )
    }

    LaunchedEffect(reminderMinutes) {
        if (reminderMinutes != examReminder.advanceMinutes.toString()) {
            delay(500)
            if (reminderMinutesInvalid || reminderMinutes.isBlank()) return@LaunchedEffect
            emitReminder()
        }
    }

    var widgetEnabled by rememberSaveable { mutableStateOf(settings.widgetEnabled) }
    var week by rememberSaveable(termCode) { mutableStateOf(settings.manualAcademicWeek(termCode)) }
    var choosingWeek by rememberSaveable { mutableStateOf(false) }
    val calibrationMaxWeek = xmuAcademicCalendarForTerm(termCode)?.totalWeeks ?: 19

    val rollcallStatusLabel = when {
        !validRollcallInputs -> "输入有误，未保存"
        numericDirty -> "正在自动保存…"
        else -> "已自动保存"
    }

    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        SectionHeader("自动签到策略", rollcallStatusLabel)
        AppCard {
            OutlinedTextField(
                value = interval,
                onValueChange = { interval = it.filter(Char::isDigit) },
                label = { Text("轮询间隔（1-300 秒）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = intervalInvalid,
                supportingText = { if (intervalInvalid) Text("请输入 1-300 的整数；留空默认 30 秒") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            SettingSwitch("数字签到", "自动处理（与首页快捷开关同步）", number.value) {
                number.value = it
                persistRollcall(numberEnabled = it)
            }
            SettingSwitch("雷达签到", "使用课程坐标自动处理", radar.value) {
                radar.value = it
                persistRollcall(radarEnabled = it)
            }
            Text(
                "提示：需在老师发起签到前开启并保持监控运行；所有修改会自动保存。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AppCard {
            Text("自动处理时机", fontWeight = FontWeight.Bold)
            SegmentedOptions(
                options = listOf(
                    WAIT_BEFORE_ANSWER_NONE to "立即",
                    WAIT_BEFORE_ANSWER_COUNT to "达到人数",
                    WAIT_BEFORE_ANSWER_PERCENT to "达到比例",
                ),
                selected = waitMode,
                onSelected = { mode ->
                    waitMode = mode
                    persistRollcall(mode = mode)
                },
            )
            if (waitMode == WAIT_BEFORE_ANSWER_COUNT) {
                OutlinedTextField(
                    waitCount,
                    { waitCount = it.filter(Char::isDigit) },
                    label = { Text("达到人数（至少 1 人）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    isError = waitError != null,
                    supportingText = { if (waitError != null) Text(waitError) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            if (waitMode == WAIT_BEFORE_ANSWER_PERCENT) {
                OutlinedTextField(
                    waitPercent,
                    { waitPercent = it.filter(Char::isDigit) },
                    label = { Text("达到比例（1-100%）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    isError = waitError != null,
                    supportingText = { if (waitError != null) Text(waitError) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        }
        SectionHeader("考试提醒")
        AppCard {
            SettingSwitch("考试提醒", "开考前提前提醒（响铃 + 震动）", reminderEnabled) {
                reminderEnabled = it
                emitReminder(enabled = it)
            }
            OutlinedTextField(
                value = reminderMinutes,
                onValueChange = { reminderMinutes = it.filter(Char::isDigit) },
                label = { Text("提前提醒时间（0-60 分钟）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = reminderMinutesInvalid,
                supportingText = { if (reminderMinutesInvalid) Text("请输入 0-60 的整数") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            SettingSwitch("全屏提醒", "锁屏时显示横幅", fullScreen) {
                fullScreen = it
                emitReminder(fullScreenFlag = it)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenExamAlarmSettings, modifier = Modifier.weight(1f)) { Text("闹钟权限") }
                OutlinedButton(onClick = onOpenFullScreenSettings, modifier = Modifier.weight(1f)) { Text("全屏权限") }
            }
        }
        SectionHeader("课表与桌面")
        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("当前周次", fontWeight = FontWeight.Bold)
                    Text(
                        if (week > 0) "第 $week 周 · 手动校准基准" else "自动判断",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = { choosingWeek = !choosingWeek }) { Text(if (choosingWeek) "收起" else "校准周次") }
            }
            if (choosingWeek) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        onClick = { week = 0; choosingWeek = false; onManualWeekSet(0) },
                        color = if (week == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(
                            "自动",
                            color = if (week == 0) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        )
                    }
                    (1..calibrationMaxWeek).forEach { candidate ->
                        Surface(
                            onClick = { week = candidate; choosingWeek = false; onManualWeekSet(candidate) },
                            color = if (week == candidate) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                "第${candidate}周",
                                color = if (week == candidate) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }
            SettingSwitch("今日课程小卡片", "桌面显示当天课程", widgetEnabled) {
                widgetEnabled = it
                onWidgetToggle(it)
            }
            OutlinedButton(onClick = onAddWidget, modifier = Modifier.fillMaxWidth()) { Text("添加到桌面") }
        }
        SectionHeader("外观")
        AppCard {
            SegmentedOptions(
                options = listOf(THEME_MODE_SYSTEM to "跟随系统", THEME_MODE_LIGHT to "浅色", THEME_MODE_DARK to "深色"),
                selected = themeMode,
                onSelected = onThemeModeChanged,
            )
        }
    }
}
