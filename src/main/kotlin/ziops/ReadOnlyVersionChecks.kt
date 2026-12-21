package ziops

import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Short-lived metadata for read-only checks; never reused by update/upload. */
internal class ReadOnlyVersionChecks(
    private val request: (String, (String) -> Unit) -> ByteArray,
    private val now: () -> Long = System::nanoTime,
    private val ttl: Long = TimeUnit.MINUTES.toNanos(5),
    private val maxEntries: Int = 256
) {
    internal data class Result(val info: PluginInfo, val cached: Boolean)
    private data class Key(val url: String, val name: String)
    private data class Entry(val info: PluginInfo, val time: Long)
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)

    fun check(installed: PluginInfo, url: String, log: (String) -> Unit): Result {
        val link = url.trim()
        require(link.isNotEmpty()) { "Нет прямой ссылки на .cs" }
        val key = Key(link, installed.name.lowercase(Locale.ROOT))
        synchronized(entries) {
            val entry = entries[key]
            if (entry != null) {
                if (now() - entry.time < ttl) return Result(entry.info, true)
                entries.remove(key)
            }
        }
        val info = pluginInfo(request(link, log).decodeToString())
            ?: error("Источник не вернул .cs с атрибутом Info")
        require(info.name.equals(installed.name, ignoreCase = true)) { "По ссылке другой плагин: ${info.name}" }
        compareVersions(info.version, installed.version)
        synchronized(entries) {
            entries[key] = Entry(info, now())
            if (entries.size > maxEntries) entries.remove(entries.keys.first())
        }
        return Result(info, false)
    }
}

internal fun readOnlyVersionChecksTest() {
    var now = 0L
    var calls = 0
    var response = "[Info(\"A\", \"QA\", \"2.0\")]"
    var failure: Exception? = null
    val checker = ReadOnlyVersionChecks({ _, _ ->
        calls++
        failure?.let { throw it }
        response.encodeToByteArray()
    }, { now }, ttl = 100L, maxEntries = 2)
    val a = PluginInfo("A", "1.0", "QA")
    val log: (String) -> Unit = {}
    check(!checker.check(a, "https://example.test/a.cs", log).cached && calls == 1)
    failure = HttpFailure(429, "30")
    check(checker.check(a.copy(version = "1.5"), "https://example.test/a.cs", log).cached && calls == 1)
    now = 100L
    check(runCatching { checker.check(a, "https://example.test/a.cs", log) }.exceptionOrNull() is HttpFailure)
    check(calls == 2)
    failure = null
    response = "[Info(\"Other\", \"QA\", \"2.0\")]"
    check(runCatching { checker.check(a, "https://example.test/a.cs", log) }.isFailure && calls == 3)
    response = "[Info(\"A\", \"QA\", \"future\")]"
    check(runCatching { checker.check(a, "https://example.test/a.cs", log) }.isFailure && calls == 4)
    response = "[Info(\"A\", \"QA\", \"3.0\")]"
    check(checker.check(a, "https://example.test/a.cs", log).info.version == "3.0" && calls == 5)
    check(runCatching { checker.check(a, "", log) }.isFailure && calls == 5)
}

