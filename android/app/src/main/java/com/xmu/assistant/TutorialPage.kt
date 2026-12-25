package com.xmu.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun TutorialPage(navigate: (String) -> Unit) {
    val tasks = listOf(
        Triple("01", "登录与开启监控", "需在老师发起签到前开启监控；支持下拉通知栏「签到监控」磁贴与首页一键签到") to "首页",
        Triple("02", "开启自动签到与条件", "在策略页分别开关数字/雷达签到并设置人数或比例条件；二维码签到只提醒") to "策略",
        Triple("03", "雷达签到坐标与采点", "按课程管理多个教室坐标，支持翔安校区预设与教室内 GPS 现场采点") to "课程坐标",
        Triple("04", "微信与 QQ 邮箱通知", "支持本机通知、微信 PushPlus 与免费的 QQ 邮箱（网页版生成 SMTP 授权码）") to "通知",
        Triple("05", "看课表、改安排与导出日历", "支持周课表/日程切换、本地微调上课教室与节次、导出 .ics 系统日历") to "课表",
        Triple("06", "桌面小卡片与外观主题", "在策略页校准当前周次、添加今日课程桌面小卡片并切换深色模式") to "策略",
        Triple("07", "查看成绩、排名与模拟成绩", "固定成绩概览、长图分享、专业排名证明以及实时加权成绩模拟") to "成绩",
        Triple("08", "下载课件与考试安排", "按学年/学期筛选课程批量下载课件，查看考试倒计时并开启考前强提醒") to "课程课件",
    )

    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        AppCard(soft = true) {
            ActionRow(
                R.drawable.ic_nav_help,
                "签到启用教程",
                "按场景直达对应页面，快速上手全部功能",
                trailing = {},
            )
        }
        tasks.forEach { (task, target) ->
            AppCard(onClick = { navigate(target) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(10.dp)) {
                        Text(
                            task.first,
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(task.second, fontWeight = FontWeight.Bold)
                        Text(task.third, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("前往设置 ›", style = MaterialTheme.typography.labelMedium, color = themePrimary(), modifier = Modifier.padding(top = 3.dp))
                    }
                }
            }
        }
        AppCard {
            SectionHeader("常见问题与保活建议", "4 项")
            ActionRow(
                R.drawable.ic_nav_bell,
                "后台保活建议",
                "请在系统电池设置中允许「无限制 / 允许后台运行」，并保持通知权限开启",
                trailing = {},
            )
            ActionRow(
                R.drawable.ic_nav_check,
                "磁贴快捷开关",
                "下拉系统快捷设置面板编辑添加「签到监控」磁贴，无需打开 App 即可启停",
                trailing = {},
            )
            ActionRow(
                R.drawable.ic_nav_help,
                "课程或成绩刷不出来",
                "回到首页重新登录后再手动刷新对应页面",
                trailing = {},
            )
            ActionRow(
                R.drawable.ic_nav_folder,
                "课件显示已保存入口",
                "部分视频/H5 资源受平台限制无法直链下载，助手已保存访问入口",
                trailing = {},
            )
        }
    }
}
