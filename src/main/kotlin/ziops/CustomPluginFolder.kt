package ziops

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import javax.swing.JFileChooser

internal const val CUSTOM_FOLDER = "custom_plugin_folder"
internal const val CUSTOM_PERMANENT = "custom_plugin_permanent"
private const val CUSTOM_BATCH_FOLDER = "custom_plugin_batch_folder"

internal fun chooseCustomFolder(initial: String): Path? {
    val directory = runCatching { Path.of(initial).toAbsolutePath().normalize().toFile() }.getOrNull()
    val dialog = JFileChooser(directory).apply {
        dialogTitle = "Папка для кастомных плагинов"
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isMultiSelectionEnabled = false
    }
    return if (dialog.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) dialog.selectedFile.toPath().toAbsolutePath().normalize() else null
}

internal fun prepareCustomFolder(snapshot: Settings, needed: Boolean): Boolean {
    if (!needed) return true
    val preferred = snapshot[CUSTOM_FOLDER]
    val permanent = if (snapshot.flag(CUSTOM_PERMANENT) && preferred.isNotBlank())
        runCatching { Path.of(preferred).toAbsolutePath().normalize() }.getOrNull()?.takeIf { Files.isDirectory(it) && Files.isWritable(it) }
        else null
    val folder = permanent ?: chooseCustomFolder(preferred) ?: return false
    snapshot.set(CUSTOM_BATCH_FOLDER, folder.toString())
    return true
}

internal fun saveCustomPlugin(s: Settings, version: String, filename: String, bytes: ByteArray): Path {
    val chosen = s[CUSTOM_BATCH_FOLDER]
    require(filename.endsWith(".cs", true) && filename.length > 3 && filename.none { it in "/\\:<>\u0000\r\n|?*\"" }) {
        "Недопустимое имя файла"
    }
    require(version.matches(Regex("[0-9]+(?:\\.[0-9]+){1,3}"))) { "Недопустимая версия плагина" }
    val root = if (chosen.isBlank()) Path.of("Custom", version) else Path.of(chosen)
    Files.createDirectories(root)
    val clean = root.toAbsolutePath().normalize()
    for (n in 0..100) {
        val candidate = clean.resolve(when (n) {
            0 -> filename
            1 -> filename.dropLast(3) + "-$version.cs"
            else -> filename.dropLast(3) + "-$version-$n.cs"
        })
        try {
            Files.write(candidate, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            return candidate
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) && Files.size(candidate) == bytes.size.toLong()
                && Files.readAllBytes(candidate).contentEquals(bytes)) return candidate
        }
    }
    error("Нет свободного имени для $filename")
}

internal fun customPluginFolderSelfTest(folder: Path) {
    val s = Settings(folder.resolve("unused.json"))
    s.set(CUSTOM_FOLDER, folder.toString())
    s.set(CUSTOM_PERMANENT, true)
    check(prepareCustomFolder(s, true))
    val first = saveCustomPlugin(s, "1.0.0", "Example.cs", byteArrayOf(1))
    val repeated = saveCustomPlugin(s, "1.0.0", "Example.cs", byteArrayOf(1))
    val conflict = saveCustomPlugin(s, "2.0.0", "Example.cs", byteArrayOf(2))
    check(first == repeated && first.parent == folder.toAbsolutePath().normalize())
    check(conflict.parent == first.parent && conflict != first)
    check(Files.readAllBytes(first).contentEquals(byteArrayOf(1)))
    check(Files.readAllBytes(conflict).contentEquals(byteArrayOf(2)))
    check(runCatching { saveCustomPlugin(s, "2.0.0", "../escape.cs", byteArrayOf(3)) }.isFailure)
    Files.deleteIfExists(first)
    Files.deleteIfExists(conflict)
}
