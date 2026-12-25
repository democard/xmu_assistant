package com.xmu.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun NotificationSettingsPage(
    settings: AssistantSettings,
    current: NotificationSettings,
    onTest: (NotificationSettings) -> Unit,
    onSaved: (NotificationSettings) -> Unit,
) {
    var systemEnabled by rememberSaveable { mutableStateOf(current.systemEnabled) }
    var pushEnabled by rememberSaveable { mutableStateOf(current.pushPlusEnabled) }
    var pushToken by rememberSaveable { mutableStateOf(current.pushPlusToken) }
    var qqEnabled by rememberSaveable { mutableStateOf(current.qqMailEnabled) }
    var qqSender by rememberSaveable { mutableStateOf(current.qqMailSender) }
    var qqPassword by rememberSaveable { mutableStateOf(current.qqMailPassword) }
    var qqRecipient by rememberSaveable { mutableStateOf(current.qqMailRecipient) }
    var qqPorts by rememberSaveable { mutableStateOf(current.qqMailPorts.ifBlank { "465,587" }) }
    val invalidPorts = !smtpPortsValid(qqPorts)

    fun snapshot() = NotificationSettings(
        systemEnabled = systemEnabled,
        pushPlusEnabled = pushEnabled,
        pushPlusToken = pushToken,
        qqMailEnabled = qqEnabled,
        qqMailSender = qqSender,
        qqMailPassword = qqPassword,
        qqMailRecipient = qqRecipient,
        qqMailPorts = qqPorts.ifBlank { "465,587" },
    )

    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        AppCard {
            ChannelHeader(R.drawable.ic_nav_bell, "本机通知", "签到、监控异常与考试提醒", systemEnabled) { systemEnabled = it }
            StatusBadge(if (systemEnabled) "已开启本机推送" else "已关闭", if (systemEnabled) BadgeTone.GREEN else BadgeTone.AMBER)
        }
        AppCard {
            ChannelHeader(R.drawable.ic_nav_check, "微信 PushPlus", "把签到状态推送到微信", pushEnabled) { pushEnabled = it }
            StatusBadge("温馨提示：服务需约 3.5 元实名费用", BadgeTone.AMBER)
            if (pushEnabled) {
                OutlinedTextField(
                    pushToken,
                    { pushToken = it },
                    label = { Text("PushPlus Token") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        AppCard {
            ChannelHeader(R.drawable.ic_nav_folder, "QQ 邮箱", "免费 · 使用 SMTP 授权码", qqEnabled) { qqEnabled = it }
            if (qqEnabled) {
                OutlinedTextField(qqSender, { qqSender = it }, label = { Text("发件 QQ 邮箱") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(
                    qqPassword,
                    { qqPassword = it },
                    label = { Text("SMTP 授权码") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(qqRecipient, { qqRecipient = it }, label = { Text("收件邮箱") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(
                    qqPorts,
                    { qqPorts = it.filter { ch -> ch.isDigit() || ch == ',' } },
                    label = { Text("SMTP 端口") },
                    placeholder = { Text("465,587") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = invalidPorts,
                    supportingText = { if (invalidPorts) Text("端口需为逗号分隔的 1-65535 数字，例如 465,587") },
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { if (!invalidPorts) onTest(snapshot()) },
                enabled = !invalidPorts,
                modifier = Modifier.weight(1f).height(46.dp),
            ) { Text("发送测试通知") }
            Button(
                onClick = {
                    if (invalidPorts) return@Button
                    val saved = snapshot()
                    settings.saveNotifications(saved)
                    onSaved(saved)
                },
                enabled = !invalidPorts,
                modifier = Modifier.weight(1f).height(46.dp),
            ) { Text("保存通知设置") }
        }
    }
}

@Composable
private fun ChannelHeader(icon: Int, title: String, subtitle: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IconBox(icon)
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChecked)
    }
}
