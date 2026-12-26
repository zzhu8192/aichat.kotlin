// Scala's `case class X` + `object X` is a class and its companion. Kotlin
// forbids two top-level declarations sharing a name: the companion must be
// declared INSIDE the class. Call sites are unchanged either way.
package kotllm.config

import kotllm.*
import kotllm.util.Conf

/** One entry of the models: list under a client. */
data class ModelConfig(
    val name: String,
    val maxInputTokens: Int? = null,
    val maxOutputTokens: Int? = null,
    val supportsVision: Boolean = false,
    val supportsFunctionCalling: Boolean = false
) {
    companion object {

      /** A model the config never declared. The gateway is the authority on which
        * names are valid, so an undeclared name is passed through rather than
        * rejected; we just have no context window or capability hints for it.
        */
      fun synthetic(name: String): ModelConfig =
        ModelConfig(name, supportsVision = false, supportsFunctionCalling = true)

      fun from(c: Conf): ModelConfig? = c.str("name")?.let { name ->
        ModelConfig(
          name = name,
          maxInputTokens = c.int("max_input_tokens"),
          maxOutputTokens = c.int("max_output_tokens"),
          supportsVision = c.bool("supports_vision") ?: false,
          supportsFunctionCalling = c.bool("supports_function_calling") ?: false
        )
      }
    }
}


/** Settings specific to Ollama endpoints (`Provider.Ollama`).
  *
  * Ignored by Databricks, Azure Foundry, and generic OpenAI-compatible clients.
  * Can be declared under a top-level `ollama:` block in `config.yaml` and
  * overridden per client (either flat or inside a nested `ollama:` / `extra:`
  * mapping).
  */
data class OllamaConfig(
    /** Use Ollama's native `/api/chat` transport (true, default) or fall back
      * to the OpenAI-compatible `/v1/chat/completions` surface (false). */
    val nativeApi: Boolean = true,
    /** Explicit context window (`options.num_ctx`), or null to use the model's
      * `max_input_tokens` or a capped `/api/show` default. */
    val numCtx: Int? = null,
    /** Upper cap applied when auto-sizing `num_ctx` from `/api/show`. Keeps
      * 128k–256k models from OOMing VRAM by default while beating Ollama's
      * 2k/4k server fallback. */
    val defaultNumCtxCap: Int = DefaultNumCtxCap,
    /** Send `"truncate": false` on `/api/chat` so Ollama reports context
      * overflows instead of silently dropping history, letting kotllm compact
      * and retry. */
    val noTruncate: Boolean = true,
    /** How long Ollama keeps the model loaded in memory (`"5m"`, `"30m"`,
      * `"-1"`, `"0"`). Null omits the field and uses Ollama's server default. */
    val keepAlive: String? = null,
    /** Preload the active model in the background on interactive REPL startup
      * and `/model` switch. */
    val warmup: Boolean = true,
    /** Unload the previous Ollama model (`keep_alive: 0`) when switching away
      * with `/model`. */
    val unloadOnSwap: Boolean = false,
    /** Unload the active Ollama model (`keep_alive: 0`) when closing the
      * session. */
    val unloadOnExit: Boolean = false
) {
    companion object {
        const val DefaultNumCtxCap: Int = 32768
        val default: OllamaConfig = OllamaConfig()

        fun parseApiMode(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
            "native", "ollama", "chat", "/api/chat" -> true
            "openai", "v1", "/v1", "compat", "openai-compatible" -> false
            else -> null
        }

        /** Parses per-client overrides, checking `ollama:`, `extra:`, and flat
          * keys on the client entry in that order. */
        fun fromClient(c: Conf, fallback: OllamaConfig = default): OllamaConfig {
            val sub = c.sub("ollama")
            val extra = c.sub("extra")
            val layers = listOfNotNull(sub, extra, c)
            return parseLayers(layers, fallback, allowFlatTruncate = true)
        }

        /** Parses top-level defaults from `ollama:` or `ollama_*` keys. */
        fun fromTopLevel(c: Conf): OllamaConfig {
            val sub = c.sub("ollama")
            val fromSub = if (sub != null) parseLayers(listOf(sub), default, allowFlatTruncate = true) else default
            val native = c.bool("ollama_native_api")
                ?: parseApiMode(c.str("ollama_api"))
                ?: fromSub.nativeApi
            val numCtx = c.int("ollama_num_ctx")?.takeIf { it > 0 } ?: fromSub.numCtx
            val cap = c.int("ollama_num_ctx_cap")?.takeIf { it > 0 }
                ?: c.int("ollama_default_num_ctx_cap")?.takeIf { it > 0 }
                ?: fromSub.defaultNumCtxCap
            val noTruncate = c.bool("ollama_no_truncate")
                ?: c.bool("ollama_truncate")?.let { !it }
                ?: fromSub.noTruncate
            val keepAlive = c.str("ollama_keep_alive")?.trim()?.takeIf { it.isNotEmpty() } ?: fromSub.keepAlive
            val warmup = c.bool("ollama_warmup") ?: c.bool("ollama_preload") ?: fromSub.warmup
            val unloadOnSwap = c.bool("ollama_unload_on_swap") ?: fromSub.unloadOnSwap
            val unloadOnExit = c.bool("ollama_unload_on_exit") ?: fromSub.unloadOnExit
            return OllamaConfig(
                nativeApi = native,
                numCtx = numCtx,
                defaultNumCtxCap = cap,
                noTruncate = noTruncate,
                keepAlive = keepAlive,
                warmup = warmup,
                unloadOnSwap = unloadOnSwap,
                unloadOnExit = unloadOnExit
            )
        }

        private fun parseLayers(
            layers: List<Conf>,
            fallback: OllamaConfig,
            allowFlatTruncate: Boolean
        ): OllamaConfig {
            fun firstBool(vararg keys: String): Boolean? =
                layers.firstNotNullOfOrNull { m -> keys.firstNotNullOfOrNull { k -> m.bool(k) } }

            fun firstInt(vararg keys: String): Int? =
                layers.firstNotNullOfOrNull { m -> keys.firstNotNullOfOrNull { k -> m.int(k)?.takeIf { it > 0 } } }

            fun firstStr(vararg keys: String): String? =
                layers.firstNotNullOfOrNull { m ->
                    keys.firstNotNullOfOrNull { k -> m.str(k)?.trim()?.takeIf { it.isNotEmpty() } }
                }

            val nativeApi = firstBool("native_api", "ollama_native_api")
                ?: parseApiMode(firstStr("api", "ollama_api"))
                ?: fallback.nativeApi
            val numCtx = firstInt("num_ctx", "ollama_num_ctx") ?: fallback.numCtx
            val cap = firstInt("default_num_ctx_cap", "num_ctx_cap", "ollama_num_ctx_cap")
                ?: fallback.defaultNumCtxCap
            val noTruncate = firstBool("no_truncate", "ollama_no_truncate")
                ?: (if (allowFlatTruncate) firstBool("truncate", "ollama_truncate")?.let { !it } else null)
                ?: fallback.noTruncate
            val keepAlive = firstStr("keep_alive", "ollama_keep_alive") ?: fallback.keepAlive
            val warmup = firstBool("warmup", "preload", "ollama_warmup", "ollama_preload") ?: fallback.warmup
            val unloadOnSwap = firstBool("unload_on_swap", "ollama_unload_on_swap") ?: fallback.unloadOnSwap
            val unloadOnExit = firstBool("unload_on_exit", "ollama_unload_on_exit") ?: fallback.unloadOnExit

            return OllamaConfig(
                nativeApi = nativeApi,
                numCtx = numCtx,
                defaultNumCtxCap = cap,
                noTruncate = noTruncate,
                keepAlive = keepAlive,
                warmup = warmup,
                unloadOnSwap = unloadOnSwap,
                unloadOnExit = unloadOnExit
            )
        }
    }
}


/** One entry of the top-level clients: list.
  *
  * type in YAML becomes kind here. Recognised kinds:
  *   - openai-compatible / databricks - the Databricks AI Gateway and any
  *     plain OpenAI-compatible server. Both route to the same client.
  *   - azure-foundry - Azure AI Foundry.
  *   - ollama - a local (or remote) Ollama server. Uses Ollama's native
  *     `/api/chat` surface by default (unlocking `num_ctx`, `truncate: false`,
  *     native `think`, `keep_alive`, and timing telemetry), with `native_api: false`
  *     (or `api: openai`) available to fall back to `/v1/chat/completions`.
  */
data class ClientConfig(
    val kind: String,
    val name: String? = null,
    val apiBase: String,
    val apiKey: String? = null,
    val models: List<ModelConfig>,
    val connectTimeoutSeconds: Int? = null,
    val readTimeoutSeconds: Int? = null,
    val rateLimit: RateLimitConfig? = null,
    val apiVersion: String? = null,
    val ollama: OllamaConfig = OllamaConfig.default
) {

  /** How this client is addressed in a client:model model id. */
  fun id(): String = name ?: kind

  fun model(name: String): ModelConfig? = models.find { it.name == name }

    companion object {

      /** Ollama's default, so an ollama client needs no api_base at all. The
        * appeal of that server is that it needs no setup, and making the user look
        * up a port number they never chose is setup.
        */
      const val OllamaDefaultBase = "http://localhost:11434/v1"

      /** Ollama serves the OpenAI API under /v1, but its own documentation and
        * every example show the bare host - so that is what people paste, and the
        * request then goes to /chat/completions at the root and 404s with nothing
        * explaining why.
        *
        * Appending the suffix is safe because it is only done for a client already
        * identified as Ollama, and only when no version segment is present: a base
        * ending in /v1, or a deliberate /v1beta, is left exactly as written.
        */
      fun normaliseOllamaBase(apiBase: String): String {
        val trimmed = apiBase.replace(Regex("/+$"), "")
        val last = trimmed.reversed().takeWhile { it != '/' }.reversed()
        return if (last.matches(Regex("v[0-9].*"))) trimmed else "$trimmed/v1"
      }

      /** Strips `/v1`, `/v1beta`, `/api`, or `/api/chat` from an Ollama base URL
        * so native endpoints (`/api/chat`, `/api/show`, `/api/tags`, `/api/ps`)
        * work whether the user configured `http://host:11434` or `http://host:11434/v1`.
        */
      fun ollamaRoot(apiBase: String): String {
        val trimmed = apiBase.trim().replace(Regex("/+$"), "")
        return trimmed.replace(Regex("(?i)(/api(/chat)?|/v[0-9][^/]*)$"), "")
      }

      /** Builds a normalised Ollama base URL from an `OLLAMA_HOST` value
        * (`192.168.1.20:11434`, `http://host:11434`, `:11434`, `0.0.0.0:11434`,
        * or bare hostname), falling back to [OllamaDefaultBase] when blank.
        */
      fun ollamaBaseFromHost(host: String?): String {
        val raw = host?.trim()?.takeIf { it.isNotEmpty() } ?: return OllamaDefaultBase
        val noTrail = raw.replace(Regex("/+$"), "")
        val withScheme = when {
          noTrail.contains("://") ->
            noTrail
              .replace(Regex("://0\\.0\\.0\\.0(?=:|$|/)"), "://127.0.0.1")
          noTrail.startsWith(":") -> "http://localhost$noTrail"
          noTrail.startsWith("0.0.0.0:") -> "http://127.0.0.1:${noTrail.removePrefix("0.0.0.0:")}"
          noTrail == "0.0.0.0" -> "http://127.0.0.1:11434"
          noTrail.startsWith("[") -> {
            val close = noTrail.indexOf(']')
            if (close > 0 && close + 1 < noTrail.length && noTrail[close + 1] == ':') "http://$noTrail"
            else "http://$noTrail:11434"
          }
          noTrail.contains(":") -> "http://$noTrail"
          else -> "http://$noTrail:11434"
        }
        return normaliseOllamaBase(withScheme)
      }

      fun from(
        c: Conf,
        defaultOllama: OllamaConfig = OllamaConfig.default,
        env: Map<String, String> = System.getenv()
      ): Outcome<ClientConfig> {
        val rawKind = c.str("type")
        val kind = rawKind ?: "openai-compatible"
        val normKind = kind.trim().lowercase()
        val name = c.str("name")
        // An explicit `type: openai-compatible` / `type: openai` on port 11434
        // (e.g. Muse Inference, vLLM, or llama.cpp running on Ollama's port)
        // defaults to the OpenAI `/v1/chat/completions` surface unless the
        // client explicitly opts into `native_api: true` / `api: native`.
        val explicitOpenAi =
          rawKind != null && (normKind == "openai-compatible" || normKind == "openai")
        val isOllama =
          normKind == "ollama" ||
            c.str("api_base")?.contains(":11434") == true

        val resolvedBase = c.str("api_base") ?: if (isOllama) ollamaBaseFromHost(env["OLLAMA_HOST"]) else null
        return when (resolvedBase) {
          null ->
            err("client '${name ?: kind}' is missing required key 'api_base'")
          else -> {
            val extra = c.sub("extra") ?: Conf.empty
            val ollamaFallback =
              if (explicitOpenAi) defaultOllama.copy(nativeApi = false) else defaultOllama
            ok(
              ClientConfig(
                kind = kind,
                name = name,
                // A trailing slash here would produce //chat/completions, which
                // some gateways 404 on. Normalise once, at the edge.
                apiBase =
                  if (isOllama) normaliseOllamaBase(resolvedBase) else resolvedBase.replace(Regex("/+$"), ""),
                apiKey = c.str("api_key"),
                models = c.subs("models").mapNotNull { ModelConfig.from(it) },
                connectTimeoutSeconds = extra.int("connect_timeout") ?: c.int("connect_timeout"),
                readTimeoutSeconds = extra.int("read_timeout") ?: c.int("read_timeout"),
                rateLimit = RateLimitConfig.from(c, "rate_limit"),
                apiVersion = extra.str("api_version") ?: c.str("api_version"),
                ollama = OllamaConfig.fromClient(c, ollamaFallback)
              )
            )
          }
        }
      }
    }
}


/** A fully resolved target: which endpoint to call, and with which model name. */
data class ModelTarget(val client: ClientConfig, val model: ModelConfig) {
  fun id(): String = "${client.id()}:${model.name}"
}
