package kotllm.client

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

import kotlinx.serialization.json.*

import kotllm.config.ClientConfig
import kotllm.config.Config

private val jsonOllamaChat = Json { ignoreUnknownKeys = true; isLenient = true }

/** Native Ollama client speaking `POST /api/chat` with NDJSON streaming.
  *
  * Used for `Provider.Ollama` when `native_api` is enabled (the default).
  * Unlocks Ollama-only controls that `/v1/chat/completions` does not carry:
  *
  *  - Explicit `options.num_ctx` per request
  *  - `"truncate": false` overflow detection (so kotllm can auto-compact)
  *  - Native `think` toggle/effort control
  *  - `keep_alive` model residency
  *  - Native `load_duration`, `prompt_eval_duration`, `eval_duration` metrics
  */
class OllamaClient(private val cfg: ClientConfig, private val config: Config) : Client {

    override val id: String get() = cfg.id()

    val rootUrl: String get() = ClientConfig.ollamaRoot(cfg.apiBase)

    private val endpoint: URI get() = URI.create("$rootUrl/api/chat")

    private val connectTimeout: Duration =
        Duration.ofSeconds((cfg.connectTimeoutSeconds ?: config.connectTimeoutSeconds).toLong())

    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(connectTimeout)
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

    /** Adaptive per-client compatibility flags so older Ollama versions,
      * boolean-only thinking models, or OpenAI-compatible servers sharing
      * port 11434 degrade gracefully without failing the turn. */
    private val serverSupportsTruncate = AtomicBoolean(true)
    private val boolOnlyThinkModels = ConcurrentHashMap.newKeySet<String>()
    private val noThinkModels = ConcurrentHashMap.newKeySet<String>()
    private val fallbackToOpenAi = AtomicBoolean(false)

    /** True once `/api/chat` returned a route-not-found (404/405/501) and this
      * client transparently switched to OpenAI `/v1/chat/completions`. */
    val usingOpenAiFallback: Boolean get() = fallbackToOpenAi.get()

    private val openAiFallback: DatabricksClient by lazy {
        val openAiBase = ClientConfig.normaliseOllamaBase(
            if (cfg.apiBase.matches(Regex("(?i).*/api(/chat)?/?$"))) rootUrl else cfg.apiBase
        )
        DatabricksClient(cfg.copy(apiBase = openAiBase), config)
    }

    private class UnsupportedNativeEndpointException : RuntimeException()

    override fun encodeDryRun(req: ChatRequest): JsonObject =
        if (fallbackToOpenAi.get()) openAiFallback.encodeDryRun(req)
        else encodeRequest(
            req = req,
            includeTruncate = req.noTruncate && serverSupportsTruncate.get(),
            forceBoolThink = boolOnlyThinkModels.contains(req.model),
            omitThink = noThinkModels.contains(req.model)
        )

    private fun buildHttpRequest(body: String, sse: Boolean): HttpRequest {
        val b = HttpRequest
            .newBuilder()
            .uri(endpoint)
            .header("Content-Type", "application/json")
            .header("Accept", if (sse) "application/x-ndjson" else "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))

        cfg.apiKey?.let { k -> b.header("Authorization", "Bearer $k") }

        if (!sse) cfg.readTimeoutSeconds?.let { s -> b.timeout(Duration.ofSeconds(s.toLong())) }
        return b.build()
    }

    override fun chat(req: ChatRequest): ChatResponse {
        if (fallbackToOpenAi.get()) return openAiFallback.chat(req)
        return try {
            withAdaptiveFallback(req) { includeTruncate, forceBoolThink, omitThink ->
                val payload = encodeRequest(req.copy(stream = false), includeTruncate, forceBoolThink, omitThink)
                Retry(config.maxRetries, onRetry = ::warnRetry) {
                    val resp = http.send(
                        buildHttpRequest(payload.toString(), sse = false),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                    )
                    if (resp.statusCode() / 100 != 2) {
                        if (OllamaErrors.isUnsupportedNativeEndpoint(resp.statusCode(), resp.body())) {
                            throw UnsupportedNativeEndpointException()
                        }
                        throw ChatFailure(resp.statusCode(), resp.body(), retryAfter(resp))
                    }
                    decodeBlockingResponse(jsonOllamaChat.parseToJsonElement(resp.body()), req.model)
                }
            }
        } catch (_: UnsupportedNativeEndpointException) {
            fallbackToOpenAi.set(true)
            openAiFallback.chat(req)
        }
    }

    override fun chatStream(
        req: ChatRequest,
        onEvent: (StreamEvent) -> Unit,
        keepGoing: (() -> Boolean)?
    ): ChatResponse {
        if (fallbackToOpenAi.get()) return openAiFallback.chatStream(req, onEvent, keepGoing)
        return try {
            withAdaptiveFallback(req) { includeTruncate, forceBoolThink, omitThink ->
                val payload = encodeRequest(req.copy(stream = true), includeTruncate, forceBoolThink, omitThink)
                Retry(config.maxRetries, onRetry = ::warnRetry) {
                    val resp = http.send(
                        buildHttpRequest(payload.toString(), sse = true),
                        HttpResponse.BodyHandlers.ofLines()
                    )

                    if (resp.statusCode() / 100 != 2) {
                        val body = resp.body().iterator().asSequence().joinToString("\n")
                        if (OllamaErrors.isUnsupportedNativeEndpoint(resp.statusCode(), body)) {
                            throw UnsupportedNativeEndpointException()
                        }
                        throw ChatFailure(resp.statusCode(), body, retryAfter(resp))
                    }

                    val assembler = StreamAssembler()
                    var model: String? = null
                    var sawDone = false
                    var toolCallCounter = 0
                    val shouldContinue = keepGoing ?: { true }

                    val iter = resp.body().iterator()
                    while (iter.hasNext() && shouldContinue()) {
                        val line = iter.next().trim()
                        if (line.isEmpty()) continue
                        try {
                            val json = jsonOllamaChat.parseToJsonElement(line)
                            val obj = json as? JsonObject ?: continue

                            // Ollama can emit an in-stream error object mid-NDJSON.
                            val streamErr = (obj["error"] as? JsonPrimitive)?.contentOrNull
                            if (!streamErr.isNullOrBlank()) {
                                throw ChatFailure(500, line, "ollama stream error: $streamErr")
                            }

                            if (model == null) {
                                model = (obj["model"] as? JsonPrimitive)?.contentOrNull
                            }
                            if ((obj["done"] as? JsonPrimitive)?.booleanOrNull == true) {
                                sawDone = true
                            }
                            val (events, nextCounter) = decodeStreamChunk(obj, toolCallCounter)
                            toolCallCounter = nextCounter
                            events.forEach { e ->
                                assembler.accept(e)
                                onEvent(e)
                            }
                        } catch (e: ChatFailure) {
                            throw e
                        } catch (_: Exception) {
                            // Ignore one malformed NDJSON line rather than aborting a valid reply.
                        }
                    }

                    val incomplete = !sawDone && shouldContinue()
                    assembler.result(model ?: req.model).copy(incomplete = incomplete)
                }
            }
        } catch (_: UnsupportedNativeEndpointException) {
            fallbackToOpenAi.set(true)
            openAiFallback.chatStream(req, onEvent, keepGoing)
        }
    }

    /** Executes a native request, automatically adapting once if the server
      * rejects `truncate` (older Ollama) or `think` (non-thinking or
      * boolean-only thinking model). */
    private fun <T> withAdaptiveFallback(
        req: ChatRequest,
        send: (includeTruncate: Boolean, forceBoolThink: Boolean, omitThink: Boolean) -> T
    ): T {
        var includeTruncate = req.noTruncate && serverSupportsTruncate.get()
        var forceBoolThink = boolOnlyThinkModels.contains(req.model)
        var omitThink = noThinkModels.contains(req.model)

        var attempts = 0
        while (true) {
            try {
                return send(includeTruncate, forceBoolThink, omitThink)
            } catch (e: ChatFailure) {
                attempts += 1
                if (attempts > 3) throw e
                when {
                    includeTruncate && OllamaErrors.isUnsupportedTruncate(e) -> {
                        serverSupportsTruncate.set(false)
                        includeTruncate = false
                    }
                    !omitThink && OllamaErrors.isUnsupportedThink(e) -> {
                        noThinkModels.add(req.model)
                        omitThink = true
                    }
                    !omitThink && !forceBoolThink && OllamaErrors.isUnsupportedThinkLevel(e) -> {
                        boolOnlyThinkModels.add(req.model)
                        forceBoolThink = true
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun retryAfter(resp: HttpResponse<*>): Int? =
        resp.headers()
            .firstValue("retry-after")
            .let { if (it.isPresent) it.get() else null }
            ?.trim()?.toIntOrNull()?.takeIf { it >= 0 }

    private fun warnRetry(attempt: Int, reason: String) {
        System.err.println("kotllm: $reason from ${cfg.id()}, retrying (attempt $attempt)...")
    }

    companion object {

        /** Known Ollama model families that accept string thinking levels
          * (`"low"`, `"medium"`, `"high"`) when `/api/show` does not list `thinking.values`. */
        private val LevelThinkFamilies = listOf("gpt-oss")

        /** Strips a `data:<mime>;base64,` prefix so Ollama's `images` field
          * receives raw base64 bytes as required by `/api/chat`. */
        internal fun stripDataUrlPrefix(url: String): String {
            if (!url.startsWith("data:", ignoreCase = true)) return url
            val comma = url.indexOf(',')
            return if (comma >= 0) url.substring(comma + 1) else url
        }

        /** Encodes a `ChatRequest` into Ollama's native `/api/chat` JSON object. */
        fun encodeRequest(
            req: ChatRequest,
            includeTruncate: Boolean = req.noTruncate,
            forceBoolThink: Boolean = false,
            omitThink: Boolean = false
        ): JsonObject = buildJsonObject {
            put("model", req.model)
            put("messages", buildJsonArray {
                req.messages.forEach { m -> add(encodeMessage(m)) }
            })
            put("stream", req.stream)

            if (req.tools.isNotEmpty()) {
                put("tools", ChatRequest.toolSchemas(req.tools))
            }

            if (includeTruncate) {
                put("truncate", false)
            }

            req.keepAlive?.takeIf { it.isNotBlank() }?.let { ka ->
                put("keep_alive", OllamaApi.parseKeepAlive(ka))
            }

            if (!omitThink) {
                encodeThink(req, forceBoolThink)?.let { t -> put("think", t) }
            }

            val options = buildJsonObject {
                req.numCtx?.takeIf { it > 0 }?.let { put("num_ctx", it) }
                req.temperature?.let { put("temperature", it) }
                req.topP?.let { put("top_p", it) }
                req.maxTokens?.let { put("num_predict", it) }
            }
            if (options.isNotEmpty()) {
                put("options", options)
            }
        }

        /** Maps `reasoningEffort` + model metadata onto Ollama's `think` field.
          *
          *  - `null` (Default) → omit field (let model decide).
          *  - Model explicitly confirmed non-thinking (`thinkSupported == false`) → omit.
          *  - `"none"` → `false`.
          *  - Other level (`"low"`, `"medium"`, `"high"`, `"minimal"`, ...):
          *    sends string level when the model declares `thinkLevels` (or matches
          *    a known level-supporting family like `gpt-oss`) and `forceBoolThink`
          *    is false; otherwise sends boolean `true`.
          */
        internal fun encodeThink(req: ChatRequest, forceBoolThink: Boolean = false): JsonElement? {
            val effort = req.reasoningEffort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            if (req.thinkSupported == false) return null
            if (effort == "none" || effort == "off" || effort == "false") return JsonPrimitive(false)
            if (forceBoolThink) return JsonPrimitive(true)

            val levels = req.thinkLevels
            if (!levels.isNullOrEmpty()) {
                val mapped = when {
                    effort in levels -> effort
                    effort == "minimal" && "low" in levels -> "low"
                    else -> effort
                }
                return JsonPrimitive(mapped)
            }

            val lowerModel = req.model.lowercase()
            if (LevelThinkFamilies.any { lowerModel.contains(it) }) {
                val mapped = if (effort == "minimal") "low" else effort
                return JsonPrimitive(mapped)
            }

            return JsonPrimitive(true)
        }

        private fun encodeMessage(m: Message): JsonObject = buildJsonObject {
            put("role", m.role)
            put("content", m.text)

            val images = m.images
            if (images.isNotEmpty()) {
                put("images", buildJsonArray {
                    images.forEach { img -> add(JsonPrimitive(stripDataUrlPrefix(img.url))) }
                })
            }

            if (m.toolCalls.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    m.toolCalls.forEach { tc ->
                        val argsObj = parseArgsAsJsonObject(tc.arguments)
                        add(buildJsonObject {
                            if (tc.id.isNotEmpty()) put("id", tc.id)
                            put("function", buildJsonObject {
                                put("name", tc.name)
                                put("arguments", argsObj)
                            })
                        })
                    }
                })
            }

            m.toolCallId?.let { put("tool_call_id", it) }
        }

        private fun parseArgsAsJsonObject(raw: String): JsonObject {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return JsonObject(emptyMap())
            return try {
                when (val parsed = jsonOllamaChat.parseToJsonElement(trimmed)) {
                    is JsonObject -> parsed
                    else -> JsonObject(emptyMap())
                }
            } catch (_: Exception) {
                JsonObject(emptyMap())
            }
        }

        /** Decodes a blocking (non-streaming) `/api/chat` response object. */
        fun decodeBlockingResponse(v: JsonElement, fallbackModel: String? = null): ChatResponse {
            val obj = v as? JsonObject ?: return ChatResponse(Message("assistant"), model = fallbackModel)
            val msgObj = obj["message"] as? JsonObject
            val parts = mutableListOf<Part>()

            val thinking = (msgObj?.get("thinking") as? JsonPrimitive)?.contentOrNull
                ?: (msgObj?.get("reasoning_content") as? JsonPrimitive)?.contentOrNull
                ?: (msgObj?.get("reasoning") as? JsonPrimitive)?.contentOrNull
            if (!thinking.isNullOrEmpty()) parts.add(Part.Reasoning(thinking))

            val content = (msgObj?.get("content") as? JsonPrimitive)?.contentOrNull
            if (!content.isNullOrEmpty()) parts.add(Part.Text(content))

            val toolCalls = decodeNativeToolCalls(msgObj?.get("tool_calls"), 0).first
            val finishReason = (obj["done_reason"] as? JsonPrimitive)?.contentOrNull
                ?: if ((obj["done"] as? JsonPrimitive)?.booleanOrNull == true) "stop" else null

            return ChatResponse(
                message = Message(
                    role = (msgObj?.get("role") as? JsonPrimitive)?.contentOrNull ?: "assistant",
                    parts = parts,
                    toolCalls = toolCalls
                ),
                finishReason = finishReason,
                usage = decodeUsage(obj),
                model = (obj["model"] as? JsonPrimitive)?.contentOrNull ?: fallbackModel
            )
        }

        /** Decodes one NDJSON chunk from streaming `/api/chat`.
          *
          * @param toolCallCounter running index so tool calls emitted across
          *                        multiple NDJSON lines do not overwrite each other.
          * @return emitted stream events and the updated tool-call counter.
          */
        fun decodeStreamChunk(obj: JsonObject, toolCallCounter: Int): Pair<List<StreamEvent>, Int> {
            val events = mutableListOf<StreamEvent>()
            var counter = toolCallCounter

            val msgObj = obj["message"] as? JsonObject
            if (msgObj != null) {
                val thinking = (msgObj["thinking"] as? JsonPrimitive)?.contentOrNull
                    ?: (msgObj["reasoning_content"] as? JsonPrimitive)?.contentOrNull
                    ?: (msgObj["reasoning"] as? JsonPrimitive)?.contentOrNull
                if (!thinking.isNullOrEmpty()) {
                    events.add(StreamEvent.ReasoningDelta(thinking))
                }

                val content = (msgObj["content"] as? JsonPrimitive)?.contentOrNull
                if (!content.isNullOrEmpty()) {
                    events.add(StreamEvent.TextDelta(content))
                }

                val (calls, nextCounter) = decodeNativeToolCalls(msgObj["tool_calls"], counter)
                counter = nextCounter
                calls.forEachIndexed { offset, tc ->
                    val idx = toolCallCounter + offset
                    events.add(
                        StreamEvent.ToolCallDelta(
                            index = idx,
                            id = tc.id,
                            name = tc.name,
                            arguments = tc.arguments
                        )
                    )
                }
            }

            val done = (obj["done"] as? JsonPrimitive)?.booleanOrNull == true
            if (done) {
                decodeUsage(obj)?.let { events.add(StreamEvent.UsageUpdate(it)) }
                val reason = (obj["done_reason"] as? JsonPrimitive)?.contentOrNull ?: "stop"
                events.add(StreamEvent.Finished(reason))
            }

            return events to counter
        }

        private fun decodeNativeToolCalls(el: JsonElement?, startIndex: Int): Pair<List<ToolCall>, Int> {
            val arr = el as? JsonArray ?: return emptyList<ToolCall>() to startIndex
            var idx = startIndex
            val out = arr.mapNotNull { item ->
                val o = item as? JsonObject ?: return@mapNotNull null
                val fn = o["function"] as? JsonObject ?: return@mapNotNull null
                val name = (fn["name"] as? JsonPrimitive)?.contentOrNull ?: ""
                val rawArgs = fn["arguments"]
                val argsStr = when (rawArgs) {
                    null -> "{}"
                    is JsonPrimitive -> if (rawArgs.isString) rawArgs.content else rawArgs.toString()
                    else -> rawArgs.toString()
                }
                val callId = (o["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                    ?: "call_$idx"
                idx += 1
                ToolCall(callId, name, argsStr)
            }
            return out to idx
        }

        private fun decodeUsage(obj: JsonObject): Usage? {
            val prompt = (obj["prompt_eval_count"] as? JsonPrimitive)?.intOrNull ?: 0
            val completion = (obj["eval_count"] as? JsonPrimitive)?.intOrNull ?: 0
            val total = prompt + completion
            val totalNs = (obj["total_duration"] as? JsonPrimitive)?.longOrNull
            val loadNs = (obj["load_duration"] as? JsonPrimitive)?.longOrNull
            val promptNs = (obj["prompt_eval_duration"] as? JsonPrimitive)?.longOrNull
            val evalNs = (obj["eval_duration"] as? JsonPrimitive)?.longOrNull
            val timing =
                if (totalNs != null || loadNs != null || promptNs != null || evalNs != null)
                    ProviderTiming(totalNs, loadNs, promptNs, evalNs)
                else null
            return if (total == 0 && timing == null) null
            else Usage(prompt, completion, total, timing)
        }
    }
}
