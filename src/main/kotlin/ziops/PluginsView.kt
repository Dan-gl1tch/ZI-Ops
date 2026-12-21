package ziops

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.input.pointer.*
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.serialization.json.*
import java.nio.file.Files

@OptIn(ExperimentalComposeUiApi::class)
@Composable fun PluginsView(m: DesktopModel) {
    var showCodes by remember { mutableStateOf(false) }
    if (showCodes) PluginCodeHelp { showCodes = false }
    var sources by remember(m.revision) { mutableStateOf(m.settings.array("plugins")) }
    var sortColumn by remember { mutableIntStateOf(0) }
    var reverse by remember { mutableStateOf(false) }
    var selection by remember(m.pluginScanTarget) { mutableStateOf(PluginSelection()) }
    var custom by remember(m.revision) { mutableStateOf(customPluginKeys(m.settings)) }
    var folder by remember(m.revision) { mutableStateOf(m.settings["plugins_server_path"]) }
    val ready = !m.busy && m.pluginScanTarget == pluginScanTarget(m.settings, folder)
    var pane: LayoutCoordinates? by remember { mutableStateOf(null) }
    var tableBounds by remember { mutableStateOf(Rect.Zero) }
    var updateBounds by remember { mutableStateOf(Rect.Zero) }
    var rollbackBounds by remember { mutableStateOf(Rect.Zero) }
    fun replace(value: JsonArray) { sources = value; m.settings.set("plugins", value) }
    Column(Modifier.fillMaxSize().onGloballyPositioned { pane = it }
        .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
            val point = event.changes.firstOrNull()?.position
            val windowPoint = pane?.takeIf { it.isAttached }?.let { coords -> point?.let(coords::localToWindow) }
            if (event.buttons.isPrimaryPressed && windowPoint != null && !tableBounds.contains(windowPoint) && !updateBounds.contains(windowPoint) && !rollbackBounds.contains(windowPoint)) {
                if (selection.files.isNotEmpty()) selection = PluginSelection()
            }
        }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Section("⌕ Установленные плагины на сервере", Modifier.weight(1.126f)) {
            Spacer(Modifier.height(3.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Путь на сервер"); SmallInput(folder, {
                    folder = it; m.settings.set("plugins_server_path", it); selection = PluginSelection()
                }, Modifier.width(175.dp).height(27.dp))
                AccentButton("Проверить версии", !m.busy) {
                    selection = PluginSelection()
                    val scanSources = sources
                    m.work(Job.SCAN) { scanPlugins(m, scanSources) }
                }
                Button(onClick = { showCodes = true }, modifier = Modifier.height(32.dp)) { Text("Коды ошибок") }
                Button(enabled = ready && selection.files.size == 1, onClick = {
                    selection.files.singleOrNull()?.let { file ->
                        m.preview(Job.ROLLBACK) { pluginRollbackPlan(m.settings.snapshot(), file, m::pluginLog) }
                    }
                }, modifier = Modifier.height(32.dp).onGloballyPositioned { rollbackBounds = it.boundsInWindow() }) { Text("Вернуть прошлый .cs") }
                Box(Modifier.onGloballyPositioned { updateBounds = it.boundsInWindow() }) {
                AccentButton("Обновить выбранные (${selection.files.size})", ready && selection.files.isNotEmpty()) {
                    if (selection.files.isEmpty() || m.pluginScanTarget != pluginScanTarget(m.settings)) return@AccentButton
                    val snapshot = m.settings.snapshot()
                    val (queue, missing) = selectedPluginSources(m.pluginRows, selection.files, sources, snapshot["plugins_server_path"])
                    if (queue.isEmpty()) {
                        m.pluginLog("Для выбранных плагинов нет однозначных прямых ссылок на .cs: ${missing.joinToString()}")
                    } else {
                        val plan = queue.joinToString("\n") { entry ->
                            val file = entry.jsonObject.getValue("name").jsonPrimitive.content
                            val row = m.pluginRows.first { it[0] == file }
                            if (isCustomPlugin(file, row[1], custom)) "$file (только локальная копия)" else file
                        }
                        val skipped = if (missing.isEmpty()) "" else "\n\nПропущены (нет однозначной ссылки): ${missing.joinToString()}"
                        val selectedHasCustom = m.pluginRows.any { it[0] in selection.files && isCustomPlugin(it[0], it[1], custom) }
                        if (!prepareCustomFolder(snapshot, selectedHasCustom)) return@AccentButton
                        m.confirm = PendingWork(Job.SELECTED, "Проверить и обновить только эти плагины в ${snapshot["plugins_server_path"].ifBlank { "oxide/plugins/" }}?\n\n$plan$skipped") {
                            m.publish { m.pluginOperation = "Выборочное обновление"; m.pluginsChecked = 0; m.pluginsTotal = queue.size }
                            processPlugins(snapshot, queue, true, m::pluginLog) { done, total ->
                                m.publish { m.pluginsChecked = done; m.pluginsTotal = total }
                            }
                        }
                    }
                }
                }
            }
            Spacer(Modifier.height(4.dp))
            val headers = listOf("Файл", "Название", "Автор", "Текущая", "Последняя", "Кастомный", "Статус")
            Column(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { tableBounds = it.boundsInWindow() }.border(1.dp, MaterialTheme.colorScheme.onSurfaceVariant).background(MaterialTheme.colorScheme.surfaceVariant)) {
                val divider = MaterialTheme.colorScheme.outline.copy(alpha = 0.30f)
                Row(Modifier.fillMaxWidth().height(27.dp).padding(end = 12.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
                    headers.forEachIndexed { index, name ->
                        Box(Modifier.weight(1f).fillMaxHeight().drawBehind {
                            if (index < headers.lastIndex) drawLine(divider, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height))
                            drawLine(divider, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f))
                        }.clickable {
                            if (sortColumn == index) reverse = !reverse else { sortColumn = index; reverse = false }
                        }.padding(horizontal = 4.dp), contentAlignment = if (index < 3) Alignment.CenterStart else Alignment.Center) {
                            Text(name + if (sortColumn == index) (if (reverse) " ▼" else " ▲") else "", fontWeight = FontWeight.Bold)
                        }
                    }
                }
                val scroll = rememberScrollState()
                Box(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxSize().onPointerEvent(PointerEventType.Press) {
                        if (it.buttons.isPrimaryPressed) selection = PluginSelection()
                    })
                    Column(Modifier.fillMaxWidth().padding(end = 12.dp).verticalScroll(scroll)) {
                        val sorted = remember(m.pluginRows, sortColumn, reverse, custom) { sortPluginRows(m.pluginRows, sortColumn, reverse, custom) }
                        val visibleFiles = remember(sorted) { sorted.map { it[0] } }
                        sorted.forEach { row -> key(row[0]) {
                            val file = row[0]
                            val checked = isCustomPlugin(file, row[1], custom)
                            val chosen = file in selection.files
                            val foreground = if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                            Row(Modifier.fillMaxWidth().heightIn(min = 30.dp).then(
                                if (chosen) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier
                            )) {
                                row.forEachIndexed { index, text ->
                                    val cell = Modifier.weight(1f).height(30.dp).drawBehind {
                                        if (index < row.lastIndex) drawLine(divider, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height))
                                        drawLine(divider, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f))
                                    }
                                    if (index == 5) {
                                        Box(cell, contentAlignment = Alignment.Center) {
                                            Box(Modifier.size(20.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surface)
                                                .border(2.dp, MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(4.dp))
                                                .semantics { contentDescription = "Кастомный плагин $file" }
                                                .toggleable(checked, enabled = !m.busy, role = Role.Checkbox) {
                                                    custom = setCustomPlugin(m.settings, file, row[1], it)
                                                }, contentAlignment = Alignment.Center) {
                                                if (checked) UiGlyph(Glyph.Close, Modifier.size(12.dp), MaterialTheme.colorScheme.onSurface)
                                            }
                                        }
                                    } else {
                                        var shift by remember { mutableStateOf(false) }
                                        var ctrl by remember { mutableStateOf(false) }
                                        Box(cell.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) {
                                            shift = it.keyboardModifiers.isShiftPressed
                                            ctrl = it.keyboardModifiers.isCtrlPressed
                                        }.clickable(enabled = ready) {
                                            selection = selection.click(file, visibleFiles, shift, ctrl)
                                            shift = false; ctrl = false
                                        }.semantics { selected = chosen }.padding(horizontal = 4.dp), contentAlignment = if (index < 3) Alignment.CenterStart else Alignment.Center) {
                                            Text(text, color = foreground, maxLines = 1, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        } }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
        }
        Section("▣ Автообновление плагинов по URL", Modifier.weight(1f)) {
            Text("Обновляются только устаревшие плагины. Новые версии кастомных сохраняются в Custom на ПК.", color = hintColor())
            Row(Modifier.fillMaxWidth()) {
                listOf("Название", "URL скачивания (.cs)", "Страница версии", "Путь на сервере").forEachIndexed { i, title -> Text(title, Modifier.weight(sourceWeights[i]), style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.width(36.dp))
            }
            val scroll = rememberScrollState()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize().padding(end = 14.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    sources.forEachIndexed { index, element -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf("name", "url", "page", "remote").forEachIndexed { i, key ->
                            SmallInput(element.jsonObject[key]?.jsonPrimitive?.content.orEmpty(), { value ->
                                replace(JsonArray(sources.mapIndexed { n, row -> if (n == index) JsonObject(row.jsonObject + (key to JsonPrimitive(value))) else row }))
                            }, Modifier.weight(sourceWeights[i]).height(27.dp))
                        }
                        SquareButton(Glyph.Close, "Убрать источник обновления") { replace(JsonArray(sources.filterIndexed { n, _ -> n != index })) }
                    } }
                }
                VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { replace(JsonArray(sources + buildJsonObject { put("name", ""); put("url", ""); put("page", ""); put("remote", "oxide/plugins/") })) }) { Text("+ Добавить") }
                Button(onClick = { choose(true)?.let { Files.writeString(it, sources.toString()) } }) { Text("▣ Сохранить список") }
                Button(onClick = { choose()?.let { path -> runCatching { json.parseToJsonElement(Files.readString(path)).jsonArray }.onSuccess(::replace).onFailure { m.log("Ошибка списка: ${it.message}") } } }) { Text("▱ Загрузить список") }
                Button(onClick = { replace(JsonArray(emptyList())) }) { Text("▤ Очистить") }
                Spacer(Modifier.weight(1f))
                AccentButton("▣ Обновить все", !m.busy) {
                    m.pluginOperation = "Обработано"; m.pluginsChecked = 0; m.pluginsTotal = sources.size
                    val snapshot = m.settings.snapshot()
                    if (!prepareCustomFolder(snapshot, sources.isNotEmpty() && customPluginKeys(snapshot).isNotEmpty())) return@AccentButton
                    m.work(Job.UPDATE) { processPlugins(snapshot, sources, true, m::pluginLog) { done, total -> m.publish { m.pluginsChecked = done; m.pluginsTotal = total } } }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            Status(m, barWidth = 220.dp)
            if (m.activeJob?.pluginProgress == true && m.pluginsTotal > 0) {
                val done = m.pluginsChecked.coerceIn(0, m.pluginsTotal)
                Text("$done из ${m.pluginsTotal}", style = MaterialTheme.typography.bodySmall)
            }
        }
        ResizableLogPanel(m, 3, 180f)
    }
}
@Composable private fun PluginCodeHelp(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Коды проверки и обновления") },
        text = {
            Column(Modifier.heightIn(max = 470.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((code, description) in pluginDiagnosticHelp) {
                    Column {
                        Text(code, fontWeight = FontWeight.Bold)
                        Text(description, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("FTP 550 и HTTP 404 — ответы сервера, не коды ZI-Ops. Успешная замена файла по FTP не подтверждает загрузку плагина в Oxide.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onClick = onClose) { Text("Закрыть") } }
    )
}

private val pluginDiagnosticHelp = listOf(
    "ZI-FTP-STAGE" to "FTP не принял временный файл. Замены не было.",
    "ZI-FTP-STAGE-VERIFY" to "Временный файл не читается или повреждён. Замены не было.",
    "ZI-FTP-RENAME" to "FTP отказал в замене. Старый файл не удалён.",
    "ZI-FTP-FINAL-VERIFY" to "FTP принял замену, но итоговый файл не удалось подтвердить.",
    "ZI-SOURCE-HTTP" to "Сайт-источник вернул HTTP-ошибку при скачивании.",
    "ZI-PLUGIN-CHECK" to "Не удалось проверить плагин. Подробности в логе.",
    "ZI-PLUGIN-UPDATE" to "Обновление не подтверждено. Подробности в логе."
)

internal fun pluginProgressFraction(checked: Int, total: Int): Float? =
    if (total <= 0) null else checked.coerceIn(0, total).toFloat() / total

private val sourceWeights = listOf(1.1f, 5.2f, 1.6f, 1.4f)

private fun scanPlugins(m: DesktopModel, sources: JsonArray) {
    val settings = m.settings.snapshot()
    val target = pluginScanTarget(settings)
    m.publish { m.pluginScanTarget = null; m.pluginsChecked = 0; m.pluginsTotal = 0; m.pluginOperation = "Проверено"; m.pluginRows = emptyList() }
    ServerFiles(settings).use { server ->
        val folder = remotePath(server.base, settings["plugins_server_path"].ifBlank { "oxide/plugins/" })
        val entries = server.ftp.listFiles(folder)
        check(server.ftp.replyCode in 200..299) { "Не удалось прочитать папку плагинов" }
        val files = entries.filter { it.isFile && it.name.endsWith(".cs", true) }
        m.publish { m.pluginsTotal = files.size }
        val completion = java.util.concurrent.ExecutorCompletionService<List<String>>(m.networkExecutor)
        val jobs = mutableListOf<java.util.concurrent.Future<List<String>>>()
        val rows = mutableListOf<List<String>>()
        fun collect(future: java.util.concurrent.Future<List<String>>) {
            rows.add(future.get())
            val snapshot = rows.toList(); val done = rows.size
            m.publish { m.pluginRows = snapshot; m.pluginsChecked = done }
        }
        try {
            for (file in files) {
                check(!Thread.currentThread().isInterrupted)
                val installed = runCatching { pluginInfo(server.read("$folder/${file.name}").decodeToString()) ?: error("Не найдена Info") }
                val source = sources.firstOrNull { ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull?.removeSuffix(".cs").equals(file.name.removeSuffix(".cs"), true) }?.jsonObject
                jobs.add(completion.submit(java.util.concurrent.Callable {
                    val info = installed.getOrNull()
                    if (info == null) {
                        m.pluginLog("${file.name}: ${installed.exceptionOrNull()?.message}")
                        listOf(file.name, "?", "?", "?", "—", "", "Неизвестно")
                    } else {
                        var latest = "—"; var status = "Неизвестно"
                        if (source != null) runCatching {
                            val url = (source["url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            val result = m.readOnlyVersionChecks.check(info, url, m::pluginLog)
                            latest = result.info.version
                            status = pluginVersionStatus(latest, info.version)
                            if (result.cached) status += " (кэш)"
                        }.onFailure { if (it is InterruptedException) throw it; status = "Неизвестно"; m.pluginLog("${file.name}: ${it.message}") }
                        listOf(file.name, info.name, info.author, info.version, latest, "", status)
                    }
                }))
                while (true) collect(completion.poll() ?: break)
            }
            while (rows.size < files.size) collect(completion.take())
            m.publish { m.pluginScanTarget = target }
        } finally { jobs.forEach { if (!it.isDone) it.cancel(true) } }
    }
}

fun pluginVersionStatus(latest: String, installed: String): String = when {
    compareVersions(latest, installed) > 0 -> "Обновление"
    compareVersions(latest, installed) < 0 -> "Сверх последнего"
    else -> "Актуален"
}

private class SiteGate {
    val permit = java.util.concurrent.Semaphore(1)
    var nextRequest = 0L
    var interval = 3000L
}
private val siteGates = java.util.concurrent.ConcurrentHashMap<String, SiteGate>()
fun retryDelayMillis(value: String?, attempt: Int): Long {
    val seconds = value?.toLongOrNull()?.coerceAtLeast(0)?.coerceAtMost(86400)?.times(1000)
    val date = runCatching { java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis() }.getOrNull()
    return maxOf(30000L * (1L shl attempt.coerceIn(0, 3)), seconds ?: date ?: 0L)
}
fun versionDownload(url: String, log: (String) -> Unit = {}): ByteArray {
    val host = java.net.URI(url).host ?: error("Некорректная ссылка")
    val gate = siteGates.computeIfAbsent(host.lowercase()) { SiteGate() }
    gate.permit.acquire()
    try {
        for (attempt in 0..3) {
            while (true) {
                val wait = gate.nextRequest - System.currentTimeMillis()
                if (wait <= 0) break
                Thread.sleep(minOf(wait, 1000L))
            }
            gate.nextRequest = System.currentTimeMillis() + gate.interval
            try { return download(url) }
            catch (error: HttpFailure) {
                if (error.status != 429) throw error
                gate.interval = maxOf(gate.interval, 10000L)
                val delay = retryDelayMillis(error.retryAfter, attempt)
                gate.nextRequest = System.currentTimeMillis() + delay
                if (attempt == 3) throw error
                log("$host: ограничение HTTP 429. Повтор ${attempt + 1}/3 через ${delay / 1000} сек.")
            }
        }
        error("Проверка не завершена")
    } finally { gate.permit.release() }
}
