package ziops

import kotlinx.serialization.json.*

private fun stem(s: String) = if (s.endsWith(".cs", true)) s.dropLast(3) else s
private fun key(s: String) = stem(s.trim()).lowercase().replace(" ", "")
private fun legacyEntries(s: Settings) =
    s["custom_plugins_text"].lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }.toList()

internal fun customPluginKeys(s: Settings): Set<String> =
    (s.array("custom_plugins").mapNotNull { (it as? JsonPrimitive)?.contentOrNull } + legacyEntries(s))
        .map(::key).filter(String::isNotEmpty).toSet()

internal fun isCustomPlugin(file: String, name: String, keys: Set<String>) = key(file) in keys || key(name) in keys

internal fun setCustomPlugin(s: Settings, file: String, name: String, enabled: Boolean): Set<String> {
    val aliases = setOf(key(file), key(name))
    val entries = s.array("custom_plugins")
    if (enabled) {
        s.set("custom_plugins", JsonArray(entries + JsonPrimitive(key(file))))
    } else {
        s.set("custom_plugins", JsonArray(entries.filterNot { (it as? JsonPrimitive)?.contentOrNull?.let(::key) in aliases }))
        s.set("custom_plugins_text", s["custom_plugins_text"].lineSequence().filterNot {
            !it.trimStart().startsWith('#') && key(it) in aliases
        }.joinToString("\n"))
    }
    return customPluginKeys(s)
}

private fun statusRank(text: String): Int = when (text.substringBefore(" (")) {
    "Обновление" -> 0
    "Актуален" -> 1
    "Сверх последнего" -> 2
    else -> 3
}

internal fun sortPluginRows(rows: List<List<String>>, column: Int, reverse: Boolean, keys: Set<String>): List<List<String>> {
    val primary = when (column) {
        5 -> compareBy<List<String>> { isCustomPlugin(it[0], it[1], keys) }
        6 -> compareBy<List<String>> { statusRank(it.getOrElse(6) { "" }) }
        else -> compareBy<List<String>> { it.getOrElse(column) { "" }.lowercase() }
    }
    return rows.sortedWith((if (reverse) primary.reversed() else primary).thenBy { it[0].lowercase() }.thenBy { it[0] })
}

internal data class PluginSelection(val files: Set<String> = emptySet(), val anchor: String? = null) {
    fun click(file: String, order: List<String>, shift: Boolean, ctrl: Boolean): PluginSelection {
        val from = order.indexOf(anchor)
        val to = order.indexOf(file)
        if (to < 0) return this
        if (shift && from >= 0) {
            val range = order.subList(minOf(from, to), maxOf(from, to) + 1).toSet()
            return PluginSelection(if (ctrl) files + range else range, anchor)
        }
        if (ctrl) return PluginSelection(if (file in files) files - file else files + file, file)
        return PluginSelection(setOf(file), file)
    }
}

internal fun pluginScanTarget(s: Settings, folder: String = s["plugins_server_path"]): List<String> =
    listOf("ftp_host", "ftp_port", "ftp_user", "ftp_base", "ftps").map { s[it] } + folder

internal fun selectedPluginSources(rows: List<List<String>>, selected: Set<String>, sources: JsonArray, folder: String): Pair<JsonArray, List<String>> {
    val candidates = sources.mapNotNull { it as? JsonObject }.groupBy {
        stem((it["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()).lowercase()
    }
    val missing = mutableListOf<String>()
    val queue = rows.map { it[0] }.distinct().filter { it in selected }.mapNotNull { file ->
        val source = candidates[stem(file).lowercase()]?.singleOrNull()
        val url = (source?.get("url") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (url.isBlank()) { missing += file; null }
        else buildJsonObject {
            put("name", file)
            put("url", url)
            put("remote", folder.ifBlank { "oxide/plugins/" }.trimEnd('/') + "/")
        }
    }
    return JsonArray(queue) to missing
}

internal fun pluginTableSelfTest() {
    fun row(file: String, name: String = file, status: String = "Актуален") = listOf(file, name, "", "", "", "", status)
    val rows = listOf(row("A.cs", status = "Актуален (кэш)"), row("B.cs", "Custom B", "Обновление (кэш)"),
        row("C.cs"), row("D.CS"))
    val keys = setOf("customb", "d")
    check(sortPluginRows(rows, 5, false, keys).map { it[0] } == listOf("A.cs", "C.cs", "B.cs", "D.CS"))
    check(sortPluginRows(rows, 5, true, keys).map { it[0] } == listOf("B.cs", "D.CS", "A.cs", "C.cs"))
    check(sortPluginRows(rows, 6, false, keys).first()[0] == "B.cs")
    val order = rows.map { it[0] }
    val first = PluginSelection().click("A.cs", order, shift = false, ctrl = false)
    check(first.click("C.cs", order, shift = true, ctrl = false).files == setOf("A.cs", "B.cs", "C.cs"))
    val selected = first.click("C.cs", order, shift = false, ctrl = true)
    check(selected.files == setOf("A.cs", "C.cs"))
    check(selected.click("A.cs", order, shift = false, ctrl = true).files == setOf("C.cs"))
    val sources = JsonArray(listOf("A", "B.cs", "D").map { buildJsonObject {
        put("name", it); put("url", "http://127.0.0.1/$it"); put("remote", "other/location.cs")
    } })
    val (queue, missing) = selectedPluginSources(rows, selected.files, sources, "oxide/plugins")
    check(queue.single().jsonObject["name"]?.jsonPrimitive?.content == "A.cs")
    check(queue.single().jsonObject["remote"]?.jsonPrimitive?.content == "oxide/plugins/")
    check(missing == listOf("C.cs"))
}
