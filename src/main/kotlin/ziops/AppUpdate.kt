package ziops

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

private const val UPDATE_REPO = "Dan-gl1tch/ZI-Ops"
private const val INSTALL_ASSET = "ZI-Ops.exe"
private const val MAX_ASSET = 300L * 1024 * 1024
private const val MAX_MANIFEST = 320 * 1024
private const val SIGNATURE_SIZE = 384
private val TRAILER_MAGIC = "ZIOPSUPDATEv1END".encodeToByteArray()
private const val TRAILER_FOOTER_SIZE = 20

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true
private fun updateVersion(text: String): List<Int>? {
    val raw = text.split('.')
    if (raw.size != 4 || raw.any { !it.matches(Regex("0|[1-9][0-9]{0,5}")) }) return null
    return raw.map { it.toInt() }
}
private fun compareUpdateVersions(first: List<Int>, second: List<Int>): Int =
    first.indices.firstOrNull { first[it] != second[it] }?.let { first[it].compareTo(second[it]) } ?: 0

internal data class AppRelease(
    val version: String, val tag: String, val channel: String, val asset: URI?, val bytes: Long
)
private data class VerifiedAppManifest(val sha: String, val notes: String)
private data class VerifiedAppArtifact(val wholeSha: String, val notes: String)

private fun parseAppRelease(obj: JsonObject, current: List<Int>, beta: Boolean): AppRelease? {
    if (obj.flag("draft")) return null
    val tag = obj.string("tag_name")
    val (channel, number) = when {
        tag.startsWith("dev-ver-") && beta -> "beta" to tag.removePrefix("dev-ver-")
        tag.startsWith("ver-") && !obj.flag("prerelease") -> "stable" to tag.removePrefix("ver-")
        else -> return null
    }
    val version = number.replace('_', '.')
    val parsed = updateVersion(version) ?: return null
    if (number != parsed.joinToString("_") || compareUpdateVersions(parsed, current) <= 0) return null
    val assets = (obj["assets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    fun find(name: String): Pair<URI?, Long> {
        val asset = assets.singleOrNull { it.string("name") == name && it.string("state") == "uploaded" } ?: return null to 0
        val uri = runCatching { URI.create(asset.string("browser_download_url")) }.getOrNull()
            ?.takeIf {
                officialAsset(it, initial = true) && it.query == null && it.fragment == null &&
                    it.rawPath.equals("/$UPDATE_REPO/releases/download/$tag/$name", false)
            }
        val size = asset.string("size").toLongOrNull() ?: 0L
        return uri to size
    }
    val (exe, size) = find(INSTALL_ASSET)
    return AppRelease(version, tag, channel, exe, size)
}

internal fun selectAppRelease(raw: String, current: String, beta: Boolean): AppRelease? {
    val entries = json.parseToJsonElement(raw) as? JsonArray ?: return null
    val currentParts = updateVersion(current) ?: return null
    return entries.filterIsInstance<JsonObject>().mapNotNull { parseAppRelease(it, currentParts, beta) }
        .maxWithOrNull(Comparator { a, b ->
            compareUpdateVersions(checkNotNull(updateVersion(a.version)), checkNotNull(updateVersion(b.version)))
                .takeIf { it != 0 } ?: (a.channel == "stable").compareTo(b.channel == "stable")
        })
}

private fun officialAsset(uri: URI, initial: Boolean): Boolean {
    if (!uri.scheme.equals("https", true) || uri.port !in setOf(-1, 443) || uri.userInfo != null) return false
    val githubSource = uri.host.equals("github.com", true) &&
        uri.path.orEmpty().startsWith("/$UPDATE_REPO/releases/download/", ignoreCase = true)
    return githubSource || !initial && uri.host?.lowercase() in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
}
private fun openUpdateConnection(uri: URI): HttpURLConnection =
    (uri.toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 12_000
        readTimeout = 20_000
        setRequestProperty("User-Agent", "ZI-Ops/$APP_VERSION")
    }
private fun discoverAppRelease(beta: Boolean): AppRelease? {
    // Listing, rather than /latest, is necessary because GitHub excludes pre-releases from /latest.
    val connection = openUpdateConnection(URI.create("https://api.github.com/repos/$UPDATE_REPO/releases?per_page=100"))
    try {
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        val response = connection.responseCode
        if (response == 404) return null
        if (response != 200) throw IOException("GitHub: HTTP $response")
        val limit = 8 * 1024 * 1024
        val bytes = connection.inputStream.use { it.readNBytes(limit + 1) }
        check(bytes.size <= limit) { "Слишком большой ответ GitHub." }
        return selectAppRelease(bytes.decodeToString(), APP_VERSION, beta)
    } finally { connection.disconnect() }
}

private fun downloadConnection(first: URI): HttpURLConnection {
    var current = first
    repeat(5) { attempt ->
        check(officialAsset(current, initial = attempt == 0)) { "Недоверенный адрес скачивания." }
        val connection = openUpdateConnection(current)
        try {
            val status = connection.responseCode
            if (status == 200) return connection
            if (status !in setOf(301, 302, 303, 307, 308)) throw IOException("Скачивание: HTTP $status")
            current = current.resolve(checkNotNull(connection.getHeaderField("Location")) { "Нет адреса перенаправления." })
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        }
        connection.disconnect()
    }
    error("Слишком много перенаправлений.")
}
private val trustedReleaseKey: java.security.PublicKey? by lazy {
    runCatching {
        val der = checkNotNull(AppUpdateModel::class.java.getResourceAsStream("/app-update-public-key.txt"))
            .use { Base64.getDecoder().decode(it.readNBytes(4097).decodeToString().trim()) }
        val key = java.security.KeyFactory.getInstance("RSA").generatePublic(java.security.spec.X509EncodedKeySpec(der))
        check((key as java.security.interfaces.RSAPublicKey).modulus.bitLength() == 3072) { "Incorrect update key size" }
        key
    }.getOrNull()
}

private fun verifyReleaseManifest(release: AppRelease, originalSize: Long, bytes: ByteArray, signature: ByteArray,
                                  key: java.security.PublicKey): VerifiedAppManifest {
    check(bytes.size in 1..MAX_MANIFEST && signature.size == SIGNATURE_SIZE) { "Неверный формат манифеста или подписи." }
    val verifier = java.security.Signature.getInstance("SHA256withRSA")
    verifier.initVerify(key)
    verifier.update(bytes)
    check(verifier.verify(signature)) { "Подпись манифеста обновления не подтверждена." }
    val manifest = json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        ?: error("Неверный формат подписанного манифеста.")
    val size = (manifest["size"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    val hash = manifest.string("sha256")
    check(manifest.string("tag") == release.tag &&
        manifest.string("channel") == release.channel &&
        manifest.string("version") == release.version &&
        manifest.string("asset") == INSTALL_ASSET &&
        size != null && size == originalSize && size in 1..MAX_ASSET &&
        hash.matches(Regex("[0-9a-f]{64}"))) { "Подписанный манифест не соответствует выбранному релизу." }
    return VerifiedAppManifest(hash, manifest.string("notes").take(50_000))
}
// Hash exactly the verified prefix and the exact trailer bytes already read and authenticated.
// Pass this whole-file digest to the installer so a later modification cannot change what runs.
private fun verifyEmbeddedUpdate(release: AppRelease, file: Path, key: java.security.PublicKey): VerifiedAppArtifact {
    return java.io.RandomAccessFile(file.toFile(), "r").use { input ->
        val total = input.length()
        check(total == release.bytes && total in (TRAILER_FOOTER_SIZE + SIGNATURE_SIZE + 2).toLong()..MAX_ASSET) {
            "Размер EXE не совпал с GitHub или отсутствует встроенная подпись."
        }
        val footer = ByteArray(TRAILER_FOOTER_SIZE)
        input.seek(total - footer.size)
        input.readFully(footer)
        check(footer.copyOfRange(4, footer.size).contentEquals(TRAILER_MAGIC)) {
            "Встроенная подпись обновления не найдена."
        }
        val manifestLength = java.nio.ByteBuffer.wrap(footer).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        check(manifestLength in 1..MAX_MANIFEST) { "Неверная длина манифеста обновления." }
        val originalSize = total - footer.size - SIGNATURE_SIZE - manifestLength
        check(originalSize > 0) { "В обновлении отсутствует содержимое EXE." }
        val manifestBytes = ByteArray(manifestLength)
        val signatureBytes = ByteArray(SIGNATURE_SIZE)
        input.seek(originalSize)
        input.readFully(manifestBytes)
        input.readFully(signatureBytes)
        val signed = verifyReleaseManifest(release, originalSize, manifestBytes, signatureBytes, key)
        val prefix = MessageDigest.getInstance("SHA-256")
        val whole = MessageDigest.getInstance("SHA-256")
        input.seek(0)
        var remaining = originalSize
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val n = minOf(buffer.size.toLong(), remaining).toInt()
            input.readFully(buffer, 0, n)
            prefix.update(buffer, 0, n)
            whole.update(buffer, 0, n)
            remaining -= n
        }
        val prefixHex = prefix.digest().joinToString("") { "%02x".format(it) }
        check(MessageDigest.isEqual(signed.sha.encodeToByteArray(), prefixHex.encodeToByteArray())) {
            "Контрольная сумма EXE не совпала с подписанным манифестом."
        }
        whole.update(manifestBytes)
        whole.update(signatureBytes)
        whole.update(footer)
        VerifiedAppArtifact(whole.digest().joinToString("") { "%02x".format(it) }, signed.notes)
    }
}

// Read-only entry point for a local packaging smoke test; no network, settings, or installer.
internal fun verifyPackagedUpdate(file: Path, tag: String, channel: String, version: String): String {
    val parsed = checkNotNull(updateVersion(version)) { "Invalid packaged version." }
    val stem = when (channel) {
        "stable" -> "ver-"
        "beta" -> "dev-ver-"
        else -> error("Invalid packaged channel.")
    }
    check(tag == stem + parsed.joinToString("_")) { "Package version, tag, and channel disagree." }
    val selected = AppRelease(version, tag, channel, null, Files.size(file))
    return verifyEmbeddedUpdate(selected, file, checkNotNull(trustedReleaseKey) { "No embedded update trust key." }).wholeSha
}

private val powershell: Path
    get() = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
private val portableTarget: Path?
    get() = runCatching {
        Path.of(System.getenv("ZIOPS_PORTABLE_PATH") ?: return null).toAbsolutePath().normalize().takeIf {
            it.fileName.toString().endsWith(".exe", true) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS)
        }
    }.getOrNull()
private fun appUpdateProcess(name: String, args: Map<String, String>): ProcessBuilder {
    val script = checkNotNull(AppUpdateModel::class.java.getResourceAsStream("/$name")) { "Нет компонента установки." }
        .use { it.readAllBytes().decodeToString() }
    val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_16LE))
    return ProcessBuilder(powershell.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", encoded)
        .apply { environment().putAll(args) }
}
private fun updateMarker(settings: Settings): Path = settings.file.toAbsolutePath().normalize().resolveSibling("app-update-pending.json")
private const val UPDATE_STAGE = ".ZI-Ops-Update"
private val legacyUpdateStage = Regex("""\.ziops-update-[0-9]+""")
private fun validUpdateStage(name: String) = name == UPDATE_STAGE || legacyUpdateStage.matches(name)

// No directory scan beyond the one stage from this successful update, and no recursive removal.
private fun cleanSuccessfulUpdateStage(target: Path, name: String): Boolean = runCatching {
    if (!validUpdateStage(name)) return false
    val parent = target.parent.toRealPath()
    val stage = parent.resolve(name)
    if (Files.notExists(stage, LinkOption.NOFOLLOW_LINKS)) return true
    if (!Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS) || stage.toRealPath() != stage) return false
    val allowed = setOf("what-new.json", "install.log")
    val children = Files.newDirectoryStream(stage).use { it.toList() }
    if (children.any { it.fileName.toString() !in allowed || !Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }) return false
    val log = stage.resolve("install.log")
    if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS) || Files.size(log) > 65536 ||
        !Files.readAllBytes(log).decodeToString().lineSequence().any { it.trim() == "New version started." }) return false
    Files.deleteIfExists(log)
    Files.deleteIfExists(stage.resolve("what-new.json"))
    Files.deleteIfExists(stage)
    true
}.getOrDefault(false)

private data class DownloadedUpdate(val executable: Path, val directory: Path)
private fun mb(n: Long) = String.format(Locale.forLanguageTag("ru-RU"), "%.1f МБ", n.coerceAtLeast(0) / 1_000_000.0)
internal data class UpdateTransfer(val read: Long, val total: Long, val perSecond: Long)
private fun downloadAppRelease(release: AppRelease, target: Path, progress: (UpdateTransfer) -> Unit): DownloadedUpdate {
    check(release.bytes in 1..MAX_ASSET)
    val stage = target.parent.toRealPath().resolve(UPDATE_STAGE)
    val dir = try { Files.createDirectory(stage) }
    catch (e: java.nio.file.FileAlreadyExistsException) {
        throw IOException("\u041f\u0430\u043f\u043a\u0430 .ZI-Ops-Update \u0443\u0436\u0435 \u0437\u0430\u043d\u044f\u0442\u0430 \u043f\u0440\u0435\u0434\u044b\u0434\u0443\u0449\u0438\u043c \u043e\u0431\u043d\u043e\u0432\u043b\u0435\u043d\u0438\u0435\u043c. \u0424\u0430\u0439\u043b\u044b \u043d\u0435 \u0438\u0437\u043c\u0435\u043d\u0435\u043d\u044b.", e)
    }
    val output = dir.resolve("replacement.exe")
    try {
        val connection = downloadConnection(checkNotNull(release.asset))
        try {
            val reportedLength = connection.contentLengthLong
            check(reportedLength == -1L || reportedLength == release.bytes) { "Размер файла не совпал с GitHub." }
            connection.inputStream.use { input -> Files.newOutputStream(output).use { out ->
                val buffer = ByteArray(64 * 1024)
                var read = 0L
                val start = System.nanoTime()
                var last = start
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    read += n
                    check(read <= release.bytes) { "Скачано больше данных, чем заявлено." }
                    out.write(buffer, 0, n)
                    val now = System.nanoTime()
                    if (now - last >= 250_000_000 || read == release.bytes) {
                        progress(UpdateTransfer(read, release.bytes, (read * 1e9 / (now - start).coerceAtLeast(1)).toLong()))
                        last = now
                    }
                }
                check(read == release.bytes) { "Загрузка прервалась." }
            } }
        } finally { connection.disconnect() }
        return DownloadedUpdate(output, dir)
    } catch (error: Exception) {
        runCatching { Files.deleteIfExists(output); Files.deleteIfExists(dir) }
        throw error
    }
}
internal data class AppWhatsNewState(val old: String, val current: String, val notes: String, val stage: String?)
internal class AppUpdateModel(private val settings: Settings) {
    private var applicationScope: CoroutineScope? = null
    fun bindScope(value: CoroutineScope) { applicationScope = value }
    fun startInstall(otherBusy: () -> Boolean, saveBefore: () -> Boolean, exit: () -> Unit) {
        applicationScope?.launch { install(otherBusy, saveBefore, exit) }
    }
    var release by mutableStateOf<AppRelease?>(null)
        private set
    var whatsNew by mutableStateOf<AppWhatsNewState?>(null)
        private set
    var progress by mutableStateOf<UpdateTransfer?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    val log = mutableStateListOf<String>()
    private var later = false
    private var finishingWhatsNew = false
    val blocker: String?
        get() = when {
            trustedReleaseKey == null -> "В этой сборке нет доверенного ключа обновлений."
            release?.channel == "beta" && settings["app_update_channel"] != "beta" -> "Для этого релиза нужен канал «Бета»."
            portableTarget == null || System.getenv("ZIOPS_PORTABLE_PID")?.toLongOrNull() == null -> "Нужен запуск из исходного переносного EXE."
            release?.asset == null || (release?.bytes ?: 0L) !in 1..MAX_ASSET -> "В релизе нет переносного ZI-Ops.exe."
            else -> null
        }
    suspend fun refresh() {
        if (later || busy) return
        val selected = settings["app_update_channel"]
        if (selected != "beta" && release?.channel == "beta") release = null
        val candidate = try { runInterruptible(Dispatchers.IO) { discoverAppRelease(selected == "beta") } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return }
        if (!later && !busy && selected == settings["app_update_channel"]) {
            val skip = settings["app_update_skip"]
            release = candidate?.takeUnless { it.tag == skip || it.version == skip }
        }
    }
    fun later() { later = true; release = null }
    fun skip() {
        val tag = release?.tag ?: return
        settings.set("app_update_skip", tag)
        try { settings.save() }
        catch (_: Exception) { log += "Не удалось сохранить выбор."; return }
        release = null
    }
    fun loadWhatsNew() {
        val marker = updateMarker(settings)
        val state = runCatching {
            if (!Files.isRegularFile(marker) || Files.size(marker) > 400_000) return
            val obj = json.parseToJsonElement(Files.readString(marker)) as JsonObject
            if (obj.string("current") != APP_VERSION) return
            val stage = obj.string("stage").takeIf { validUpdateStage(it) } ?: startupStage(portableTarget)?.fileName?.toString()
            AppWhatsNewState(obj.string("old"), APP_VERSION, obj.string("notes"), stage)
        }.getOrNull() ?: return
        whatsNew = state
    }
    private fun startupStage(target: Path?): Path? {
        target ?: return null
        val ack = System.getenv("ZIOPS_UPDATE_ACK") ?: return null
        if (System.getenv("ZIOPS_UPDATE_VERSION") != APP_VERSION) return null
        return runCatching {
            val path = Path.of(ack).toAbsolutePath().normalize()
            val parent = target.parent.toRealPath()
            val stage = path.parent
            check(path.fileName.toString() == "ready" && stage.parent == parent)
            check(validUpdateStage(stage.fileName.toString()) &&
                Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS) && stage.toRealPath() == stage)
            stage
        }.getOrNull()
    }
    fun acknowledgeStartup() {
        val stage = startupStage(portableTarget) ?: return
        runCatching { Files.createFile(stage.resolve("ready")) }
    }
    fun continueAfterUpdate() {
        val state = whatsNew ?: return
        if (finishingWhatsNew) return
        val scope = applicationScope ?: return
        finishingWhatsNew = true
        scope.launch {
            try {
                val target = portableTarget
                val stage = state.stage
                if (target != null && stage != null) {
                    // The installer can still have install.log open just after the app starts.
                    for (attempt in 0 until 25) {
                        if (runInterruptible(Dispatchers.IO) { cleanSuccessfulUpdateStage(target, stage) }) break
                        delay(100)
                    }
                }
                runInterruptible(Dispatchers.IO) { runCatching { Files.deleteIfExists(updateMarker(settings)) } }
                whatsNew = null
            } finally { finishingWhatsNew = false }
        }
    }
    suspend fun install(otherBusy: () -> Boolean, saveBefore: () -> Boolean, exit: () -> Unit) {
        val chosen = release ?: return
        if (otherBusy() || busy || blocker != null) return
        val target = portableTarget ?: return
        val pid = System.getenv("ZIOPS_PORTABLE_PID")?.toLongOrNull() ?: return
        val key = trustedReleaseKey ?: return
        var fetched: DownloadedUpdate? = null
        var handedOff = false
        busy = true
        progress = UpdateTransfer(0, chosen.bytes, 0)
        log.clear()
        log += "Скачиваю ZI-Ops.exe."
        try {
            coroutineScope {
                fetched = runInterruptible(Dispatchers.IO) {
                    downloadAppRelease(chosen, target) { transfer -> launch { progress = transfer } }
                }
            }
            val file = checkNotNull(fetched)
            log += "Проверяю встроенную подпись и файл."
            val artifact = runInterruptible(Dispatchers.IO) { verifyEmbeddedUpdate(chosen, file.executable, key) }
            val env = mapOf("ZI_UP_FILE" to file.executable.toString(),
                "ZI_UP_SHA" to artifact.wholeSha, "ZI_UP_VERSION" to chosen.version)
            runInterruptible(Dispatchers.IO) {
                val process = appUpdateProcess("app-update-verify.ps1", env)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                try {
                    check(process.waitFor(45, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0) {
                        "Контрольная сумма, название или версия файла не подтверждены."
                    }
                } finally { if (process.isAlive) process.destroyForcibly() }
            }
            check(!otherBusy()) { "Другая операция ещё активна. Рабочий EXE не заменён." }
            check(chosen.channel != "beta" || settings["app_update_channel"] == "beta") {
                "Канал изменён. Бета-версия не установлена."
            }
            check(saveBefore()) { "Сохранение настроек отменено." }
            log += "Готовлю замену EXE и перезапуск."
            val details = buildJsonObject { put("old", APP_VERSION); put("current", chosen.version); put("notes", artifact.notes); put("stage", file.directory.fileName.toString()) }
            val stageMarker = file.directory.resolve("what-new.json")
            Files.writeString(stageMarker, details.toString())
            val handoff = appUpdateProcess("app-update-install.ps1", env + mapOf(
                "ZI_UP_TARGET" to target.toString(), "ZI_UP_PID" to pid.toString(), "ZI_UP_OLD_VERSION" to APP_VERSION,
                "ZI_UP_MARKER" to updateMarker(settings).toString()))
                .redirectErrorStream(true).redirectOutput(file.directory.resolve("install.log").toFile()).start()
            check(handoff.isAlive) { "Не удалось запустить помощник обновления." }
            handedOff = true
            exit()
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { log += "Обновление не установлено: ${error.message ?: "ошибка"}" }
        finally {
            if (!handedOff) {
                fetched?.let { runCatching {
                    Files.deleteIfExists(it.executable)
                    Files.deleteIfExists(it.directory.resolve("what-new.json"))
                    Files.deleteIfExists(it.directory.resolve("install.log"))
                    Files.deleteIfExists(it.directory)
                } }
                busy = false
            }
        }
    }
}

@Composable internal fun AppUpdateEffects(model: AppUpdateModel, updateChannel: String = "") {
    val scope = rememberCoroutineScope()
    SideEffect { model.bindScope(scope) }
    LaunchedEffect(model) {
        model.loadWhatsNew()
        delay(700)
        model.acknowledgeStartup()
    }
    LaunchedEffect(model, updateChannel) {
        while (true) { model.refresh(); delay(6 * 60 * 60 * 1000L) }
    }
}

@Composable
private fun UpdateAction(label: String, enabled: Boolean, primary: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    androidx.compose.material3.Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.widthIn(min = 112.dp).heightIn(min = 40.dp),
        shape = RoundedCornerShape(6.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) colors.primary else lerp(colors.surface, colors.primary, .16f),
            contentColor = if (primary) colors.onPrimary else colors.primary
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 7.dp)
    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun AppUpdateView(model: AppUpdateModel, otherBusy: () -> Boolean, goBack: () -> Unit,
                                      saveBefore: () -> Boolean, exit: () -> Unit) {
    val item = model.release
    if (item == null) { LaunchedEffect(Unit) { goBack() }; return }
    val colors = MaterialTheme.colorScheme
    val blocker = model.blocker
    val busyElsewhere = otherBusy()
    val kind = if (item.channel == "beta") "Тестовая сборка Dev" else "Стабильная сборка"
    val summary = if (item.bytes > 0) "$kind  •  ${mb(item.bytes)}" else kind
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Surface(
            modifier = Modifier.widthIn(max = 570.dp).fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline.copy(alpha = .55f))
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("Доступно обновление", style = MaterialTheme.typography.titleLarge)
                    Text("$APP_VERSION → ${item.version}", style = MaterialTheme.typography.headlineSmall)
                    Text(summary, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    UpdateAction("Обновить", blocker == null && !busyElsewhere && !model.busy, primary = true) {
                        model.startInstall(otherBusy, saveBefore, exit)
                    }
                    UpdateAction("Напомнить позже", !model.busy) { model.later(); goBack() }
                    UpdateAction("Пропустить", !model.busy) { model.skip(); if (model.release == null) goBack() }
                }
                if (blocker != null) Text(blocker, color = warningColor())
                else if (busyElsewhere) Text("Установка недоступна, пока выполняется операция.", color = warningColor())
                model.progress?.let { transfer ->
                    val fraction = (transfer.read.toDouble() / transfer.total.coerceAtLeast(1)).coerceIn(0.0, 1.0).toFloat()
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                        Text("${mb(transfer.read)} из ${mb(transfer.total)} · осталось ${mb(transfer.total - transfer.read)} · ${mb(transfer.perSecond)}/с",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (model.log.isNotEmpty()) {
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().heightIn(max = 155.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (line in model.log) Text(line, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable internal fun AppWhatsNew(model: AppUpdateModel) {
    val item = model.whatsNew ?: return
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Что нового: ${item.old} → ${item.current}") },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            Text(item.notes.ifBlank { "Список изменений не опубликован." })
        } },
        confirmButton = { Button(onClick = model::continueAfterUpdate) { Text("Продолжить") } },
        properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
    )
}

internal fun appUpdateSelfTest() {
    val updateSandbox = Files.createTempDirectory("zi-update-clean-test")
    val target = Files.createFile(updateSandbox.resolve("ZI-Ops.exe"))
    val settings = Files.createFile(updateSandbox.resolve("config.json"))
    val stage = Files.createDirectory(updateSandbox.resolve(UPDATE_STAGE))
    val log = stage.resolve("install.log")
    val notes = stage.resolve("what-new.json")
    val backup = stage.resolve("previous.exe")
    val extra = stage.resolve("unrelated.txt")
    val untouched = Files.createDirectory(updateSandbox.resolve(".ziops-update-1234"))
    try {
        Files.writeString(log, "Installer failed.")
        Files.writeString(notes, "{}")
        check(!cleanSuccessfulUpdateStage(target, UPDATE_STAGE))
        Files.writeString(log, "New version started.\r\n")
        Files.createFile(backup)
        check(!cleanSuccessfulUpdateStage(target, UPDATE_STAGE) && Files.exists(backup))
        Files.delete(backup)
        Files.createFile(extra)
        check(!cleanSuccessfulUpdateStage(target, UPDATE_STAGE) && Files.exists(extra))
        Files.delete(extra)
        check(!cleanSuccessfulUpdateStage(target, "../") && Files.exists(settings))
        check(cleanSuccessfulUpdateStage(target, UPDATE_STAGE) && Files.notExists(stage))
        check(Files.exists(target) && Files.exists(settings) && Files.exists(untouched))
    } finally {
        listOf(extra, backup, notes, log, stage, untouched, settings, target, updateSandbox).forEach { Files.deleteIfExists(it) }
    }

    fun gh(tag: String, preview: Boolean = false, owner: String = UPDATE_REPO): JsonObject = buildJsonObject {
        put("tag_name", tag); put("draft", false); put("prerelease", preview)
        putJsonArray("assets") { addJsonObject {
            put("name", INSTALL_ASSET); put("size", 1000); put("state", "uploaded")
            put("browser_download_url", "https://github.com/$owner/releases/download/$tag/$INSTALL_ASSET")
        } }
    }
    val raw = JsonArray(listOf(gh("dev-ver-2_3_4_1", true), gh("ver-2_3_4_0"))).toString()
    val first = checkNotNull(selectAppRelease(raw, "2.3.3.0", false))
    check(first.version == "2.3.4.0" && first.channel == "stable" && first.asset != null)
    val second = checkNotNull(selectAppRelease(raw, "2.3.4.0", true))
    check(second.version == "2.3.4.1" && second.channel == "beta" && second.asset != null)
    check(selectAppRelease(raw, "2.3.4.0", false) == null)
    check(selectAppRelease(raw, "2.3.4.1", true) == null)
    check(selectAppRelease(JsonArray(listOf(gh("ver-2_3_4_0", owner = "different/Repo"))).toString(),
        "2.3.3.0", false)?.asset == null)
    check(selectAppRelease(JsonArray(listOf(gh("ver-2_3_4_0", true))).toString(), "2.3.3.0", false) == null)
    val fixture = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
    fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun manifest(release: AppRelease, prefix: ByteArray, channel: String = release.channel, asset: String = INSTALL_ASSET) = buildJsonObject {
        put("tag", release.tag); put("channel", channel); put("version", release.version); put("asset", asset)
        put("sha256", hash(prefix)); put("size", prefix.size); put("notes", "Тестовое изменение.")
    }.toString().encodeToByteArray()
    fun sign(body: ByteArray) = java.security.Signature.getInstance("SHA256withRSA").run {
        initSign(fixture.private); update(body); sign()
    }
    fun pack(prefix: ByteArray, manifest: ByteArray, signature: ByteArray = sign(manifest)): ByteArray {
        val footer = java.nio.ByteBuffer.allocate(TRAILER_FOOTER_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(manifest.size).put(TRAILER_MAGIC).array()
        return prefix + manifest + signature + footer
    }
    val temp = Files.createTempFile("ziops-update-fixture-", ".exe")
    try {
        fun verify(release: AppRelease, bytes: ByteArray, advertised: Long = bytes.size.toLong()): VerifiedAppArtifact {
            Files.write(temp, bytes)
            return verifyEmbeddedUpdate(release.copy(bytes = advertised), temp, fixture.public)
        }
        val prefix = byteArrayOf(77, 90, 42, 44, -1, 0)
        val betaPrefix = prefix + 17.toByte()
        val stableManifest = manifest(first, prefix)
        val stableBytes = pack(prefix, stableManifest)
        val betaBytes = pack(betaPrefix, manifest(second, betaPrefix))
        check(verify(first, stableBytes) == VerifiedAppArtifact(hash(stableBytes), "Тестовое изменение."))
        check(verify(second, betaBytes).wholeSha == hash(betaBytes))
        check(runCatching { verify(first, betaBytes) }.isFailure)
        check(runCatching { verify(first, pack(prefix, stableManifest, ByteArray(SIGNATURE_SIZE))) }.isFailure)
        check(runCatching { verify(first, pack(betaPrefix.copyOf(prefix.size).also { it[2] = 9 }, stableManifest)) }.isFailure)
        check(runCatching { verify(first, pack(prefix, stableManifest + 0x20.toByte(), sign(stableManifest))) }.isFailure)
        check(runCatching { verify(first, pack(prefix, manifest(first, prefix, channel = "beta"))) }.isFailure)
        check(runCatching { verify(first, pack(prefix, manifest(first, prefix, asset = "Replacement.exe"))) }.isFailure)
        check(runCatching { verify(first, byteArrayOf(4) + stableBytes) }.isFailure)
        check(runCatching { verify(first, stableBytes + byteArrayOf(4)) }.isFailure)
        check(runCatching { verify(first, stableBytes.copyOf(stableBytes.size - 1)) }.isFailure)
        check(runCatching { verify(first, stableBytes, stableBytes.size.toLong() + 1) }.isFailure)
        check(runCatching { verify(first, prefix) }.isFailure)
    } finally { Files.deleteIfExists(temp) }
}
