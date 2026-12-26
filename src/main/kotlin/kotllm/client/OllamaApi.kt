package kotllm.client

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

import kotlinx.serialization.json.*

import kotllm.*
import kotllm.config.ClientConfig
import kotllm.config.OllamaConfig

private val jsonOllama = Json { ignoreUnknownKeys = true; isLenient = true }

/** Model metadata returned by Ollama's `POST /api/show`. */
data class OllamaModelInfo(
    val name: String,
    val family: String? = null,
    val families: List<String> = emptyList(),
    val parameterSize: String? = null,
    val quantizationLevel: String? = null,
    val format: String? = null,
    /** Model's native maximum context length from `model_info.<arch>.context_length`. */
    val contextLength: Int? = null,
    /** Explicit `PARAMETER num_ctx` baked into the model's Modelfile, if any. */
    val modelfileNumCtx: Int? = null,
    /** Lowercased entries from Ollama's `capabilities` array (e.g. `completion`,
      * `vision`, `tools`, `thinking`, `embedding`). Empty on older Ollama servers. */
    val capabilities: Set<String> = emptySet(),
    /** Supported thinking effort levels when reported by Ollama's `thinking.values`. */
    val thinkingLevels: List<String>? = null
) {
    val supportsVision: Boolean
        get() = "vision" in capabilities

    val supportsTools: Boolean
        get() = "tools" in capabilities

    /** True if Ollama explicitly reported thinking capability or thinking levels.
      * Null when `capabilities` is empty (older Ollama versions) so callers can
      * distinguish "confirmed unsupported" from "unknown". */
    val thinkingSupport: Boolean?
        get() = when {
            "thinking" in capabilities || !thinkingLevels.isNullOrEmpty() -> true
            capabilities.isNotEmpty() -> false
            else -> null
        }

    val isEmbeddingOnly: Boolean
        get() = ("embedding" in capabilities && "completion" !in capabilities && "tools" !in capabilities) ||
            (capabilities.isEmpty() && OllamaApi.isEmbeddingModelName(name))

    /** Compact summary for `/info` and `/model discover`, e.g. `8.2B Q4_K_M`. */
    fun specSummary(): String =
        listOfNotNull(parameterSize, quantizationLevel).joinToString(" ")
}

/** One entry from Ollama's `GET /api/tags`. */
data class OllamaTagEntry(
    val name: String,
    val sizeBytes: Long = 0L,
    val family: String? = null,
    val parameterSize: String? = null,
    val quantizationLevel: String? = null,
    val modifiedAt: String? = null
) {
    val isLikelyEmbedding: Boolean
        get() = OllamaApi.isEmbeddingModelName(name)
}

/** One loaded model entry from Ollama's `GET /api/ps`. */
data class OllamaRunningModel(
    val name: String,
    val model: String,
    val sizeBytes: Long = 0L,
    val sizeVramBytes: Long = 0L,
    val contextLength: Int? = null,
    val expiresAt: String? = null,
    val parameterSize: String? = null,
    val quantizationLevel: String? = null
) {
    val vramPercent: Int?
        get() = if (sizeBytes > 0L) Math.round(sizeVramBytes * 100.0 / sizeBytes).toInt() else null
}

/** Result of a manual warmup call, including how long Ollama spent loading. */
data class OllamaWarmupResult(
    val model: String,
    val loadDurationMs: Long?,
    val totalDurationMs: Long?,
    val numCtx: Int?
)

/** Native Ollama management and metadata endpoints (`/api/show`, `/api/tags`,
  * `/api/ps`, model warmup and unload).
  *
  * Every call targets `${ClientConfig.ollamaRoot(cfg.apiBase)}/api/...` so both
  * `http://localhost:11434` and `http://localhost:11434/v1` work identically.
  */
object OllamaApi {

    private fun buildHttp(timeoutSeconds: Int): HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(timeoutSeconds.toLong()))
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

    private fun baseRequest(uri: URI, cfg: ClientConfig, timeoutSeconds: Int): HttpRequest.Builder {
        val b = HttpRequest
            .newBuilder()
            .uri(uri)
            .timeout(Duration.ofSeconds(timeoutSeconds.toLong()))
            .header("Accept", "application/json")
        cfg.apiKey?.let { k -> b.header("Authorization", "Bearer $k") }
        return b
    }

    /** Computes the capped default `num_ctx` from `/api/show` metadata and config.
      *
      * Priority:
      *   1. explicit session override
      *   2. explicit `max_input_tokens` on the model entry in `config.yaml`
      *   3. explicit `num_ctx` on the client/global `ollama:` config
      *   4. explicit `PARAMETER num_ctx` baked into the model's Modelfile
      *   5. `min(model_context_length, defaultNumCtxCap)`
      */
    fun resolveNumCtx(
        sessionOverride: Int?,
        modelMaxInput: Int?,
        ollamaCfg: OllamaConfig,
        info: OllamaModelInfo?
    ): Pair<Int?, String> = when {
        sessionOverride != null && sessionOverride > 0 ->
            sessionOverride to "session override"
        modelMaxInput != null && modelMaxInput > 0 ->
            modelMaxInput to "config max_input_tokens"
        ollamaCfg.numCtx != null && ollamaCfg.numCtx > 0 ->
            ollamaCfg.numCtx to "config num_ctx"
        info?.modelfileNumCtx != null && info.modelfileNumCtx > 0 ->
            info.modelfileNumCtx to "Modelfile num_ctx"
        info?.contextLength != null && info.contextLength > 0 -> {
            val capped = minOf(info.contextLength, ollamaCfg.defaultNumCtxCap)
            val reason =
                if (capped < info.contextLength) "capped default (model max ${info.contextLength})"
                else "model native context"
            capped to reason
        }
        else -> null to "server default"
    }

    /** Encodes a `keep_alive` value the way Ollama expects: integer numbers
      * (`0`, `-1`, `300`) as JSON numbers, durations (`"5m"`, `"30m"`) as strings. */
    fun parseKeepAlive(raw: String): JsonElement {
        val trimmed = raw.trim()
        val asLong = trimmed.toLongOrNull()
        return if (asLong != null) JsonPrimitive(asLong) else JsonPrimitive(trimmed)
    }

    /** Queries `POST /api/show` for detailed model capabilities and context length. */
    fun show(cfg: ClientConfig, model: String, timeoutSeconds: Int = 5): Outcome<OllamaModelInfo> {
        val root = ClientConfig.ollamaRoot(cfg.apiBase)
        val uri = try {
            URI.create("$root/api/show")
        } catch (e: Exception) {
            return err("bad api_base '${cfg.apiBase}': ${e.message}")
        }

        val payload = buildJsonObject { put("model", model) }.toString()
        return try {
            val req = baseRequest(uri, cfg, timeoutSeconds)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build()
            val resp = buildHttp(timeoutSeconds).send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (resp.statusCode() / 100 != 2) {
                err(OllamaErrors.friendlyHttpError(resp.statusCode(), resp.body(), model, root))
            } else {
                parseShow(model, resp.body())
            }
        } catch (e: Exception) {
            err(OllamaErrors.friendlyConnectError(root, e))
        }
    }

    fun parseShow(model: String, body: String): Outcome<OllamaModelInfo> = try {
        val obj = jsonOllama.parseToJsonElement(body).jsonObject
        val details = obj["details"] as? JsonObject
        val modelInfo = obj["model_info"] as? JsonObject

        val contextLength = modelInfo?.entries
            ?.firstOrNull { (k, _) -> k.endsWith(".context_length") || k == "context_length" }
            ?.value?.let { (it as? JsonPrimitive)?.intOrNull }
            ?.takeIf { it > 0 }

        val parametersText = (obj["parameters"] as? JsonPrimitive)?.contentOrNull
        val modelfileNumCtx = parametersText?.let { parseModelfileNumCtx(it) }

        val capabilities = (obj["capabilities"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
            ?.toSet()
            ?: emptySet()

        val thinkingLevels = (obj["thinking"] as? JsonObject)
            ?.get("values")
            ?.let { it as? JsonArray }
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
            ?.takeIf { it.isNotEmpty() }

        val families = (details?.get("families") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()

        ok(
            OllamaModelInfo(
                name = model,
                family = (details?.get("family") as? JsonPrimitive)?.contentOrNull,
                families = families,
                parameterSize = (details?.get("parameter_size") as? JsonPrimitive)?.contentOrNull,
                quantizationLevel = (details?.get("quantization_level") as? JsonPrimitive)?.contentOrNull,
                format = (details?.get("format") as? JsonPrimitive)?.contentOrNull,
                contextLength = contextLength,
                modelfileNumCtx = modelfileNumCtx,
                capabilities = capabilities,
                thinkingLevels = thinkingLevels
            )
        )
    } catch (e: Exception) {
        err("could not parse /api/show response for '$model': ${e.message ?: e::class.simpleName}")
    }

    internal fun parseModelfileNumCtx(parameters: String): Int? {
        val re = Regex("""(?im)^\s*num_ctx\s+(\d+)\s*$""")
        return re.find(parameters)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    /** Queries `GET /api/tags` for installed models with size and quant metadata. */
    fun tags(cfg: ClientConfig, timeoutSeconds: Int = 10): Outcome<List<OllamaTagEntry>> {
        val root = ClientConfig.ollamaRoot(cfg.apiBase)
        val uri = try {
            URI.create("$root/api/tags")
        } catch (e: Exception) {
            return err("bad api_base '${cfg.apiBase}': ${e.message}")
        }

        return try {
            val req = baseRequest(uri, cfg, timeoutSeconds).GET().build()
            val resp = buildHttp(timeoutSeconds).send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (resp.statusCode() / 100 != 2) {
                err("$uri returned HTTP ${resp.statusCode()}: ${resp.body().take(200)}")
            } else {
                parseTags(resp.body())
            }
        } catch (e: Exception) {
            err(OllamaErrors.friendlyConnectError(root, e))
        }
    }

    fun parseTags(body: String): Outcome<List<OllamaTagEntry>> = try {
        val root = jsonOllama.parseToJsonElement(body).jsonObject
        val arr = (root["models"] as? JsonArray) ?: JsonArray(emptyList())
        val entries = arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull
                ?: (o["model"] as? JsonPrimitive)?.contentOrNull
                ?: return@mapNotNull null
            val details = o["details"] as? JsonObject
            OllamaTagEntry(
                name = name,
                sizeBytes = (o["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                family = (details?.get("family") as? JsonPrimitive)?.contentOrNull,
                parameterSize = (details?.get("parameter_size") as? JsonPrimitive)?.contentOrNull,
                quantizationLevel = (details?.get("quantization_level") as? JsonPrimitive)?.contentOrNull,
                modifiedAt = (o["modified_at"] as? JsonPrimitive)?.contentOrNull
            )
        }
        if (entries.isEmpty()) err("the server reported no models") else ok(entries)
    } catch (e: Exception) {
        err("could not parse /api/tags response: ${e.message ?: e::class.simpleName}")
    }

    /** Queries `GET /api/ps` for models currently loaded in memory / VRAM. */
    fun ps(cfg: ClientConfig, timeoutSeconds: Int = 5): Outcome<List<OllamaRunningModel>> {
        val root = ClientConfig.ollamaRoot(cfg.apiBase)
        val uri = try {
            URI.create("$root/api/ps")
        } catch (e: Exception) {
            return err("bad api_base '${cfg.apiBase}': ${e.message}")
        }

        return try {
            val req = baseRequest(uri, cfg, timeoutSeconds).GET().build()
            val resp = buildHttp(timeoutSeconds).send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (resp.statusCode() / 100 != 2) {
                err("$uri returned HTTP ${resp.statusCode()}: ${resp.body().take(200)}")
            } else {
                parsePs(resp.body())
            }
        } catch (e: Exception) {
            err(OllamaErrors.friendlyConnectError(root, e))
        }
    }

    fun parsePs(body: String): Outcome<List<OllamaRunningModel>> = try {
        val root = jsonOllama.parseToJsonElement(body).jsonObject
        val arr = (root["models"] as? JsonArray) ?: JsonArray(emptyList())
        val entries = arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull
                ?: (o["model"] as? JsonPrimitive)?.contentOrNull
                ?: return@mapNotNull null
            val model = (o["model"] as? JsonPrimitive)?.contentOrNull ?: name
            val details = o["details"] as? JsonObject
            OllamaRunningModel(
                name = name,
                model = model,
                sizeBytes = (o["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                sizeVramBytes = (o["size_vram"] as? JsonPrimitive)?.longOrNull ?: 0L,
                contextLength = (o["context_length"] as? JsonPrimitive)?.intOrNull,
                expiresAt = (o["expires_at"] as? JsonPrimitive)?.contentOrNull,
                parameterSize = (details?.get("parameter_size") as? JsonPrimitive)?.contentOrNull,
                quantizationLevel = (details?.get("quantization_level") as? JsonPrimitive)?.contentOrNull
            )
        }
        ok(entries)
    } catch (e: Exception) {
        err("could not parse /api/ps response: ${e.message ?: e::class.simpleName}")
    }

    /** Loads a model into VRAM (and optionally primes the KV cache with the
      * system prompt) so the first user turn does not suffer a cold-load stall. */
    fun warmup(
        cfg: ClientConfig,
        model: String,
        numCtx: Int? = null,
        keepAlive: String? = null,
        systemPrompt: String? = null,
        timeoutSeconds: Int = 120
    ): Outcome<OllamaWarmupResult> {
        val root = ClientConfig.ollamaRoot(cfg.apiBase)
        val uri = try {
            URI.create("$root/api/chat")
        } catch (e: Exception) {
            return err("bad api_base '${cfg.apiBase}': ${e.message}")
        }

        val payload = buildJsonObject {
            put("model", model)
            put("stream", false)
            if (!systemPrompt.isNullOrBlank()) {
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                })
            } else {
                put("messages", buildJsonArray {})
            }
            keepAlive?.let { put("keep_alive", parseKeepAlive(it)) }
            val opts = buildJsonObject {
                numCtx?.let { put("num_ctx", it) }
                if (!systemPrompt.isNullOrBlank()) put("num_predict", 0)
            }
            if (opts.isNotEmpty()) put("options", opts)
        }.toString()

        return try {
            val req = baseRequest(uri, cfg, timeoutSeconds)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build()
            val resp = buildHttp(timeoutSeconds).send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (resp.statusCode() / 100 != 2) {
                err(OllamaErrors.friendlyHttpError(resp.statusCode(), resp.body(), model, root))
            } else {
                val obj = try { jsonOllama.parseToJsonElement(resp.body()).jsonObject } catch (_: Exception) { null }
                val loadMs = (obj?.get("load_duration") as? JsonPrimitive)?.longOrNull?.let { it / 1_000_000L }
                val totalMs = (obj?.get("total_duration") as? JsonPrimitive)?.longOrNull?.let { it / 1_000_000L }
                ok(OllamaWarmupResult(model, loadMs, totalMs, numCtx))
            }
        } catch (e: Exception) {
            err(OllamaErrors.friendlyConnectError(root, e))
        }
    }

    /** Immediately unloads a model from VRAM (`keep_alive: 0`). */
    fun unload(cfg: ClientConfig, model: String, timeoutSeconds: Int = 10): Outcome<Unit> {
        val root = ClientConfig.ollamaRoot(cfg.apiBase)
        val uri = try {
            URI.create("$root/api/chat")
        } catch (e: Exception) {
            return err("bad api_base '${cfg.apiBase}': ${e.message}")
        }

        val payload = buildJsonObject {
            put("model", model)
            put("messages", buildJsonArray {})
            put("stream", false)
            put("keep_alive", 0)
        }.toString()

        return try {
            val req = baseRequest(uri, cfg, timeoutSeconds)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build()
            val resp = buildHttp(timeoutSeconds).send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (resp.statusCode() / 100 != 2) {
                err(OllamaErrors.friendlyHttpError(resp.statusCode(), resp.body(), model, root))
            } else {
                ok(Unit)
            }
        } catch (e: Exception) {
            err(OllamaErrors.friendlyConnectError(root, e))
        }
    }

    private val EmbeddingPatterns = listOf(
        "embed",
        "bge-",
        "bge:",
        "all-minilm",
        "e5-",
        "gte-",
        "rerank"
    )

    /** Heuristic for filtering embedding-only models out of chat discovery lists. */
    fun isEmbeddingModelName(name: String): Boolean {
        val lower = name.trim().lowercase()
        return EmbeddingPatterns.any { p -> lower.contains(p) }
    }

    /** Human-readable byte count (`4.7 GB`, `512 MB`). */
    fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000L -> "%.0f KB".format(bytes / 1_000.0)
        else -> "$bytes B"
    }
}

/** Classifies Ollama HTTP/network failures into actionable recovery paths and
  * human-readable hints. */
object OllamaErrors {

    fun isContextOverflow(e: ChatFailure): Boolean =
        isContextOverflowBody(e.status, e.body) || isContextOverflowBody(e.status, e.message ?: "")

    fun isContextOverflowBody(status: Int, text: String): Boolean {
        if (status !in listOf(400, 413, 500)) return false
        val lower = text.lowercase()
        return lower.contains("exceeds the available context size") ||
            lower.contains("context length exceeded") ||
            lower.contains("exceeds context") ||
            lower.contains("prompt is too long") ||
            lower.contains("too many tokens") ||
            lower.contains("input is too long") ||
            (lower.contains("context") && lower.contains("truncate"))
    }

    fun isUnsupportedTruncate(e: ChatFailure): Boolean {
        if (e.status != 400) return false
        val lower = (e.body + " " + (e.message ?: "")).lowercase()
        return lower.contains("unknown field") && lower.contains("truncate")
    }

    fun isUnsupportedThink(e: ChatFailure): Boolean {
        if (e.status != 400) return false
        val lower = (e.body + " " + (e.message ?: "")).lowercase()
        return lower.contains("does not support thinking") ||
            (lower.contains("unknown field") && lower.contains("think"))
    }

    fun isUnsupportedThinkLevel(e: ChatFailure): Boolean {
        if (e.status != 400) return false
        val lower = (e.body + " " + (e.message ?: "")).lowercase()
        return (lower.contains("think") && lower.contains("cannot unmarshal string")) ||
            (lower.contains("think") && lower.contains("not supported")) ||
            (lower.contains("invalid") && lower.contains("think"))
    }

    fun isModelNotFound(status: Int, body: String): Boolean {
        val lower = body.lowercase()
        return (lower.contains("model") &&
            (lower.contains("not found") || lower.contains("does not exist"))) ||
            lower.contains("try pulling it first") ||
            lower.contains("model_not_found")
    }

    /** True when an HTTP error from `/api/chat` indicates the server does not
      * implement Ollama's native `/api/chat` route at all (for example an
      * OpenAI-compatible server such as Muse Inference, vLLM, or llama.cpp
      * listening on port 11434), rather than a real Ollama server reporting
      * that the requested model is not installed. */
    fun isUnsupportedNativeEndpoint(status: Int, body: String): Boolean {
        if (status != 404 && status != 405 && status != 501) return false
        return !isModelNotFound(status, body)
    }

    fun isUnsupportedNativeEndpoint(e: ChatFailure): Boolean =
        isUnsupportedNativeEndpoint(e.status, e.body)

    fun friendlyHttpError(status: Int, body: String, model: String, root: String): String {
        val base = ChatFailure(status, body).message ?: "HTTP $status"
        return when {
            isModelNotFound(status, body) ->
                "$base — model '$model' is not installed on $root. Try: ollama pull $model"
            isContextOverflowBody(status, body) ->
                "$base — raise the window with '/ollama context <n>' or run '/compact'"
            else -> base
        }
    }

    fun friendlyConnectError(root: String, e: Exception): String {
        val why = e.message?.takeIf { it.isNotEmpty() } ?: e::class.simpleName ?: "error"
        val hint =
            if (root.contains("localhost") || root.contains("127.0.0.1"))
                " (is Ollama running? Try: ollama serve)"
            else ""
        return "could not reach $root: $why$hint"
    }
}
