package com.xmu.assistant

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class StrategyPageRollcallUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `strategy page validates inputs and saves opt-in auto sign-in settings and radar locations`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy_page_rollcall_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        RadarLocationStore(context).save(emptyList())
        val settings = AssistantSettings.forTest(context, prefs)
        val savedList = mutableListOf<RollcallSettings>()
        composeRule.setContent {
            XmuMobileTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StrategyPage(
                        settings = settings,
                        termCode = "2026-1",
                        current = RollcallSettings(),
                        themeMode = THEME_MODE_SYSTEM,
                        onThemeModeChanged = {},
                        onSaved = { savedList += it },
                        onWidgetToggle = {},
                        onAddWidget = {},
                        onManualWeekSet = {},
                    )
                }
            }
        }

        // 默认关闭自动签到：用户显式打开后未配置坐标时保存被拦截
        composeRule.onNodeWithTag("switch_auto_number").performScrollTo().assertExists()
        composeRule.onNodeWithTag("switch_auto_number").performClick()
        composeRule.onNodeWithTag("switch_auto_radar").performScrollTo().performClick()

        composeRule.onNodeWithText("开启雷达签到自动处理至少需要 1 个有效位置").performScrollTo().assertExists()
        composeRule.onNodeWithText("保存监控与签到设置").performScrollTo().assertIsNotEnabled()

        composeRule.onNodeWithText("雷达位置列表（每行：纬度,经度,备注）").performScrollTo()
            .performTextReplacement("24.4345,118.0982,教学楼A\n91,118,坏坐标")
        composeRule.onNodeWithText("保存监控与签到设置").performScrollTo().assertIsNotEnabled()

        composeRule.onNodeWithText("雷达位置列表（每行：纬度,经度,备注）").performScrollTo()
            .performTextReplacement("24.4345,118.0982,教学楼A")
        composeRule.onNodeWithText("默认轮询间隔（1-300 秒）").performScrollTo().performTextReplacement("500")
        composeRule.onNodeWithText("请输入 1-300 的整数；留空将使用默认 30 秒").assertExists()
        composeRule.onNodeWithText("保存监控与签到设置").performScrollTo().assertIsNotEnabled().performClick()
        composeRule.runOnIdle { assertEquals(0, savedList.size) }

        composeRule.onNodeWithText("默认轮询间隔（1-300 秒）").performScrollTo().performTextReplacement("45")
        composeRule.onNodeWithText("按比例").performScrollTo().performClick()
        composeRule.onNodeWithText("提交前等待比例（1-100%）").performScrollTo().performTextReplacement("20")
        composeRule.onNodeWithText("保存监控与签到设置").performScrollTo().assertIsEnabled().performClick()

        composeRule.runOnIdle {
            assertEquals(1, savedList.size)
            val saved = savedList.single()
            assertEquals(45, saved.pollIntervalSeconds)
            assertTrue(saved.autoAnswerNumber)
            assertTrue(saved.autoAnswerRadar)
            assertEquals(WAIT_BEFORE_ANSWER_PERCENT, saved.waitBeforeAnswerMode)
            assertEquals(20, saved.waitBeforeAnswerPercent)
            assertEquals(saved, settings.rollcall())
            assertEquals(listOf(RadarLocation(24.4345, 118.0982, "教学楼A")), RadarLocationStore(context).load())
        }
    }

    @Test
    fun `preview strategy page exposes and saves the same opt-in controls`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy_preview_rollcall_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        RadarLocationStore(context).save(emptyList())
        val settings = AssistantSettings.forTest(context, prefs)
        val savedList = mutableListOf<RollcallSettings>()
        composeRule.setContent {
            XmuMobileTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StrategyPreviewPage(
                        settings = settings,
                        termCode = "2026-1",
                        current = RollcallSettings(autoAnswerNumber = true, autoAnswerRadar = true),
                        themeMode = THEME_MODE_SYSTEM,
                        onThemeModeChanged = {},
                        onSaved = { savedList += it },
                        onWidgetToggle = {},
                        onAddWidget = {},
                        onManualWeekSet = {},
                        examReminder = ExamReminderSettings(),
                        onExamReminderChanged = {},
                        onOpenExamAlarmSettings = {},
                        onOpenFullScreenSettings = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("switch_auto_number").performScrollTo().assertExists()
        composeRule.onNodeWithTag("switch_auto_radar").performScrollTo().assertExists()
        // 关掉雷达开关（当前无保存坐标），只保留数字开关保存
        composeRule.onNodeWithTag("switch_auto_radar").performClick()
        composeRule.onNodeWithText("保存监控与签到设置").performScrollTo().assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(1, savedList.size)
            assertTrue(savedList.single().autoAnswerNumber)
            assertFalse(savedList.single().autoAnswerRadar)
            assertEquals(savedList.single(), settings.rollcall())
        }
    }
}
