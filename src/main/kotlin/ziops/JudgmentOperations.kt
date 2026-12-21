package ziops

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

// Remote directory names (including hosting names containing ':') are not Windows file paths.
fun localBackupPath(root: Path, target: String): Path {
    val digest = MessageDigest.getInstance("SHA-256").digest(target.toByteArray()).joinToString("") { "%02x".format(it) }
    val name = target.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "file" }
    return root.resolve("$digest-$name")
}

data class JudgmentEntry(val target: String, val content: ByteArray?)

fun judgmentEntries(base: String, rows: JsonArray, start: Boolean): List<JudgmentEntry> {
    val entries = rows.mapNotNull { element ->
        val row = element.jsonObject
        val on = row["start"]?.jsonPrimitive?.booleanOrNull == true
        val off = row["end"]?.jsonPrimitive?.booleanOrNull == true
        if (!on && !off) return@mapNotNull null
        val localName = row["local"]?.jsonPrimitive?.content.orEmpty().trim()
        require(localName.isNotBlank()) { "Не выбран локальный файл в списке судной ночи" }
        val local = Path.of(localName)
        val name = local.fileName?.toString()?.takeIf { it.isNotBlank() } ?: error("Не определено имя файла: $local")
        val folder = row["folder"]?.jsonPrimitive?.content.orEmpty().trim().replace('\\', '/').trimEnd('/')
        require(folder.isNotBlank()) { "Не указана папка назначения для $name" }
        val target = remotePath(base, "$folder/$name")
        val install = if (start) on else off
        if (install) require(Files.isRegularFile(local)) { "Локальный файл для установки не найден: $local. Выберите его заново через «Обзор…»." }
        JudgmentEntry(target, if (install) Files.readAllBytes(local) else null)
    }
    require(entries.isNotEmpty()) { "Нет отмеченных файлов" }
    require(entries.map { it.target.lowercase() }.distinct().size == entries.size) { "Повторяются пути файлов" }
    return entries
}

interface JudgmentFiles : AutoCloseable {
    fun readIfExists(path: String): ByteArray?
    fun read(path: String): ByteArray
    fun write(path: String, content: ByteArray)
    fun delete(path: String)
}

class FtpJudgmentFiles(private val server: ServerFiles) : JudgmentFiles {
    override fun readIfExists(path: String) = server.readIfExists(path)
    override fun read(path: String) = server.read(path)
    override fun write(path: String, content: ByteArray) = server.write(path, content)
    override fun delete(path: String) {
        if (readIfExists(path) == null) return
        check(server.ftp.deleteFile(path)) { "Не удалось удалить $path: ${server.ftp.replyString.trim()}" }
    }
    override fun close() = server.close()
}

fun executeJudgment(entries: List<JudgmentEntry>, connect: () -> JudgmentFiles, backupDirectory: Path, log: (String) -> Unit) {
    val originals = linkedMapOf<String, ByteArray?>()
    val touched = mutableListOf<String>()
    var connection: JudgmentFiles? = null
    try {
        log("Проверка файлов и подготовка резервных копий…")
        val server = connect().also { connection = it }
        Files.createDirectories(backupDirectory)
        val manifest = entries.mapIndexed { index, entry ->
            check(!Thread.currentThread().isInterrupted) { "Операция остановлена до изменения файлов" }
            val content = server.readIfExists(entry.target)
            originals[entry.target] = content
            val name = if (content == null) null else "%04d.bak".format(index)
            if (name != null) Files.write(backupDirectory.resolve(name), content!!)
            buildJsonObject { put("remote", entry.target); put("backup", name?.let(::JsonPrimitive) ?: JsonNull) }
        }
        Files.writeString(backupDirectory.resolve("manifest.json"), json.encodeToString(JsonArray.serializer(), JsonArray(manifest)))
        log("Резервные копии: ${backupDirectory.toAbsolutePath()}")
        // Install and verify every incoming file before removing the opposite set.
        for (entry in entries.filter { it.content != null }) {
            check(!Thread.currentThread().isInterrupted) { "Операция остановлена" }
            touched.add(entry.target)
            server.write(entry.target, entry.content!!)
            check(server.read(entry.target).contentEquals(entry.content)) { "Не пройдена проверка загрузки ${entry.target}" }
            log("Установлено и проверено: ${entry.target}")
        }
        for (entry in entries.filter { it.content == null }) {
            check(!Thread.currentThread().isInterrupted) { "Операция остановлена" }
            if (originals[entry.target] == null) { log("Уже отсутствует: ${entry.target}"); continue }
            touched.add(entry.target)
            server.delete(entry.target)
            check(server.readIfExists(entry.target) == null) { "Файл остался на сервере после удаления: ${entry.target}" }
            log("Удалено: ${entry.target}")
        }
        log("Судная ночь: операция завершена. Остальные файлы не изменены.")
    } catch (error: Exception) {
        if (touched.isEmpty()) log("Файлы сервера не изменены.") else {
            log("Ошибка: ${error.message}. Восстанавливаем затронутые файлы…")
            runCatching { connection?.close() }; connection = null
            val interrupted = Thread.interrupted() || error is InterruptedException
            try {
                val failures = mutableListOf<String>()
                try {
                    connect().use { restore ->
                        for (target in touched.asReversed().distinct()) {
                            runCatching {
                                val original = originals.getValue(target)
                                if (original == null) {
                                    restore.delete(target)
                                    check(restore.readIfExists(target) == null) { "Файл не удалён" }
                                } else {
                                    restore.write(target, original)
                                    check(restore.read(target).contentEquals(original)) { "Проверка восстановления не пройдена" }
                                }
                            }.onSuccess { log("Восстановлено: $target") }.onFailure { failures.add(target); log("Не удалось восстановить $target: ${it.message}") }
                        }
                    }
                } catch (restoreError: Exception) {
                    failures.addAll(touched); log("Ошибка подключения для восстановления: ${restoreError.message}")
                }
                if (failures.isEmpty()) log("Прежнее содержимое затронутых файлов восстановлено.")
                else log("Нужно ручное восстановление из ${backupDirectory.toAbsolutePath()}: ${failures.distinct().joinToString()}")
            } finally { if (interrupted) Thread.currentThread().interrupt() }
        }
        throw error
    } finally { runCatching { connection?.close() } }
}
