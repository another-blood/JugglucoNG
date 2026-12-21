package tk.glucodata.ui

import androidx.compose.ui.res.stringResource
import tk.glucodata.R
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.*
import tk.glucodata.ui.util.GlucoseFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun WearHistoryEntry(open: () -> Unit) {
    OutlinedButton(shapes = ButtonDefaults.shapes(), onClick = open, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text("佩戴历史与校准管理")
    }
}

private fun WearGroup.title(family: String?): String {
    val label = when (family) {
        "anytime" -> "鱼跃"
        "sibionics" -> "硅基"
        "mq" -> "MQ / Glutec"
        "aidex" -> "AiDEX"
        else -> "来源"
    }
    return "$label · …" + serial.takeLast(6)
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun WearParameters.summary(): String = buildString {
    fun field(label: String, key: String) {
        if (!config.isNull(key)) appendLine("$label  " + config.getString(key))
    }
    field("型号", "family")
    field("型号", "variant")
    field("固件", "firmware_version")
    field("K0", "effective_mk4_k0")
    if (config.has("effective_linear_k")) {
        field("线性 K", "effective_linear_k")
        field("线性 R", "effective_linear_r")
    } else {
        field("K", "k")
        field("B", "b")
    }
    field("电压模式", "voltage_mode")
    field("初始灵敏度", "effective_initial_sensitivity")
    field("工厂灵敏度", "factory_sensitivity")
    field("灵敏度", "sensitivity")
    field("系数", "multiplier")
    field("指尖参考点", "active_references")
    val source = when (val key = config.optString("parameter_source")) {
        "probe_qr" -> "探头二维码"
        "manual_override" -> "手动设置"
        "legacy_short_code" -> "旧短码"
        "local_reference" -> "本地参考值"
        "vendor_qr_seed" -> "厂商二维码初始参数"
        "runtime_coefficients" -> "运行时系数"
        "firmware_parameters_unknown" -> "设备计算，固件参数未知"
        "default" -> "默认参数"
        else -> key
    }
    if (config.optBoolean("uses_default_parameters")) appendLine("使用默认参数")
    else if (source.isNotBlank()) appendLine(source)
    if (qrId == null) append("未关联二维码")
    else {
        append("二维码 · $qrKind · " + qrHash?.take(10))
        append(if (confirmed) " · 已确认" else " · 归属未确认")
    }
}

@Composable
internal fun WearHistoryScreen(close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val repo = remember(context) { WearHistoryRepository(context) }
    val scope = rememberCoroutineScope()
    val date = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss XXX", Locale.getDefault()) }
    val mmol = GlucoseFormatter.isMmolApp()
    val unit = if (mmol) "mmol/L" else "mg/dL"
    fun value(v: Float) = GlucoseFormatter.formatFromMgDl(v, mmol)
    fun time(ms: Long) = date.format(Date(ms))
    var groups by remember { mutableStateOf(emptyList<WearGroup>()) }
    var labels by remember { mutableStateOf(emptyMap<String, String>()) }
    var selected by remember { mutableStateOf<WearGroup?>(null) }
    var detail by remember { mutableStateOf<WearDetails?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var readings by remember { mutableStateOf(emptyList<HistoryReading>()) }
    var preview by remember { mutableStateOf<WearPlan?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var cleanupPending by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun load(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ReplayUnavailable) {
                message = e.reason
            } catch (_: Exception) {
                cleanupPending = withContext(Dispatchers.IO) { runCatching { repo.pending() }.getOrDefault(true) }
                message = "无法完成操作，请刷新后检查记录。"
            } finally {
                busy = false
            }
        }
    }
    suspend fun refresh() {
        val all = withContext(Dispatchers.IO) { repo.groups() }
        groups = all
        cleanupPending = withContext(Dispatchers.IO) { repo.pending() }
        labels = withContext(Dispatchers.IO) { repo.families(all) }
        val old = selected ?: return
        selected = all.firstOrNull { it.device == old.device && it.wear == old.wear &&
            (it.wear != null && it.device != null || it.serial == old.serial) }
        selected?.let {
            detail = withContext(Dispatchers.IO) { repo.details(it) }
            page = 0
            readings = withContext(Dispatchers.IO) { repo.page(it, 0) }
        }
    }
    fun back() {
        if (busy) return
        if (selected == null) close() else {
            selected = null
            detail = null
            message = null
        }
    }
    BackHandler { back() }
    LaunchedEffect(repo) { load { refresh() } }
    val group = selected
    val info = detail
    if (confirmDelete && group!=null && info!=null) {
        AlertDialog(onDismissRequest = { confirmDelete=false },title = { Text("删除本次佩戴历史？") },
            text = { Text(group.title(info.family)+" · "+group.wear?.take(8)+"\n"+
                "${group.count} 条血糖，${info.versions.size} 个参数版本，${info.revisionCount} 条修订。\n"+
                "将清除本周期的本地采样、重算输入和不再使用的参数。其他周期、未知记录和云端副本会保留。此操作无法撤销。") },
            confirmButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = {
                confirmDelete=false
                load {
                    withContext(Dispatchers.IO) { repo.remove(group) }
                    selected=null
                    detail=null
                    refresh()
                    UiRefreshBus.requestDataRefresh()
                    message="已删除本次佩戴历史"
                }
            }) { Text("确认删除",color=MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { confirmDelete=false }) { Text("取消") } })
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(shapes = ButtonDefaults.shapes(), onClick = ::back, enabled = !busy) { Text("返回") }
            Text("佩戴历史与校准管理", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(shapes = ButtonDefaults.shapes(), onClick = { load { refresh() } }, enabled = !busy) { Text("刷新") }
        }
        if (cleanupPending) TextButton(shapes = ButtonDefaults.shapes(), onClick = {
            load { withContext(Dispatchers.IO) { repo.retryCleanup() }; refresh() }
        },enabled=!busy) { Text("历史恢复或清理未完成 · 重试") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it, Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.primary) }
        if (group == null || info == null) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 96.dp)) {
                item { Note("按最近采样排序。时间按手机当前时区显示，历史采样时间保持不变。") }
                if (groups.isEmpty() && !busy) item { Text("暂无血糖记录") }
                items(groups) { g ->
                    Card(onClick = {
                        load {
                            val d = withContext(Dispatchers.IO) { repo.details(g) }
                            val r = withContext(Dispatchers.IO) { repo.page(g, 0) }
                            selected = g
                            detail = d
                            page = 0
                            tab = 0
                            readings = r
                        }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(g.title(labels[g.device]), style = MaterialTheme.typography.titleMedium)
                            Text(if (g.wear == null || g.device == null) "周期未知 · 仅查看" else
                                "探头周期 " + g.wear.take(8) + " · " + g.versions + " 个参数版本")
                            Note(time(g.firstMs) + " 起，共 " + g.count + " 条")
                            Note("最后采样 " + time(g.lastMs))
                        }
                    }
                }
            }
        } else {
            Text(group.title(info.family) + " · " + group.count + " 条", style = MaterialTheme.typography.titleMedium)
            Note("设备 " + (group.device?.take(8) ?: "未知") + " · 周期 " + (group.wear?.take(8) ?: "未知"))
            Note(info.start?.let { "开始 " + time(it) } ?: "缺少完整归属依据，保留原始记录，仅供查看。")
            info.end?.let { Note("周期结束 " + time(it)) }
            if (info.conflict) Note("周期边界有冲突，已保留原始采样，暂停重算和删除。")
            if (!info.conflict && info.end!=null && info.end<=System.currentTimeMillis())
                TextButton(shapes = ButtonDefaults.shapes(), onClick={ confirmDelete=true },enabled=!busy && !cleanupPending) {
                    Text("删除本次佩戴历史", color=MaterialTheme.colorScheme.error)
                }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("采样", "校准参数", "修订记录").forEachIndexed { index, name ->
                    FilterChip(selected = index == tab, onClick = { tab = index }, label = { Text(name) })
                }
            }
            key(tab, page) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 100.dp)) {
                    when (tab) {
                        0 -> {
                            item {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    fun go(n: Int) = load {
                                        readings = withContext(Dispatchers.IO) { repo.page(group, n) }
                                        page = n
                                    }
                                    TextButton(shapes = ButtonDefaults.shapes(), onClick = { go(page - 1) }, enabled = !busy && page > 0) { Text("上一页") }
                                    Note("第 " + (page + 1) + " 页 · " + unit)
                                    TextButton(shapes = ButtonDefaults.shapes(), onClick = { go(page + 1) }, enabled = !busy && (page + 1) * WearHistoryRepository.PAGE_SIZE < group.count) { Text("下一页") }
                                }
                            }
                            items(readings) { r ->
                                Column {
                                    Note(time(r.timestamp) + " · " + (r.parameterVersionId?.take(8) ?: "参数未知"))
                                    r.cgmSampleId?.let { Note("采样 " + it.take(8)) }
                                    Text(stringResource(R.string.wear_sample_values, if (r.value > 0) value(r.value) else "—",
                                        if (r.rawValue > 0) value(r.rawValue) else "—"))
                                    HorizontalDivider(Modifier.padding(top = 8.dp))
                                }
                            }
                        }
                        1 -> {
                            item { Note(if (info.versions.isEmpty()) "没有可核对的参数档案。" else
                                "选择本周期用过的版本预览。重算不会修改实时算法或其他探头。") }
                            items(info.versions) { v ->
                                OutlinedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(v.algorithm + " · " + v.id.take(8), style = MaterialTheme.typography.titleMedium)
                                        Note("版本首次记录 " + time(v.recorded))
                                        Text(v.summary())
                                        v.qrEntered?.let { Note("二维码首次录入 " + time(it)) }
                                        if (!v.supported || !v.confirmed && info.family != "mq")
                                            Note("缺少可复现的参数或归属证据，仅供查看。")
                                        else {
                                            if (info.family == "mq") Note("按此版本固定 K、B 重放，不使用二维码推断归属。")
                                            OutlinedButton(shapes = ButtonDefaults.shapes(), onClick = {
                                                load {
                                                    val plan = withContext(Dispatchers.IO) { repo.preview(group, v.id) }
                                                    if (plan.changes.isEmpty()) message = "已核对，结果相同。跳过 " + plan.skipped + " 条。"
                                                    else preview = plan
                                                }
                                            }, enabled = !busy && !cleanupPending && !info.conflict) { Text("预览本周期重算") }
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            item { Note(if (info.changes.isEmpty()) "暂无本页提交的修订。" else "最近 20 条本地修订 · $unit") }
                            items(info.changes) { r ->
                                Column {
                                    Note(time(r.revisedAt) + " · 采样 " + r.sampleId.take(8))
                                    Text(if (r.oldVersion == r.newVersion) "同版本重算 · " + r.newVersion.take(8)
                                        else r.oldVersion.take(8) + " → " + r.newVersion.take(8))
                                    Text(stringResource(R.string.wear_revision_values, value(r.oldValue), value(r.newValue),
                                        value(r.oldRaw), value(r.newRaw)))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    preview?.let { plan ->
        AlertDialog(onDismissRequest = { preview = null }, title = { Text("确认修订本地历史？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("周期 " + plan.group.wear?.take(8) + " · 目标版本 " + plan.version.take(8))
                    Text("修订 " + plan.changes.size + " 条，其中数值变化 " +
                        plan.changes.count { (a,b) -> a.value != b.value || a.rawValue != b.rawValue } +
                        " 条。跳过 " + plan.skipped + " 条。")
                    Note("最近最多 5 条变更 · $unit")
                    plan.changes.takeLast(5).reversed().forEach { (a,b) ->
                        Note(time(a.timestamp))
                        Text(stringResource(R.string.wear_revision_values, value(a.value), value(b.value),
                            value(a.rawValue), value(b.rawValue)))
                    }
                    Text("变化的通道会清除对应的旧显示缓存。原值会记入修订记录。只更新手机本地历史，不会重置探头、修改实时参数或主动补传到其他平台。")
                }
            },
            dismissButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { preview = null }) { Text("取消") } },
            confirmButton = { Button(shapes = ButtonDefaults.shapes(), onClick = {
                preview = null
                load {
                    val count = withContext(Dispatchers.IO) { repo.apply(plan) }
                    UiRefreshBus.requestDataRefresh()
                    refresh()
                    message = "已修订 $count 条本地记录"
                }
            }) { Text("确认修订") } })
    }
}
