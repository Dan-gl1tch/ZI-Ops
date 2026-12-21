package ziops

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.*
import java.net.URI
import javax.swing.JFileChooser
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.Toolkit

// AWT provides logical desktop coordinates, including taskbar insets and display scaling.
private data class StartupWindow(val position: WindowPosition, val width: Int, val height: Int)

private fun startupWindow(): StartupWindow = runCatching {
    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    val bounds = screen.bounds
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(screen)
    val availableWidth = (bounds.width - insets.left - insets.right).coerceAtLeast(1)
    val availableHeight = (bounds.height - insets.top - insets.bottom).coerceAtLeast(1)
    val width = (minOf(1280, availableWidth * 92 / 100)).coerceAtLeast(1)
    val height = (minOf(960, availableHeight * 92 / 100)).coerceAtLeast(1)
    val x = bounds.x + insets.left + (availableWidth - width) / 2
    val y = bounds.y + insets.top + (availableHeight - height) / 2
    StartupWindow(WindowPosition(x.dp, y.dp), width, height)
}.getOrElse { StartupWindow(WindowPosition(Alignment.Center), 1100, 760) }

val green = Color(0xFFA6E3A1)
val yellow = Color(0xFFF9E2AF)
val purple = Color(0xFFCBA6F7)
private val labels = listOf("Вайп", "Судная ночь", "RCON", "Плагины", "Настройки", "Поддержать автора", "Консоль сервера")

fun main(args: Array<String>) {
    args.firstOrNull { it.startsWith("--ftp-self-test=") }?.let { judgmentFtpSelfTest(it.substringAfter("=").toInt()); return }
    if (args.contains("--self-test")) { selfTest(); return }
    val uiSelfTest = args.contains("--ui-self-test")
    if (args.contains("--software-render") && System.getProperty("skiko.renderApi") == null) {
        System.setProperty("skiko.renderApi", "DIRECT_SOFTWARE")
    }
    val testSettings = if (uiSelfTest)
        DesktopSettings(Settings(Files.createTempDirectory("zi-ui-test").resolve("config.json")))
    else null
    application {
        val scope = rememberCoroutineScope()
        val m = remember { DesktopModel(testSettings ?: openDesktopSettings()) { action -> scope.launch { action() } } }
        val updates = remember(m) { AppUpdateModel(m.settings) }
        if (!uiSelfTest) AppUpdateEffects(updates, updateChannel = m.settings["app_update_channel"].also { m.revision })
        if (uiSelfTest) LaunchedEffect(m) {
            for (dark in listOf(true, false)) {
                m.dark = dark
                for (index in listOf(0, 1, 2, 6, 3, 5, 4)) {
                    m.tab = index
                    repeat(2) { withFrameNanos {} }
                    delay(100)
                    println("ZI-Ops UI tab $index rendered (dark=$dark)")
                }
            }
            m.tab = 3
            m.pluginScanTarget = pluginScanTarget(m.settings)
            m.pluginRows = listOf("Alpha.cs", "Beta.cs", "Gamma.cs").map {
                listOf(it, it.removeSuffix(".cs"), "QA", "1.0", "2.0", "", "Обновление")
            }
            val progressTest = java.util.concurrent.CountDownLatch(1)
            m.work(Job.SCAN) { progressTest.await() }
            try {
                repeat(3) {
                    for ((done, total) in listOf(4 to 4, 0 to 0, 0 to 4, 2 to 4, 195 to 200, 200 to 200)) {
                        m.pluginsChecked = done
                        m.pluginsTotal = total
                        repeat(2) { withFrameNanos {} }
                        delay(30)
                    }
                }
            } finally { progressTest.countDown() }
            val callbacks = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
            fun flushDummyJob() { while (true) (callbacks.poll() ?: break)() }
            val temp = Files.createTempDirectory("zi-status-qa")
            DesktopModel(DesktopSettings(Settings(temp.resolve("test.json")))) { callbacks.add(it) }.use { fake ->
                check(fake.operationStatus == "Готов")
                var ranSecond = false
                for (job in listOf(Job.SCAN, Job.SELECTED, Job.WIPE, Job.JUDGMENT_START, Job.JUDGMENT_STOP)) {
                    fake.tab = 3
                    fake.work(job) { if (job == Job.JUDGMENT_STOP) error("test") }
                    val future = checkNotNull(fake.task)
                    for (tab in listOf(0, 1, 3)) {
                        fake.tab = tab
                        check(fake.busy && fake.operationStatus == job.title)
                        fake.work(Job.WIPE) { ranSecond = true }
                        check(fake.task === future)
                    }
                    future.get()
                    flushDummyJob()
                    check(!fake.busy && fake.operationStatus == "Готов")
                }
                check(!ranSecond)
            }
            Files.deleteIfExists(temp)
            println("ZI-Ops named operations and shared lock passed")
            println("ZI-Ops UI repeat plugin progress passed")
            println("ZI-Ops UI self-test passed")
            Files.deleteIfExists(m.settings.file.parent)
            exitApplication()
        }
        LaunchedEffect(m, m.pendingMap) {
            val pending = m.pendingMap ?: return@LaunchedEffect
            var interval = 30_000L
            while (true) {
                delay(interval)
                if (System.nanoTime() - pending.startedAt >= 30L * 60 * 1_000_000_000) {
                    m.pendingMap = null
                    m.showMapResult(pending.spec, "Автопроверка остановлена через 30 минут. Статус можно проверить кнопкой RustMaps.")
                    break
                }
                val apiKey = m.settings["api_key"].trim()
                val status = try {
                    runInterruptible(Dispatchers.IO) { m.rustMaps.check(pending.spec, apiKey, automatic = true) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (m.pendingMap != pending) return@LaunchedEffect
                    val code = (error as? HttpFailure)?.status
                    if (code == 429 || code == null && error is java.io.IOException || code != null && code >= 500) {
                        interval = if (code == 429) 60_000L else 30_000L
                        m.showMapResult(pending.spec, rustMapErrorMessage(error) + " Повторим проверку позже.")
                        continue
                    }
                    m.pendingMap = null
                    m.showMapResult(pending.spec, rustMapErrorMessage(error) + " Фоновая проверка остановлена.")
                    break
                }
                if (m.pendingMap != pending) return@LaunchedEffect
                interval = 30_000L
                m.showMapResult(pending.spec, status.message)
                if (!status.pending) {
                    m.pendingMap = null
                    break
                }
            }
        }
        DisposableEffect(Unit) { onDispose { m.close() } }
        val initialWindow = remember { startupWindow() }
        Window(onCloseRequest = { if (m.saveBeforeExit()) { m.close(); exitApplication() } }, title = if (APP_RELEASE_CHANNEL == "dev") "ZI-Ops Dev" else "ZI-Ops", icon = painterResource("zi-ops.png"), state = rememberWindowState(position = initialWindow.position, width = initialWindow.width.dp, height = initialWindow.height.dp)) {
            MaterialTheme(colorScheme = if (m.dark) OriginalDark else OriginalLight, typography = OriginalTypography) {
                if (!uiSelfTest) AppWhatsNew(updates)
                if (m.ftpResult != null) FtpResultWindow(m)
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.padding(horizontal = 29.dp)) {
                        Box(Modifier.fillMaxWidth().height(72.dp)) {
                            Row(Modifier.align(Alignment.CenterStart).padding(end = if (m.tab == 0) 98.dp else 0.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                (listOf(0, 1, 2, 6, 3, 5, 4) + if (updates.release != null) listOf(7) else emptyList()).forEach { index ->
                                    val title = if (index == 7) "Обновление" else labels[index]
                                    val buildIsDev = APP_RELEASE_CHANNEL == "dev"

                                    Box(Modifier.width(listOf(77, 118, 80, 100, 114, 161, 147, 147)[index].dp).height(44.dp).border(if (m.tab == index) 2.dp else 1.dp,
                                        if (m.tab == index) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline, RoundedCornerShape(3.dp))
                                        .background(if (m.tab == index) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surfaceVariant)
                                        .clickable { m.tab = index }, contentAlignment = Alignment.Center) {
                                        val foreground = if (m.tab == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                            if (index != 7) UiGlyph(TabGlyphs[index], Modifier.size(15.dp), if (m.dark) Color.White else Color.Black)
                                            Text(title, style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp),
                                                color = if (buildIsDev && index == m.tab) MaterialTheme.colorScheme.tertiary else foreground)
                                        }
                                    }
                                }
                            }
                            if (m.tab == 0) Box(Modifier.align(Alignment.CenterEnd).offset(x = 5.dp).width(89.dp).height(32.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant).clickable { m.notice = true }, contentAlignment = Alignment.Center) {
                                Text("⚠ Важное", Modifier.monochrome(MaterialTheme.colorScheme.onSurface), style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp))
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (m.tab) { 0 -> WipeView(m); 1 -> JudgmentView(m); 2 -> RconView(m); 3 -> PluginsView(m); 4 -> SettingsView(m); 5 -> SupportView(); 6 -> ServerConsoleView(m); 7 -> AppUpdateView(updates, { m.busy }, { m.tab = 0 }, { m.saveBeforeExit() }, { exitApplication() }) }
                            if (m.notice) NoticeView { m.notice = false }
                        }
                        Box(Modifier.fillMaxWidth().height(55.dp), contentAlignment = Alignment.BottomCenter) {
                            Text("Версия $APP_VERSION  •  Автор: danilmine_D47", Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (m.recoveryWarning) AlertDialog(
                        onDismissRequest = { m.recoveryWarning = false },
                        title = { Text("Не удалось прочитать настройки") },
                        text = { Text("Исходный конфиг не изменён. Текущие настройки будут сохраняться в ${m.settings.file}.") },
                        confirmButton = { Button(onClick = { m.recoveryWarning = false }) { Text("OK") } }
                    )
                    m.confirm?.let { pending -> AlertDialog(onDismissRequest = { m.confirm = null }, title = { Text("Проверка действий") },
                        text = { Text(pending.description, Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState())) },
                        confirmButton = { Button(onClick = { m.confirm = null; m.work(pending.job, pending.run) }) { Text("Выполнить") } },
                        dismissButton = { Button(onClick = { m.confirm = null }) { Text("Отмена") } }) }
                }
            }
        }
    }
}

internal enum class Job(val title: String, val pluginProgress: Boolean = false) {
    SCAN("Проверка плагинов", true),
    ROLLBACK("Откат плагина"),
    UPDATE("Обновление плагинов", true),
    SELECTED("Обновление выбранных плагинов", true),
    WIPE("Вайп"),
    JUDGMENT_START("Включение Судной ночи"),
    JUDGMENT_STOP("Выключение Судной ночи"),
    MAP("Запрос RustMaps"),
    MAP_CHECK("Проверка карты RustMaps"),
    FTP("Проверка FTP"),
    RCON_CONNECT("Подключение RCON"),
    RCON_COMMAND("Команда RCON"),
    RESTART("Настройка и перезапуск сервера"),
    STOP("Остановка сервера"),
    OTHER("Другая операция")
}
internal data class PendingWork(val job: Job, val description: String, val run: () -> Unit)

class DesktopModel(startup: DesktopSettings, private val ui: (() -> Unit) -> Unit) : AutoCloseable {
    val settings = startup.settings
    var recoveryWarning by mutableStateOf(startup.recovery)
    init {
        for ((key, value) in mapOf("ftp_port" to "21", "ftp_base" to "/", "rcon_port" to "28016", "wipe_worldsize" to "4250",
            "wipe_restart_sec" to "60", "wipe_restart_msg" to "Вайп сервера! Рестарт через 60 секунд...", "plugins_server_path" to "oxide/plugins/")) {
            if (settings[key].isBlank()) settings.set(key, value)
        }
        if (settings["wipe_seed"].isBlank()) settings.set("wipe_seed", kotlin.random.Random.nextInt(1, Int.MAX_VALUE).toString())
        if (settings["wipe_random_seed"].isBlank()) settings.set("wipe_random_seed", true)
        if (settings["rcon_random_seed"].isBlank()) settings.set("rcon_random_seed", true)
    }
    var tab by mutableIntStateOf(0)
    var revision by mutableIntStateOf(0)
    var dark by mutableStateOf(settings["theme"] != "light")
    internal var activeJob by mutableStateOf<Job?>(null)
        private set
    val busy: Boolean get() = activeJob != null
    val operationStatus: String get() = activeJob?.title ?: "Готов"
    var notice by mutableStateOf(false)
    internal var confirm by mutableStateOf<PendingWork?>(null)
    val logs = List(7) { mutableStateListOf<String>() }
    val availableCpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val backgroundWorkers = ((availableCpus + 2) / 3).coerceIn(1, 4)
    internal val readOnlyVersionChecks = ReadOnlyVersionChecks({ url, log -> versionDownload(url, log) })
    val networkExecutor = Executors.newFixedThreadPool(backgroundWorkers)
    val executor = Executors.newSingleThreadExecutor()
    var task: Future<*>? = null
    var connected by mutableStateOf(false)
    var query by mutableStateOf<Map<String, String>>(emptyMap())
    var queryStatus by mutableStateOf("Нет данных")
    internal var pluginScanTarget by mutableStateOf<List<String>?>(null)
    var pluginRows by mutableStateOf<List<List<String>>>(emptyList())
    var pluginsChecked by mutableIntStateOf(0)
    var pluginsTotal by mutableIntStateOf(0)
    var pluginOperation by mutableStateOf("Проверено")
    internal val rustMaps = RustMapWorkflow(::rustMapsStatusCode)
    internal var pendingMap by mutableStateOf<PendingRustMap?>(null)
    internal var mapResult by mutableStateOf("")
        private set
    internal fun showMapResult(spec: RustMapSpec, message: String, forceLog: Boolean = false) {
        val value = "RustMaps (${spec.seed}, ${spec.size} м): $message"
        if (forceLog || mapResult != value) append(0, value)
        mapResult = value
    }
    var ftpResult by mutableStateOf<String?>(null)
    val rcon = Rcon({ text -> ui { append(2, text) } }, { text -> ui { append(6, text) } }, { value -> ui { connected = value } })
    fun append(index: Int, message: String) { logs[index].add(message); while (logs[index].size > 1000) logs[index].removeAt(0) }
    fun work(block: () -> Unit) = work(Job.OTHER, block)
    internal fun work(job: Job, block: () -> Unit) {
        if (busy) return
        activeJob = job
        val index = tab
        task = executor.submit {
            try { block(); if (index != 2 && index != 6 && job != Job.MAP) ui { append(index, "Операция завершена") } }
            catch (error: Exception) { ui { append(index, "Ошибка: ${error.cause?.message ?: error.message}") } }
            finally { ui { activeJob = null; connected = rcon.connected } }
        }
    }
    fun publish(action: () -> Unit) = ui(action)
    fun log(message: String) { val index = tab; ui { append(index, message) } }
    fun pluginLog(message: String) { ui { append(3, message) } }
    fun save() { runCatching { settings.save() }.onSuccess { append(tab, "Настройки сохранены") }.onFailure { append(tab, "Ошибка сохранения: ${it.message}") } }
    fun saveQuietly() { runCatching { settings.save() }.onFailure { append(tab, "Ошибка сохранения размера лога: ${it.message}") } }
    fun saveBeforeExit(): Boolean = runCatching { settings.save() }.fold({ true }, {
        javax.swing.JOptionPane.showMessageDialog(null, "Не удалось сохранить настройки приложения: ${it.message}", "ZI-Ops", javax.swing.JOptionPane.ERROR_MESSAGE)
        false
    })
    fun send(command: String) = work(Job.RCON_COMMAND) { for (item in splitCommands(command)) { check(!Thread.currentThread().isInterrupted); ui { append(2, "> $item") }; rcon.send(item) } }
    internal fun preview(job: Job, action: () -> Pair<String, () -> Unit>) {
        if (busy) return
        runCatching(action).onSuccess { confirm = PendingWork(job, it.first, it.second) }
            .onFailure { append(tab, "Ошибка: ${it.message}") }
    }
    override fun close() { task?.cancel(true); rcon.close(); executor.shutdownNow(); networkExecutor.shutdownNow() }
}

fun choose(save: Boolean = false): Path? {
    val dialog = JFileChooser()
    val result = if (save) dialog.showSaveDialog(null) else dialog.showOpenDialog(null)
    return if (result == JFileChooser.APPROVE_OPTION) dialog.selectedFile.toPath() else null
}
fun open(url: String) { Desktop.getDesktop().browse(URI(url)) }

@Composable fun Input(m: DesktopModel, key: String, modifier: Modifier = Modifier, secret: Boolean = false) {
    var text by remember(key, m.revision) { mutableStateOf(m.settings[key]) }
    SmallInput(text, { text = it; m.settings.set(key, it) }, modifier.height(27.dp), secret)
}
@Composable fun Check(m: DesktopModel, key: String, label: String, modifier: Modifier = Modifier) {
    var checked by remember(key, m.revision) { mutableStateOf(m.settings.flag(key)) }
    SmallCheck(checked, label, { checked = it; m.settings.set(key, it) }, modifier)
}
@Composable fun LogPanel(m: DesktopModel, index: Int, modifier: Modifier = Modifier, title: String = "Лог") {
    val scroll = rememberScrollState()
    val horizontal = rememberScrollState()
    LaunchedEffect(m.logs[index].size) { scroll.scrollTo(scroll.maxValue) }
    Section(title, modifier) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            SelectionContainer { Text(m.logs[index].joinToString("\n"), Modifier.fillMaxSize().padding(end = 12.dp, bottom = 12.dp).verticalScroll(scroll).horizontalScroll(horizontal),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), softWrap = false) }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(bottom = 12.dp))
            HorizontalScrollbar(rememberScrollbarAdapter(horizontal), Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(end = 12.dp))
        }
    }
}
@Composable fun Status(m: DesktopModel, modifier: Modifier = Modifier, barWidth: Dp = 140.dp) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(m.operationStatus, style = MaterialTheme.typography.bodySmall)
        Box(Modifier.width(barWidth).height(18.dp).border(1.dp, MaterialTheme.colorScheme.outline).background(MaterialTheme.colorScheme.surfaceVariant)) {
            val progress = if (m.activeJob?.pluginProgress == true) pluginProgressFraction(m.pluginsChecked, m.pluginsTotal) else null
            if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxSize())
            else if (m.busy) LinearProgressIndicator(Modifier.fillMaxSize())
        }
    }
}
@Composable fun ScrollColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val state = rememberScrollState()
    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(end = 14.dp).verticalScroll(state), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
        VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}
