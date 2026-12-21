package ziops

import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal data class RustMapSpec(val seed: Int, val size: Int)
internal data class PendingRustMap(val spec: RustMapSpec, val startedAt: Long = System.nanoTime())
internal enum class RustMapState(val message: String, val pending: Boolean = false) {
    SUBMITTED("Запрос отправлен на RustMaps для генерации карты.", true),
    GENERATING("Карта ещё генерируется.", true),
    WAITING("Карта пока не найдена после отправки запроса.", true),
    READY("Карта сгенерирована."),
    NOT_FOUND("Карта не найдена. Повторный запрос на генерацию не отправлен.")
}
private const val MAPS_API = "https://api.rustmaps.com"

internal fun rustMapsStatusCode(path: String, apiKey: String, body: String?): Int {
    val request = HttpRequest.newBuilder(URI.create(MAPS_API + path))
        .timeout(Duration.ofSeconds(30)).header("User-Agent", "ZI-Ops/$APP_VERSION")
        .header("X-API-Key", apiKey)
    if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
    return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
}

internal class RustMapWorkflow(private val request: (String, String, String?) -> Int) {
    // All manual/automatic requests run on the model's single operation executor.
    private val seen = mutableSetOf<RustMapSpec>()
    private val pending = mutableSetOf<RustMapSpec>()
    @Synchronized fun check(spec: RustMapSpec, apiKey: String, automatic: Boolean): RustMapState {
        require(apiKey.isNotBlank()) { "Укажи API-ключ RustMaps в настройках." }
        val url = "/v4/maps/${spec.size}/${spec.seed}?staging=false"
        when (val get = request(url, apiKey, null)) {
            200 -> { seen += spec; pending -= spec; return RustMapState.READY }
            409 -> { seen += spec; pending += spec; return RustMapState.GENERATING }
            404 -> Unit
            else -> throw HttpFailure(get, null)
        }
        if (automatic || spec in seen) return if (spec in pending) RustMapState.WAITING else RustMapState.NOT_FOUND
        val body = buildJsonObject { put("seed", spec.seed); put("size", spec.size); put("staging", false) }.toString()
        seen += spec
        // A timeout may happen after the server accepted the POST. Remember the attempt before sending.
        return when (val post = request("/v4/maps", apiKey, body)) {
            201 -> { pending += spec; RustMapState.SUBMITTED }
            200 -> { pending -= spec; RustMapState.READY }
            409 -> { pending += spec; RustMapState.GENERATING }
            else -> {
                if (post in setOf(400, 401, 403, 429)) seen -= spec
                throw HttpFailure(post, null)
            }
        }
    }
}

internal fun rustMapErrorMessage(error: Exception): String = when ((error as? HttpFailure)?.status) {
    400 -> "RustMaps отклонил параметры или достигнут лимит генерации (HTTP 400)."
    401, 403 -> "RustMaps отказал в доступе. Проверь API-ключ (${error.message})."
    429 -> "Превышен лимит запросов RustMaps (HTTP 429)."
    else -> "Не удалось получить ответ: ${error.message ?: "ошибка связи"}."
}

internal fun DesktopModel.checkRustMap(spec: RustMapSpec) {
    val apiKey = settings["api_key"].trim()
    if (pendingMap?.spec != spec) pendingMap = null
    work(Job.MAP) {
        val result = try { rustMaps.check(spec, apiKey, automatic = false) }
        catch (error: Exception) {
            if (error is InterruptedException) throw error
            publish { showMapResult(spec, rustMapErrorMessage(error), forceLog = true) }
            return@work
        }
        publish {
            if (result.pending) {
                if (pendingMap?.spec != spec) pendingMap = PendingRustMap(spec)
            } else pendingMap = null
            showMapResult(spec, result.message, forceLog = true)
        }
    }
}

internal fun rustMapsSelfTest() {
    val calls = mutableListOf<Pair<String, String?>>()
    val replies = ArrayDeque(listOf(404, 201, 409, 200, 200, 404, 201, 404, 201, 404))
    val flow = RustMapWorkflow { path, _, body -> calls += path to body; replies.removeFirst() }
    val a = RustMapSpec(42, 3500)
    check(flow.check(a, "test", false) == RustMapState.SUBMITTED)
    check(flow.check(a, "test", false) == RustMapState.GENERATING)
    check(flow.check(a, "test", true) == RustMapState.READY)
    check(flow.check(a, "test", false) == RustMapState.READY)
    check(calls.count { it.second != null } == 1)
    check(calls[0].first == "/v4/maps/3500/42?staging=false")
    check(calls[1].second == "{\"seed\":42,\"size\":3500,\"staging\":false}")
    check(flow.check(a.copy(seed = 43), "test", false) == RustMapState.SUBMITTED)
    val c = a.copy(size = 4250)
    check(flow.check(c, "test", false) == RustMapState.SUBMITTED)
    check(flow.check(c, "test", true) == RustMapState.WAITING)
    check(calls.count { it.second != null } == 3 && replies.isEmpty())
    var retryCalls = 0
    val ambiguous = RustMapWorkflow { _, _, body ->
        if (body != null) { retryCalls++; throw java.io.IOException("test timeout") }
        404
    }
    check(runCatching { ambiguous.check(a, "test", false) }.isFailure)
    check(ambiguous.check(a, "test", false) == RustMapState.NOT_FOUND)
    check(retryCalls == 1)
    val onlyGet = RustMapWorkflow { _, _, body -> check(body == null); 404 }
    check(onlyGet.check(a, "test", true) == RustMapState.NOT_FOUND)
    var rejectedCalls = 0
    val rejected = RustMapWorkflow { _, _, body -> if (body == null) 404 else { rejectedCalls++; 401 } }
    repeat(2) { check((runCatching { rejected.check(a, "test", false) }.exceptionOrNull() as HttpFailure).status == 401) }
    check(rejectedCalls == 2)
}
