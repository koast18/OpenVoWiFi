package com.furwolf.openvowifi.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.data.VoWiFiConfig

@Composable
fun ConfigScreen(
    state: OpenVoWiFiUiState,
    onUpdateConfig: (VoWiFiConfig, Boolean) -> Unit,
    onReadCard: () -> Unit,
    onTestEpdg: () -> Unit,
    onRunSimProbe: () -> Unit,
    onTestEnvelope: (String) -> Unit,
    onRequestNotifPermission: () -> Unit
) {
    var epdg by remember { mutableStateOf(state.config.epdgOverride) }
    var apn by remember { mutableStateOf(state.config.apn) }
    var nai by remember { mutableStateOf(state.config.naiOverride) }
    var smsc by remember { mutableStateOf(state.config.smscOverride) }
    var envelopePlmn by remember { mutableStateOf("23487") }
    var usbCard by remember { mutableStateOf(state.config.cardSource.equals("usb", true)) }
    var usbReader by remember { mutableStateOf(state.config.usbReaderName) }
    var usbSlotText by remember { mutableStateOf(state.config.usbSlot.toString()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Android 13+ 通知权限提醒卡片
        if (!state.hasNotifPermission) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsActive,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "未开启通知权限，后台新短信与语音来电将无法弹窗提醒",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = onRequestNotifPermission) {
                        Text("开启", fontSize = 12.sp)
                    }
                }
            }
        }

        // 卡片 1：当前 SIM / eSIM 信息
        SettingsSectionCard(icon = Icons.Rounded.SimCard, title = "当前激活 SIM / eSIM Profile") {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = state.cardInfoText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(12.dp)
                )
            }
            Spacer(Modifier.height(10.dp))
            FilledTonalButton(
                onClick = onReadCard,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.SimCard, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("读取当前卡信息")
            }
        }

        // 卡片 1.5：卡片来源（手机卡槽 / 外置 USB 读卡器）
        SettingsSectionCard(icon = Icons.Rounded.SimCard, title = "卡片来源") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (usbCard) "外置 USB 读卡器 (CCID)" else "手机 OMAPI (SIM 卡槽)",
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp
                    )
                    Text(
                        text = if (usbCard)
                            "直连读卡器，不看卡内 ARA-M；需 OTG 供电 + USB 授权"
                        else
                            "走系统 SE HAL，需卡内 ARA-M 放行本应用签名",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 16.sp
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(
                    checked = usbCard,
                    onCheckedChange = {
                        usbCard = it
                        onUpdateConfig(
                            VoWiFiConfig(
                                epdg, apn, nai, smsc,
                                cardSource = if (it) "usb" else "omapi",
                                usbReaderName = usbReader,
                                usbSlot = usbSlotText.toIntOrNull() ?: 0
                            ),
                            false
                        )
                    }
                )
            }
            if (usbCard) {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = usbReader,
                    onValueChange = {
                        usbReader = it
                        onUpdateConfig(
                            VoWiFiConfig(
                                epdg, apn, nai, smsc,
                                cardSource = "usb",
                                usbReaderName = it,
                                usbSlot = usbSlotText.toIntOrNull() ?: 0
                            ),
                            false
                        )
                    },
                    label = { Text("读卡器名（留空=第一个）") },
                    placeholder = { Text("例如 kkesim / ACR38") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = usbSlotText,
                    onValueChange = { v ->
                        if (v.all { it.isDigit() }) {
                            usbSlotText = v
                            onUpdateConfig(
                                VoWiFiConfig(
                                    epdg, apn, nai, smsc,
                                    cardSource = "usb",
                                    usbReaderName = usbReader,
                                    usbSlot = v.toIntOrNull() ?: 0
                                ),
                                false
                            )
                        }
                    },
                    label = { Text("槽位号（多槽读卡器，一般 0）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // 卡片 2：ePDG 与短信参数
        SettingsSectionCard(icon = Icons.Rounded.Tune, title = "ePDG 与短信参数（留空自动推导）") {
            OutlinedTextField(
                value = epdg,
                onValueChange = {
                    epdg = it
                    onUpdateConfig(VoWiFiConfig(it, apn, nai, smsc), false)
                },
                label = { Text("ePDG 域名 / IP") },
                placeholder = { Text(state.defaultEpdgHint.ifEmpty { "留空按当前卡 MCC/MNC 自动推导" }) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = apn,
                onValueChange = {
                    apn = it
                    onUpdateConfig(VoWiFiConfig(epdg, it, nai, smsc), false)
                },
                label = { Text("APN (IDr)") },
                placeholder = { Text("默认 ims") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = nai,
                onValueChange = {
                    nai = it
                    onUpdateConfig(VoWiFiConfig(epdg, apn, it, smsc), false)
                },
                label = { Text("NAI 覆盖（可选）") },
                placeholder = { Text("留空按 3GPP 标准自动生成") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = smsc,
                onValueChange = {
                    smsc = it
                    onUpdateConfig(VoWiFiConfig(epdg, apn, nai, it), false)
                },
                label = { Text("SMSC 短信中心号码") },
                placeholder = {
                    val hint = state.learnedSmsc?.let { "已自动获取: $it" } ?: "留空使用卡内 EF_SMSP 或收信自动学习"
                    Text(hint)
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { onUpdateConfig(VoWiFiConfig(epdg, apn, nai, smsc), true) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("保存配置")
            }
        }

        // 卡片 3：网络与 SIM 诊断
        SettingsSectionCard(icon = Icons.Rounded.BugReport, title = "诊断工具与后台保活说明") {
            Text(
                text = "• 采用纯用户态 ESP 隧道，不占用手机 VPN，不接管系统电话。\n• 长时间锁屏待机建议在系统耗电管理中允许本应用后台运行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onTestEpdg,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("测试 ePDG", fontSize = 12.5.sp)
                }
                OutlinedButton(
                    onClick = onRunSimProbe,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("SIM 诊断", fontSize = 12.5.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = "多 IMSI 归属地触发：飞行模式下向卡片模拟上报归属地 PLMN（STK ENVELOPE），用于将多 IMSI 卡从漫游槽位切换回本土主 IMSI。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 17.sp
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = envelopePlmn,
                    onValueChange = { envelopePlmn = it.filter { ch -> ch.isDigit() }.take(6) },
                    label = { Text("归属地 PLMN") },
                    placeholder = { Text("如 23487 / 23415") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = { onTestEnvelope(envelopePlmn) }
                ) {
                    Text("发送 ENVELOPE", fontSize = 12.sp)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SettingsSectionCard(
    icon: ImageVector,
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.5.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}
