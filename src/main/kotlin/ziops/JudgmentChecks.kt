package ziops

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path

fun judgmentSelfTest() {
    val root = Files.createTempDirectory("zi-judgment-check")
    try {
        val night = root.resolve("JudgmentNight.cs"); Files.writeString(night, "night plugin")
        val pve = root.resolve("TruePVE.cs"); Files.writeString(pve, "pve plugin")
        fun row(path: Path, on: Boolean, off: Boolean) = buildJsonObject {
            put("local", path.toString()); put("folder", "oxide/plugins/"); put("start", on); put("end", off)
        }
        val rows = JsonArray(listOf(row(night, true, false), row(pve, false, true)))
        val base = "Rust:test_35200-Server/root"
        val start = judgmentEntries(base, rows, true)
        val end = judgmentEntries(base, rows, false)
        val nightTarget = remotePath(base, "oxide/plugins/JudgmentNight.cs")
        val pveTarget = remotePath(base, "oxide/plugins/TruePVE.cs")
        check(start.single { it.target == nightTarget }.content!!.decodeToString() == "night plugin")
        check(start.single { it.target == pveTarget }.content == null)
        check(end.single { it.target == pveTarget }.content!!.decodeToString() == "pve plugin")
        check(end.single { it.target == nightTarget }.content == null)
        check(judgmentEntries(base, JsonArray(listOf(row(night, true, true))), true).single().content != null)
        check(judgmentEntries(base, JsonArray(listOf(row(night, true, true))), false).single().content != null)
        check(runCatching { judgmentEntries(base, JsonArray(listOf(row(night, false, false))), true) }.isFailure)
        check(runCatching { judgmentEntries(base, JsonArray(listOf(row(night, true, false), row(night, false, true))), true) }.isFailure)
        val missing = root.resolve("missing.cs")
        check(judgmentEntries(base, JsonArray(listOf(row(missing, false, true))), true).single().content == null)
        check(runCatching { judgmentEntries(base, JsonArray(listOf(row(missing, false, true))), false) }.isFailure)
        val safe = localBackupPath(root, "/Rust:test/root/oxide/plugins/TruePVE.cs")
        check(safe.parent == root && ':' !in safe.fileName.toString())
        check(safe != localBackupPath(root, "/Rust:other/root/oxide/plugins/TruePVE.cs"))
        Files.writeString(safe, "backup") // Exercises Windows filename rules rather than comparing strings only.

        class State {
            val files = linkedMapOf(pveTarget to "original pve".toByteArray(), "/unrelated.cs" to "keep".toByteArray())
            val operations = mutableListOf<String>()
            var corruptUpload = false
            var failRead = false
            var failDelete = false
            var connections = 0
            fun connect(): JudgmentFiles {
                connections++
                return object : JudgmentFiles {
                    override fun readIfExists(path: String): ByteArray? {
                        if (failRead) error("listing denied")
                        return files[path]?.copyOf()
                    }
                    override fun read(path: String) = files[path]?.copyOf() ?: error("missing file")
                    override fun write(path: String, content: ByteArray) {
                        operations.add("write:$path")
                        files[path] = if (corruptUpload) { corruptUpload = false; "truncated".toByteArray() } else content.copyOf()
                    }
                    override fun delete(path: String) {
                        operations.add("delete:$path")
                        if (failDelete) { failDelete = false; error("delete denied") }
                        files.remove(path)
                    }
                    override fun close() {}
                }
            }
        }
        val good = State(); val logs = mutableListOf<String>()
        val backup = root.resolve("good-backups")
        executeJudgment(start, good::connect, backup, logs::add)
        check(good.files[nightTarget]!!.decodeToString() == "night plugin" && pveTarget !in good.files)
        check(good.operations.first() == "write:$nightTarget")
        check(good.files["/unrelated.cs"]!!.decodeToString() == "keep")
        check(Files.readString(backup.resolve("0001.bak")) == "original pve")
        val manifest = json.parseToJsonElement(Files.readString(backup.resolve("manifest.json"))).jsonArray
        check(manifest[1].jsonObject["remote"]!!.jsonPrimitive.content == pveTarget)
        executeJudgment(end, good::connect, root.resolve("end-backups"), logs::add)
        check(good.files[pveTarget]!!.decodeToString() == "pve plugin" && nightTarget !in good.files)
        val denied = State().apply { failRead = true }
        check(runCatching { executeJudgment(start, denied::connect, root.resolve("denied"), {}) }.isFailure)
        check(denied.operations.isEmpty() && denied.files[pveTarget]!!.decodeToString() == "original pve")
        val corrupted = State().apply { corruptUpload = true }
        check(runCatching { executeJudgment(start, corrupted::connect, root.resolve("corrupted"), {}) }.isFailure)
        check(nightTarget !in corrupted.files && corrupted.files[pveTarget]!!.decodeToString() == "original pve")
        check(corrupted.connections == 2)
        val failedDelete = State().apply { failDelete = true }
        check(runCatching { executeJudgment(start, failedDelete::connect, root.resolve("failed-delete"), {}) }.isFailure)
        check(nightTarget !in failedDelete.files && failedDelete.files[pveTarget]!!.decodeToString() == "original pve")
        // A failed replacement must also restore a pre-existing incoming file, not just delete it.
        val replacement = State().apply { files[nightTarget] = "old night".toByteArray(); corruptUpload = true }
        check(runCatching { executeJudgment(start, replacement::connect, root.resolve("replacement"), {}) }.isFailure)
        check(replacement.files[nightTarget]!!.decodeToString() == "old night")
        val absent = State().apply { files.remove(pveTarget) }
        executeJudgment(start, absent::connect, root.resolve("absent"), {})
        check(absent.operations.none { it == "delete:$pveTarget" })
        println("Judgment checks passed: planning, Windows backup paths, both phases, verification and rollback")
    } finally { Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }
}

fun judgmentFtpSelfTest(port: Int) {
    val root = Files.createTempDirectory("zi-judgment-ftp")
    try {
        val settings = Settings(root.resolve("test-config.json"))
        settings.set("ftp_host", "127.0.0.1"); settings.set("ftp_port", port.toString())
        settings.set("ftp_user", "test"); settings.set("ftp_pass", "test")
        settings.set("ftp_base", "Rust:test_35200-Server/root")
        val night = "/Rust:test_35200-Server/root/oxide/plugins/JudgmentNight.cs"
        val pve = "/Rust:test_35200-Server/root/oxide/plugins/TruePVE.cs"
        fun open(): JudgmentFiles = FtpJudgmentFiles(ServerFiles(settings))
        open().use { it.write(pve, "old pve".toByteArray()) }
        executeJudgment(listOf(JudgmentEntry(night, "new night".toByteArray()), JudgmentEntry(pve, null)), ::open, root.resolve("start"), ::println)
        open().use { check(it.read(night).decodeToString() == "new night"); check(it.readIfExists(pve) == null) }
        executeJudgment(listOf(JudgmentEntry(night, null), JudgmentEntry(pve, "restored pve".toByteArray())), ::open, root.resolve("end"), ::println)
        open().use { check(it.read(pve).decodeToString() == "restored pve"); check(it.readIfExists(night) == null) }
        println("Judgment real FTP round-trip passed")
    } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }
}
