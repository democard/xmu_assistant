package com.xmu.assistant

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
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
@Config(sdk = [34], qualifiers = "w320dp-h640dp")
class StrategyPageRollcallUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `invalid poll interval blocks auto save and valid interval persists with toggles`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy_page_rollcall_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val settings = AssistantSettings.forTest(context, prefs)
        val savedList = mutableListOf<RollcallSettings>()
        composeRule.setContent {
            XmuMobileTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StrategyPage(
                        settings = settings,
                        termCode = "2026-1",
                        current = RollcallSettings(
                            autoAnswerNumber = true,
                            autoAnswerRadar = false,
                            waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT,
                            waitBeforeAnswerCount = 8,
                        ),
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
        composeRule.onNodeWithText("数字签到").assertExists()
        composeRule.onNodeWithText("雷达签到").assertExists()
        composeRule.onNodeWithText("达到人数（至少 1 人）").assertExists()
        composeRule.onNodeWithText("轮询间隔（1-300 秒）").performScrollTo().performTextReplacement("500")
        composeRule.onNodeWithText("请输入 1-300 的整数；留空默认 30 秒").assertExists()
        composeRule.onNodeWithText("输入有误，未保存").assertExists()
        composeRule.mainClock.advanceTimeBy(700L)
        composeRule.runOnIdle { assertEquals(0, savedList.size) }

        composeRule.onNodeWithText("轮询间隔（1-300 秒）").performScrollTo().performTextReplacement("45")
        composeRule.mainClock.advanceTimeBy(700L)
        composeRule.runOnIdle {
            assertEquals(1, savedList.size)
            assertEquals(45, savedList.single().pollIntervalSeconds)
            assertTrue(savedList.single().autoAnswerNumber)
            assertFalse(savedList.single().autoAnswerRadar)
            assertEquals(WAIT_BEFORE_ANSWER_COUNT, savedList.single().waitBeforeAnswerMode)
            assertEquals(8, savedList.single().waitBeforeAnswerCount)
        }
    }

    @Test
    fun `percent threshold validates input and saves immediately when mode changes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy_page_percent_rollcall_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val settings = AssistantSettings.forTest(context, prefs)
        val savedList = mutableListOf<RollcallSettings>()
        composeRule.setContent {
            XmuMobileTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StrategyPage(
                        settings = settings,
                        termCode = "2026-1",
                        current = RollcallSettings(
                            autoAnswerNumber = true,
                            autoAnswerRadar = true,
                            waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_PERCENT,
                            waitBeforeAnswerPercent = 35,
                        ),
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

        composeRule.onNodeWithText("达到比例（1-100%）").performScrollTo().performTextReplacement("101")
        composeRule.onNodeWithText("请输入 1-100 的整数比例").assertExists()
        composeRule.onNodeWithText("输入有误，未保存").assertExists()
        composeRule.mainClock.advanceTimeBy(700L)
        composeRule.runOnIdle { assertEquals(0, savedList.size) }

        composeRule.onNodeWithText("达到比例（1-100%）").performScrollTo().performTextReplacement("40")
        composeRule.mainClock.advanceTimeBy(700L)
        composeRule.runOnIdle {
            assertEquals(1, savedList.size)
            assertTrue(savedList.single().autoAnswerNumber)
            assertTrue(savedList.single().autoAnswerRadar)
            assertEquals(WAIT_BEFORE_ANSWER_PERCENT, savedList.single().waitBeforeAnswerMode)
            assertEquals(40, savedList.single().waitBeforeAnswerPercent)
        }

        composeRule.onNodeWithText("立即").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(2, savedList.size)
            assertEquals(WAIT_BEFORE_ANSWER_NONE, savedList.last().waitBeforeAnswerMode)
        }
    }
}
