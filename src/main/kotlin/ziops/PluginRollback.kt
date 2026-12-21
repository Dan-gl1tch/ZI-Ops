package ziops

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.*
import java.security.MessageDigest

internal enum class PluginReplacementState { VERIFIED, OLD_FILE, UNVERIFIED }

internal data class PluginReplacement(
    val state: PluginReplacementState,
    val renameRefused: FtpReplaceRefused? = null,
    val details: String? = null
)

// A negative RNTO reply can arrive after the host has actually moved the file.
// Read back the exact target in either case. Never retry a write or delete that target here.
internal fun replacePluginAndReadBack(
    server: ServerFiles, target: String, previous: ByteArray, replacement: ByteArray
): PluginReplacement {
    val refusal = try {
        server.write(target, replacement)
        null
    } catch (error: FtpReplaceRefused) {
        error
    }
    val observed = try {
        server.read(target)
    } catch (error: Exception) {
        if (error is InterruptedException || Thread.currentThread().isInterrupted) throw error
        return PluginReplacement(PluginReplacementState.UNVERIFIED, refusal, "не удалось прочитать итоговый файл")
    }
    return when {
        observed.contentEquals(replacement) -> PluginReplacement(PluginReplacementState.VERIFIED, refusal)
        observed.contentEquals(previous) -> PluginReplacement(PluginReplacementState.OLD_FILE, refusal)
        else -> PluginReplacement(PluginReplacementState.UNVERIFIED, refusal, "содержимое отличается от обеих версий")
    }
}

private fun rollbackDigest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
private const val MAX_ROLLBACK_BYTES = 16 * 1024 * 1024
private fun rollbackFile(s: Settings, target: String): Path {
    val identity = listOf(
        s["ftp_host"].lowercase(), s["ftp_port"].ifBlank { "21" }, s["ftp_user"],
        remotePath(s["ftp_base"].ifBlank { "/" }, "."), s.flag("ftps").toString(), target
    ).joinToString("\u0000")
    val root = s.file.toAbsolutePath().normalize().parent.resolve("plugin-rollback")
    return root.resolve(java.util.HexFormat.of().formatHex(rollbackDigest(identity.toByteArray())) + ".bin")
}

internal fun rememberPluginReplacement(s: Settings, target: String, previous: ByteArray, replacement: ByteArray) {
    require(previous.size in 1..MAX_ROLLBACK_BYTES)
    val record = rollbackFile(s, target)
    Files.createDirectories(record.parent)
    val stage = Files.createTempFile(record.parent, "rollback-", ".tmp")
    try {
        DataOutputStream(Files.newOutputStream(stage)).use {
            it.writeInt(1)
            it.write(rollbackDigest(replacement))
            it.write(rollbackDigest(previous))
            it.writeInt(previous.size)
            it.write(previous)
        }
        try {
            Files.move(stage, record, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(stage, record, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally { Files.deleteIfExists(stage) }
}

internal fun pluginRollbackPlan(s: Settings, filename: String, log: (String) -> Unit): Pair<String, () -> Unit> {
    require(filename.length > 3 && filename.endsWith(".cs", true) && filename.none { it in "/\\:\r\n\u0000" }) {
        "Некорректное имя файла плагина."
    }
    val settings = s.snapshot()
    val base = settings["ftp_base"].ifBlank { "/" }
    val folder = settings["plugins_server_path"].ifBlank { "oxide/plugins" }
    val target = remotePath(base, folder.trimEnd('/') + "/$filename")
    val record = rollbackFile(settings, target)
    require(Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) { "Для $filename нет сохранённой предыдущей версии." }
    val (expected, previous) = DataInputStream(Files.newInputStream(record)).use {
        require(it.readInt() == 1) { "Неизвестный формат резервной копии." }
        val expected = it.readNBytes(32)
        val oldDigest = it.readNBytes(32)
        val size = it.readInt()
        require(size in 1..MAX_ROLLBACK_BYTES) { "Некорректный размер резервной копии." }
        val previous = it.readNBytes(size)
        require(previous.size == size && oldDigest.contentEquals(rollbackDigest(previous)) && it.read() == -1) {
            "Резервная копия повреждена."
        }
        expected to previous
    }
    val info = pluginInfo(previous.decodeToString()) ?: error("В копии нет Info плагина.")
    return "Вернуть $filename к версии ${info.version}?\nФайл на сервере будет заменён только если он не изменился после обновления ZI-Ops." to {
        ServerFiles(settings).use { server ->
            check(server.fileExists(target)) { "Файл на сервере отсутствует." }
            val current = server.read(target)
            check(expected.contentEquals(rollbackDigest(current))) { "Серверный файл изменился после обновления. Откат не выполнялся." }
            val result = replacePluginAndReadBack(server, target, current, previous)
            val reply = result.renameRefused?.serverReply?.let { " (FTP $it)" }.orEmpty()
            when (result.state) {
                PluginReplacementState.VERIFIED ->
                    log("$filename: восстановлена версия ${info.version}, файл проверен по FTP$reply. Загрузку проверь в Oxide.")
                PluginReplacementState.OLD_FILE ->
                    error("[ZI-FTP-RENAME] Откат не выполнен$reply. По FTP подтверждено прежнее содержимое.")
                PluginReplacementState.UNVERIFIED ->
                    error("[ZI-FTP-FINAL-VERIFY] Итог отката не подтверждён$reply: ${result.details}.")
            }
        }
    }
}
