package com.openminis.app.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

@Composable
internal fun CorePicker(vm: ChatViewModel, onClose: () -> Unit) {
    val active by vm.chatCore.collectAsState()
    val streaming by vm.isStreaming.collectAsState()
    val scope = rememberCoroutineScope()
    var testing by remember(vm) { mutableStateOf(false) }
    var report by remember(vm) { mutableStateOf("") }
    val compacting by vm.isCompacting.collectAsState()
    val running = streaming || testing || compacting
    val appliedCompat by vm.piCompatibility.collectAsState()
    var next by remember(vm, active) { mutableStateOf(active) }
    var compat by remember(vm, appliedCompat) { mutableStateOf(appliedCompat) }
    val selectedCompat = next == ChatCore.PI && compat
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("核心与运行环境") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val route = if (appliedCompat) " · Chroot 兼容" else ""
                val pending = if (next != active || selectedCompat != appliedCompat) "（选择尚未应用）" else ""
                Text("当前对话：${active.label}$route$pending", style=MaterialTheme.typography.labelLarge, color=MaterialTheme.colorScheme.primary)
                Column(Modifier.selectableGroup()) {
                    ChatCore.entries.forEach { item ->
                        Row(Modifier.fillMaxWidth().heightIn(min=60.dp).selectable(
                            selected=next==item, enabled=!running, role=Role.RadioButton, onClick={ next=item }),
                            verticalAlignment=Alignment.CenterVertically) {
                            RadioButton(next==item, onClick=null, enabled=!running)
                            Spacer(Modifier.width(14.dp))
                            Column {
                                Text(item.label, style=MaterialTheme.typography.titleSmall)
                                Text(when(item) {
                                    ChatCore.MINIS -> "原生循环 · 支持并行工具"
                                    ChatCore.FREEHAND -> "自主执行 · 可折叠本轮旧工具输出"
                                    ChatCore.PI -> "工程协作 · 定位、精改与验证"
                                }, style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical=10.dp))
                Text("本机引擎",style=MaterialTheme.typography.titleSmall)
                Text("默认使用内置运行时，启动核心无需 Root。命令和终端仍需 Chroot 授权。",style=MaterialTheme.typography.bodySmall)
                if (next == ChatCore.PI) {
                    Row(Modifier.fillMaxWidth().toggleable(value = compat, enabled = !running,
                        role = Role.Switch, onValueChange = { compat = it; report = "" }),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Pi 兼容启动", style = MaterialTheme.typography.titleSmall)
                            Text("直启失败时可选。通过 Chroot 启动同一 Pi，需 Root 授权。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = compat, enabled = !running, onCheckedChange = null)
                    }
                }
                if (!vm.isDraftSession || !vm.currentSessionId.startsWith("__new__")) {
                    var location by remember(vm) { mutableStateOf("") }
                    LaunchedEffect(vm.currentSessionId) {
                        location = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.openminis.app.sandbox.HostPaths.workspace(vm.context,vm.currentSessionId).absolutePath
                        }
                    }
                    if(location.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer { Text(location,style=MaterialTheme.typography.bodySmall) }
                }
                Column {
                    TextButton(enabled=!running, onClick={
                        testing = true
                        report = ""
                        scope.launch {
                            try {
                                for (core in listOf(ChatCore.FREEHAND, ChatCore.PI)) {
                                    val useCompat = core == ChatCore.PI && selectedCompat
                                    val sid = vm.currentSessionId.takeUnless { it.isBlank() || it.startsWith("__new__") } ?: "selfcheck"
                                    val run = CoreRun(vm.context, core, sid, useCompat)
                                    val result = try {
                                        "通过 · ${run.selfCheck()}"
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { "失败 · ${run.diagnostic(e)}" }
                                    val method = if (useCompat) "Chroot 兼容" else "直启"
                                    report += "${core.label}（$method）：$result\n"
                                }
                            } finally { testing = false }
                        }
                    }) { Text(if(testing) "检测中…" else "自检双核心（不调用模型）") }
                    if(report.isNotEmpty()) Text(report.trim(), style=MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(12.dp))
                Text(if(streaming || compacting) "请等当前任务结束后再切换。" else "切换时同步更换执行指令，沿用历史、人格、模型、技能和工作区。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary)
            }
        },
        confirmButton = { TextButton(enabled=!running,onClick={ if(vm.saveChatCore(next,selectedCompat)) onClose() }) { Text("应用") } },
        dismissButton = { TextButton(onClick=onClose) { Text("取消") } }
    )
}
