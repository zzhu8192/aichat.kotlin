package kotllm.client

import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

import kotllm.*
import kotllm.config.ClientConfig
import kotllm.config.Config
import kotllm.config.ModelConfig
import kotllm.config.ModelTarget
import kotllm.config.OllamaConfig
import kotllm.config.ReasoningEffort
import kotllm.config.Session
import kotllm.repl.Commands
import kotllm.repl.Status
import kotllm.util.Yaml

/** End-to-end coverage of native Ollama features:
  *
  *  1. Native `/api/chat` transport (blocking + NDJSON streaming) & opt-out to `/v1`
  *  2. `/api/show`, `/api/tags` (embedding filtering), `/api/ps` metadata & VRAM inspection
  *  3. Explicit per-request `num_ctx` with capped default
  *  4. Overflow protection (`truncate: false`) + automatic compaction recovery
  *  5. Native `think` control mapped from `/think` with adaptive 400 fallback
  *  6. Residency (`keep_alive`), warmup, and unload (manual + `unload_on_exit`)
  *  7. Native timing telemetry (`load_duration`, `prompt_eval_duration`, `eval_duration`)
  *  8. `OLLAMA_HOST`, empty/incomplete response warnings, friendly error hints, `/ollama` commands
  */
class OllamaNativeTest {

    private fun <A> withMockOllama(
        handler: (path: String, reqBody: String) -> Pair<Int, String>,
        block: (rootUrl: String, seen: List<Pair<String, String>>) -> A
    ): A {
        val seen = CopyOnWriteArrayList<Pair<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            seen.add(path to body)
            val (status, respBody) = handler(path, body)
            val bytes = respBody.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.write(bytes)
            ex.close()
        }
        server.start()
        return try {
            block("http://127.0.0.1:${server.address.port}", seen)
        } finally {
            server.stop(0)
        }
    }

    private fun isolatedConfig(yaml: String): Config =
        TestIsolation.isolate(Config.fromConf(Yaml.loadString(yaml)))

    // ---- 1. Config, OLLAMA_HOST, and root URL normalisation ----------------

    @Test fun `OLLAMA_HOST is honoured when api_base is omitted`() {
        ClientConfig.ollamaBaseFromHost(null) shouldBe "http://localhost:11434/v1"
        ClientConfig.ollamaBaseFromHost("") shouldBe "http://localhost:11434/v1"
        ClientConfig.ollamaBaseFromHost("192.168.1.20:11434") shouldBe "http://192.168.1.20:11434/v1"
        ClientConfig.ollamaBaseFromHost("http://gpubox:11434/") shouldBe "http://gpubox:11434/v1"
        ClientConfig.ollamaBaseFromHost("https://ollama.lan") shouldBe "https://ollama.lan/v1"
        ClientConfig.ollamaBaseFromHost(":11434") shouldBe "http://localhost:11434/v1"
        ClientConfig.ollamaBaseFromHost("0.0.0.0:11434") shouldBe "http://127.0.0.1:11434/v1"
        ClientConfig.ollamaBaseFromHost("mybox") shouldBe "http://mybox:11434/v1"

        val cfg = ClientConfig.from(
            Yaml.loadString("type: ollama\nname: remote\n"),
            env = mapOf("OLLAMA_HOST" to "10.0.0.5:11434")
        ).orNull()!!
        cfg.apiBase shouldBe "http://10.0.0.5:11434/v1"
    }

    @Test fun `ollamaRoot strips version and api suffixes cleanly`() {
        ClientConfig.ollamaRoot("http://localhost:11434/v1") shouldBe "http://localhost:11434"
        ClientConfig.ollamaRoot("http://localhost:11434/v1/") shouldBe "http://localhost:11434"
        ClientConfig.ollamaRoot("http://localhost:11434/v1beta") shouldBe "http://localhost:11434"
        ClientConfig.ollamaRoot("http://localhost:11434/api/chat") shouldBe "http://localhost:11434"
        ClientConfig.ollamaRoot("http://localhost:11434") shouldBe "http://localhost:11434"
    }

    @Test fun `OllamaConfig parses top-level defaults and per-client overrides`() {
        val cfg = Config.fromConf(Yaml.loadString(
            """ollama:
              |  native_api: true
              |  default_num_ctx_cap: 16384
              |  keep_alive: 30m
              |  warmup: false
              |  unload_on_exit: true
              |clients:
              |- type: ollama
              |  name: default-local
              |- type: ollama
              |  name: custom-local
              |  api_base: http://gpu:11434
              |  ollama:
              |    api: openai
              |    num_ctx: 65536
              |    truncate: true
              |    unload_on_swap: true
              |""".trimMargin()
        ))

        val c1 = cfg.clients.first { it.id() == "default-local" }.ollama
        c1.nativeApi shouldBe true
        c1.defaultNumCtxCap shouldBe 16384
        c1.keepAlive shouldBe "30m"
        c1.warmup shouldBe false
        c1.unloadOnExit shouldBe true
        c1.noTruncate shouldBe true

        val c2 = cfg.clients.first { it.id() == "custom-local" }.ollama
        c2.nativeApi shouldBe false
        c2.numCtx shouldBe 65536
        c2.noTruncate shouldBe false
        c2.unloadOnSwap shouldBe true
        c2.keepAlive shouldBe "30m" // inherited from top-level
    }

    // ---- 2. /api/show, /api/tags, /api/ps parsing & capped num_ctx ---------

    @Test fun `parseShow extracts context_length, modelfile num_ctx, capabilities and thinking levels`() {
        val showJson = """{
          "details": {
            "family": "qwen3",
            "families": ["qwen3"],
            "parameter_size": "8.2B",
            "quantization_level": "Q4_K_M",
            "format": "gguf"
          },
          "model_info": {
            "general.architecture": "qwen3",
            "qwen3.context_length": 131072
          },
          "parameters": "temperature 0.6\nnum_ctx 24576\n",
          "capabilities": ["completion", "tools", "thinking", "vision"],
          "thinking": {
            "values": ["low", "medium", "high"],
            "default": "medium"
          }
        }"""
        val info = OllamaApi.parseShow("qwen3:8b", showJson).orNull()!!
        info.family shouldBe "qwen3"
        info.parameterSize shouldBe "8.2B"
        info.quantizationLevel shouldBe "Q4_K_M"
        info.contextLength shouldBe 131072
        info.modelfileNumCtx shouldBe 24576
        info.supportsVision shouldBe true
        info.supportsTools shouldBe true
        info.thinkingSupport shouldBe true
        info.thinkingLevels shouldBe listOf("low", "medium", "high")
        info.isEmbeddingOnly shouldBe false
    }

    @Test fun `resolveNumCtx applies capped default and respects priority order`() {
        val large = OllamaModelInfo("qwen3:32b", contextLength = 131072)
        val small = OllamaModelInfo("llama3:8b", contextLength = 8192)
        val withModelfile = OllamaModelInfo("custom", contextLength = 131072, modelfileNumCtx = 24576)

        // Capped default beats 131k OOM while leaving 8k intact.
        OllamaApi.resolveNumCtx(null, null, OllamaConfig.default, large).first shouldBe 32768
        OllamaApi.resolveNumCtx(null, null, OllamaConfig.default, small).first shouldBe 8192
        // Modelfile num_ctx respected when no config/session override.
        OllamaApi.resolveNumCtx(null, null, OllamaConfig.default, withModelfile).first shouldBe 24576
        // Config num_ctx overrides Modelfile.
        OllamaApi.resolveNumCtx(null, null, OllamaConfig(numCtx = 16384), withModelfile).first shouldBe 16384
        // Model max_input_tokens overrides client num_ctx.
        OllamaApi.resolveNumCtx(null, 40960, OllamaConfig(numCtx = 16384), large).first shouldBe 40960
        // Session override beats everything.
        OllamaApi.resolveNumCtx(65536, 40960, OllamaConfig(numCtx = 16384), large).first shouldBe 65536
    }

    @Test fun `parseTags and embedding model filtering work`() {
        val body = """{"models":[
          {"name":"qwen3:8b","size":4900000000,"details":{"parameter_size":"8.2B","quantization_level":"Q4_K_M"}},
          {"name":"nomic-embed-text:latest","size":274000000,"details":{"parameter_size":"137M"}}
        ]}"""
        val tags = OllamaApi.parseTags(body).orNull()!!
        tags.size shouldBe 2
        tags[0].isLikelyEmbedding shouldBe false
        tags[1].isLikelyEmbedding shouldBe true
    }

    @Test fun `parsePs extracts VRAM usage, context and expiry`() {
        val body = """{"models":[
          {"name":"qwen3:8b","model":"qwen3:8b","size":5000000000,"size_vram":4000000000,
           "context_length":32768,"expires_at":"2026-12-25T22:00:00Z"}
        ]}"""
        val ps = OllamaApi.parsePs(body).orNull()!!
        ps.size shouldBe 1
        ps[0].vramPercent shouldBe 80
        ps[0].contextLength shouldBe 32768
    }

    // ---- 3. Native /api/chat encoding & NDJSON streaming -------------------

    @Test fun `native encodeRequest carries num_ctx, truncate false, keep_alive, think, raw base64 images and JSON tool args`() {
        val imgMsg = Message.user("what is this?", listOf(Part.Image("data:image/png;base64,iVBORw0KGgo=")))
        val assistantCall = Message("assistant", emptyList(), listOf(ToolCall("c1", "read", """{"path":"a.kt"}""")))
        val toolMsg = Message.tool("c1", "contents")

        val req = ChatRequest(
            model = "gpt-oss:20b",
            messages = listOf(imgMsg, assistantCall, toolMsg),
            temperature = 0.2,
            maxTokens = 512,
            stream = true,
            reasoningEffort = "low",
            numCtx = 32768,
            keepAlive = "30m",
            noTruncate = true,
            thinkSupported = true,
            thinkLevels = listOf("low", "medium", "high")
        )

        val wire = OllamaClient.encodeRequest(req)
        wire["truncate"]!!.jsonPrimitive.boolean shouldBe false
        wire["keep_alive"]!!.jsonPrimitive.content shouldBe "30m"
        wire["think"]!!.jsonPrimitive.content shouldBe "low"
        wire["options"]!!.jsonObject["num_ctx"]!!.jsonPrimitive.int shouldBe 32768
        wire["options"]!!.jsonObject["num_predict"]!!.jsonPrimitive.int shouldBe 512

        val msgs = wire["messages"]!!.jsonArray
        msgs[0].jsonObject["images"]!!.jsonArray[0].jsonPrimitive.content shouldBe "iVBORw0KGgo="
        val encodedCallArgs = msgs[1].jsonObject["tool_calls"]!!.jsonArray[0]
            .jsonObject["function"]!!.jsonObject["arguments"]!!.jsonObject
        encodedCallArgs["path"]!!.jsonPrimitive.content shouldBe "a.kt"

        // Off maps to boolean false; numeric keep_alive encodes as JSON number.
        val offWire = OllamaClient.encodeRequest(req.copy(reasoningEffort = "none", keepAlive = "-1"))
        offWire["think"]!!.jsonPrimitive.boolean shouldBe false
        offWire["keep_alive"]!!.jsonPrimitive.long shouldBe -1L

        // Confirmed non-thinking model omits think.
        val noThinkWire = OllamaClient.encodeRequest(req.copy(thinkSupported = false))
        noThinkWire.containsKey("think") shouldBe false
    }

    @Test fun `NDJSON stream decodes thinking, text, multi-chunk tool calls and native timing telemetry`() {
        val ndjson = listOf(
            """{"model":"qwen3:8b","message":{"role":"assistant","content":"","thinking":"step 1"},"done":false}""",
            """{"model":"qwen3:8b","message":{"role":"assistant","content":"hello "},"done":false}""",
            """{"model":"qwen3:8b","message":{"role":"assistant","content":"world","tool_calls":[{"function":{"name":"ls","arguments":{"path":"."}}}]},"done":false}""",
            """{"model":"qwen3:8b","message":{"role":"assistant","content":"","tool_calls":[{"function":{"name":"read","arguments":{"path":"a.kt"}}}]},"done":false}""",
            """{"model":"qwen3:8b","message":{"role":"assistant","content":""},"done":true,"done_reason":"stop","total_duration":2500000000,"load_duration":500000000,"prompt_eval_count":200,"prompt_eval_duration":400000000,"eval_count":100,"eval_duration":1000000000}"""
        ).joinToString("\n") + "\n"

        withMockOllama({ path, _ ->
            if (path == "/api/chat") 200 to ndjson else 404 to "{}"
        }) { root, _ ->
            val cfg = isolatedConfig("model: qwen3:8b\nmax_retries: 0\nclients:\n- type: ollama\n  name: local\n  api_base: $root\n")
            val client = OllamaClient(cfg.clients.first(), cfg)
            val events = mutableListOf<StreamEvent>()
            val resp = client.chatStream(ChatRequest("qwen3:8b", listOf(Message.user("hi"))), onEvent = { events.add(it) })

            resp.reasoning shouldBe "step 1"
            resp.text shouldBe "hello world"
            resp.toolCalls.size shouldBe 2
            resp.toolCalls[0].name shouldBe "ls"
            resp.toolCalls[1].name shouldBe "read"
            resp.toolCalls[0].id shouldNotBe resp.toolCalls[1].id
            resp.incomplete shouldBe false
            resp.usage?.promptTokens shouldBe 200
            resp.usage?.completionTokens shouldBe 100
            resp.usage?.timing?.loadDurationMs shouldBe 500L
            resp.usage?.timing?.promptEvalDurationMs shouldBe 400L
            resp.usage?.timing?.evalDurationMs shouldBe 1000L
        }
    }

    @Test fun `NDJSON stream without terminal done marker is flagged incomplete`() {
        val cutStream = """{"model":"qwen3:8b","message":{"role":"assistant","content":"partial"},"done":false}""" + "\n"
        withMockOllama({ _, _ -> 200 to cutStream }) { root, _ ->
            val cfg = isolatedConfig("model: qwen3:8b\nmax_retries: 0\nclients:\n- type: ollama\n  name: local\n  api_base: $root\n")
            val resp = OllamaClient(cfg.clients.first(), cfg)
                .chatStream(ChatRequest("qwen3:8b", listOf(Message.user("hi"))), onEvent = {})
            resp.text shouldBe "partial"
            resp.incomplete shouldBe true
        }
    }

    // ---- 4. Adaptive 400 fallbacks (truncate & think) ----------------------

    @Test fun `client degrades gracefully when server rejects truncate or string think level`() {
        val calls = AtomicInteger(0)
        withMockOllama({ _, body ->
            val n = calls.incrementAndGet()
            val obj = Json.parseToJsonElement(body).jsonObject
            when {
                obj.containsKey("truncate") ->
                    400 to """{"error":"json: unknown field \"truncate\""}"""
                obj["think"]?.jsonPrimitive?.isString == true ->
                    400 to """{"error":"json: cannot unmarshal string into Go struct field ChatRequest.think of type bool"}"""
                else ->
                    200 to """{"model":"qwen3:8b","message":{"role":"assistant","content":"ok-$n"},"done":true,"done_reason":"stop","prompt_eval_count":10,"eval_count":5}"""
            }
        }) { root, seen ->
            val cfg = isolatedConfig("model: qwen3:8b\nmax_retries: 0\nclients:\n- type: ollama\n  name: local\n  api_base: $root\n")
            val client = OllamaClient(cfg.clients.first(), cfg)
            val resp = client.chat(
                ChatRequest(
                    model = "qwen3:8b",
                    messages = listOf(Message.user("hi")),
                    reasoningEffort = "high",
                    noTruncate = true,
                    thinkSupported = true,
                    thinkLevels = listOf("low", "medium", "high")
                )
            )
            resp.text shouldBe "ok-3"
            seen.size shouldBe 3
            val finalReq = Json.parseToJsonElement(seen.last().second).jsonObject
            finalReq.containsKey("truncate") shouldBe false
            finalReq["think"]!!.jsonPrimitive.boolean shouldBe true
        }
    }

    // ---- 5. Runner integration: capped num_ctx, vision, overflow auto-compact, telemetry ----

    @Test fun `Runner populates capped num_ctx and vision from api show and exposes native status telemetry`() {
        val showBody = """{
          "details":{"family":"gemma3","parameter_size":"12B","quantization_level":"Q4_K_M"},
          "model_info":{"gemma3.context_length":131072},
          "capabilities":["completion","vision","tools"]
        }"""
        val chatBody = """{"model":"gemma3:12b","message":{"role":"assistant","content":"I see a cat"},"done":true,"done_reason":"stop","load_duration":800000000,"prompt_eval_count":300,"prompt_eval_duration":500000000,"eval_count":50,"eval_duration":500000000}"""

        withMockOllama({ path, _ ->
            when (path) {
                "/api/show" -> 200 to showBody
                "/api/chat" -> 200 to chatBody
                else -> 404 to "{}"
            }
        }) { root, seen ->
            val cfg = isolatedConfig(
                """model: gemma3:12b
                  |stream: false
                  |max_retries: 0
                  |clients:
                  |- type: ollama
                  |  name: local
                  |  api_base: $root
                  |""".trimMargin()
            )
            val runner = Runner.build(cfg, null, null, interactive = false).orNull()!!
            runner.setQuiet(true)

            val res = runner.ask("describe", images = listOf(Part.Image("data:image/png;base64,AAAA")))
            res.isOk shouldBe true
            res.orNull()!!.text shouldBe "I see a cat"

            // /api/show ran and unlocked both capped num_ctx (32768) and vision!
            runner.effectiveMaxInputTokens shouldBe 32768
            runner.effectiveSupportsVision shouldBe true

            val chatCall = seen.first { it.first == "/api/chat" }.second
            val chatJson = Json.parseToJsonElement(chatCall).jsonObject
            chatJson["options"]!!.jsonObject["num_ctx"]!!.jsonPrimitive.int shouldBe 32768
            chatJson["truncate"]!!.jsonPrimitive.boolean shouldBe false
            val userMsg = chatJson["messages"]!!.jsonArray.last().jsonObject
            userMsg["images"]!!.jsonArray[0].jsonPrimitive.content shouldBe "AAAA"

            // /status displays native throughput, prompt eval speed and model load time.
            val status = Status.render(runner)
            status shouldContain "32,768"
            status shouldContain "native eval"
            status shouldContain "prompt eval"
            status shouldContain "model load"

            // --dry-run serialises the native /api/chat payload.
            val dry = runner.dryRun("check")
            dry shouldContain "\"num_ctx\": 32768"
            dry shouldContain "\"truncate\": false"
        }
    }

    @Test fun `Runner recovers from Ollama context overflow by compacting and retrying once`() {
        val chatAttempts = AtomicInteger(0)
        val showBody = """{"model_info":{"llama.context_length":16384},"capabilities":["completion"]}"""

        withMockOllama({ path, body ->
            when (path) {
                "/api/show" -> 200 to showBody
                "/api/chat" -> {
                    val obj = Json.parseToJsonElement(body).jsonObject
                    val isSummariser = obj["truncate"] == null
                    if (isSummariser) {
                        200 to """{"model":"m","message":{"role":"assistant","content":"short summary"},"done":true,"prompt_eval_count":50,"eval_count":10}"""
                    } else if (chatAttempts.incrementAndGet() == 1) {
                        400 to """{"error":"request (17000 tokens) exceeds the available context size (16384 tokens)"}"""
                    } else {
                        200 to """{"model":"m","message":{"role":"assistant","content":"recovered!"},"done":true,"prompt_eval_count":200,"eval_count":12}"""
                    }
                }
                else -> 404 to "{}"
            }
        }) { root, _ ->
            val cfg = isolatedConfig(
                """model: m
                  |stream: false
                  |max_retries: 0
                  |compact_enabled: true
                  |compact_threshold_percent: 99
                  |compact_keep_recent: 1
                  |compact_min_head: 2
                  |clients:
                  |- type: ollama
                  |  name: local
                  |  api_base: $root
                  |""".trimMargin()
            )
            val runner = Runner.build(cfg, null, null, interactive = false).orNull()!!
            runner.setQuiet(true)
            // Seed enough exchanges so Compactor.split succeeds when overflow fires.
            repeat(3) { i ->
                runner.session.append(Message.user("long question $i " + "x".repeat(400)))
                runner.session.append(Message.assistant("long answer $i " + "y".repeat(400)))
            }

            val res = runner.ask("final question")
            res.isOk shouldBe true
            res.orNull()!!.text shouldBe "recovered!"
            chatAttempts.get() shouldBe 2
            runner.session.compactionCount() shouldBe 1
        }
    }

    // ---- 6. Warmup, unload, and unload_on_exit -----------------------------

    @Test fun `warmup, unload, and Runner close with unload_on_exit hit api chat with expected payloads`() {
        withMockOllama({ path, _ ->
            when (path) {
                "/api/show" -> 200 to """{"model_info":{"q.context_length":65536},"capabilities":["completion"]}"""
                "/api/chat" -> 200 to """{"model":"qwen3:8b","message":{"role":"assistant","content":""},"done":true,"load_duration":420000000,"total_duration":450000000}"""
                else -> 404 to "{}"
            }
        }) { root, seen ->
            val cfg = isolatedConfig(
                """model: qwen3:8b
                  |ollama:
                  |  keep_alive: 15m
                  |  unload_on_exit: true
                  |clients:
                  |- type: ollama
                  |  name: local
                  |  api_base: $root
                  |""".trimMargin()
            )
            val runner = Runner.build(cfg, null, null, interactive = false).orNull()!!

            val warm = runner.warmupOllamaNow().orNull()!!
            warm.loadDurationMs shouldBe 420L
            warm.numCtx shouldBe 32768

            val warmPayload = Json.parseToJsonElement(seen.last { it.first == "/api/chat" }.second).jsonObject
            warmPayload["keep_alive"]!!.jsonPrimitive.content shouldBe "15m"
            warmPayload["options"]!!.jsonObject["num_ctx"]!!.jsonPrimitive.int shouldBe 32768

            runner.close()
            val unloadPayload = Json.parseToJsonElement(seen.last { it.first == "/api/chat" }.second).jsonObject
            unloadPayload["keep_alive"]!!.jsonPrimitive.long shouldBe 0L
            unloadPayload["messages"]!!.jsonArray.size shouldBe 0
        }
    }

    // ---- 7. /ollama commands, /info, /think, contextHint, and completion ---

    @Test fun `ollama slash commands and completer work and contextHint respects native mode`() {
        val showBody = """{"details":{"parameter_size":"8B","quantization_level":"Q4_K_M"},"model_info":{"q.context_length":131072},"capabilities":["completion","thinking"]}"""
        val psBody = """{"models":[{"name":"qwen3:8b","model":"qwen3:8b","size":4800000000,"size_vram":4800000000,"context_length":32768}]}"""
        val tagsBody = """{"models":[{"name":"qwen3:8b","size":4800000000},{"name":"nomic-embed-text","size":200000000}]}"""

        withMockOllama({ path, _ ->
            when (path) {
                "/api/show" -> 200 to showBody
                "/api/ps" -> 200 to psBody
                "/api/tags" -> 200 to tagsBody
                else -> 404 to "{}"
            }
        }) { root, _ ->
            val cfg = isolatedConfig(
                """model: qwen3:8b
                  |clients:
                  |- type: ollama
                  |  name: local
                  |  api_base: $root
                  |""".trimMargin()
            )
            val runner = Runner.build(cfg, null, null, interactive = false).orNull()!!

            // Native mode needs no silent-truncation contextHint.
            runner.contextHint shouldBe null

            // Switching to OpenAI /v1 mode rebuilds client and re-enables contextHint.
            Commands.dispatch(runner, "/ollama", "api openai")
            (runner.client is DatabricksClient) shouldBe true
            runner.contextHint shouldNotBe null

            // Switching back to native mode restores OllamaClient.
            Commands.dispatch(runner, "/ollama", "api native")
            (runner.client is OllamaClient) shouldBe true

            // Context and keep_alive runtime overrides.
            Commands.dispatch(runner, "/ollama", "context 65536")
            runner.effectiveMaxInputTokens shouldBe 65536
            Commands.dispatch(runner, "/ollama", "context auto")
            runner.fetchOllamaInfo(forceRefresh = true).isOk shouldBe true
            runner.effectiveMaxInputTokens shouldBe 32768

            Commands.dispatch(runner, "/ollama", "keepalive 45m")
            runner.effectiveOllamaConfig.keepAlive shouldBe "45m"

            // /info, /think, /ollama status, and --list-models --discover integration.
            val info = Commands.infoText(runner)
            info shouldContain "native (/api/chat)"
            info shouldContain "keep_alive=45m"
            info shouldContain "thinking"

            val thinkNote = Commands.thinkingSupportNote(runner)
            thinkNote shouldContain "native think supported"

            val status = Commands.ollamaStatusText(runner)
            status shouldContain "loaded models (1)"
            status shouldContain "32,768"

            val discovered = Commands.listing(runner, "models-discover").orNull()!!
            discovered shouldContain "local:qwen3:8b"
            discovered shouldNotContain "local:nomic-embed-text"
        }
    }

    // ---- 8. Friendly Ollama error hints & OpenAI-only 11434 fallback -------

    @Test fun `friendly errors include actionable ollama pull and ollama serve hints`() {
        val notFound = OllamaErrors.friendlyHttpError(
            404,
            """{"error":"model 'foo:7b' not found, try pulling it first"}""",
            "foo:7b",
            "http://localhost:11434"
        )
        notFound shouldContain "ollama pull foo:7b"

        // Route-not-found from FastAPI / Muse Inference must NOT be misreported as a missing Ollama model.
        OllamaErrors.isModelNotFound(404, """{"detail":"Not Found"}""") shouldBe false
        OllamaErrors.isUnsupportedNativeEndpoint(404, """{"detail":"Not Found"}""") shouldBe true
        OllamaErrors.isUnsupportedNativeEndpoint(405, """{"detail":"Method Not Allowed"}""") shouldBe true
        OllamaErrors.isUnsupportedNativeEndpoint(501, "Not Implemented") shouldBe true
        OllamaErrors.isUnsupportedNativeEndpoint(404, """{"error":"model 'foo:7b' not found"}""") shouldBe false

        val routeNotFound = OllamaErrors.friendlyHttpError(
            404,
            """{"detail":"Not Found"}""",
            "glimmer_1_5",
            "http://127.0.0.1:11434"
        )
        routeNotFound shouldNotContain "ollama pull"

        val down = OllamaErrors.friendlyConnectError("http://localhost:11434", java.net.ConnectException("Connection refused"))
        down shouldContain "ollama serve"
    }

    @Test fun `explicit openai-compatible on port 11434 uses OpenAI v1 transport directly`() {
        val cfg = isolatedConfig(
            """clients:
              |- type: openai-compatible
              |  name: muse
              |  api_base: http://127.0.0.1:11434/v1
              |  models:
              |  - name: glimmer_1_5
              |- name: unlabelled-local
              |  api_base: http://127.0.0.1:11434
              |- type: openai-compatible
              |  name: forced-native
              |  api_base: http://127.0.0.1:11434/v1
              |  api: native
              |""".trimMargin()
        )

        val muse = cfg.clients.first { it.id() == "muse" }
        muse.ollama.nativeApi shouldBe false
        Provider.infer(muse.kind, muse.apiBase) shouldBe Provider.Ollama
        (Client.forTarget(ModelTarget(muse, muse.models.first()), cfg).orNull() is DatabricksClient) shouldBe true

        val unlabelled = cfg.clients.first { it.id() == "unlabelled-local" }
        unlabelled.ollama.nativeApi shouldBe true
        (Client.forTarget(ModelTarget(unlabelled, ModelConfig.synthetic("qwen3:8b")), cfg).orNull() is OllamaClient) shouldBe true

        val forced = cfg.clients.first { it.id() == "forced-native" }
        forced.ollama.nativeApi shouldBe true
        (Client.forTarget(ModelTarget(forced, ModelConfig.synthetic("qwen3:8b")), cfg).orNull() is OllamaClient) shouldBe true
    }

    @Test fun `type ollama falls back transparently to v1 chat completions against OpenAI-only servers like Muse Inference`() {
        val sseReply = listOf(
            """data: {"id":"1","model":"glimmer_1_5","choices":[{"index":0,"delta":{"role":"assistant","content":"I am "},"finish_reason":null}]}""",
            """data: {"id":"1","model":"glimmer_1_5","choices":[{"index":0,"delta":{"content":"Glimmer 1.5"},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":5,"total_tokens":17}}""",
            "data: [DONE]"
        ).joinToString("\n\n") + "\n\n"
        val blockingReply =
            """{"id":"2","model":"glimmer_1_5","choices":[{"index":0,"message":{"role":"assistant","content":"Blocking ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13}}"""

        withMockOllama({ path, body ->
            when (path) {
                "/v1/chat/completions" -> {
                    val isStream = Json.parseToJsonElement(body).jsonObject["stream"]?.jsonPrimitive?.booleanOrNull == true
                    200 to (if (isStream) sseReply else blockingReply)
                }
                else -> 404 to """{"detail":"Not Found"}"""
            }
        }) { root, seen ->
            val streamCfg = isolatedConfig(
                """model: glimmer_1_5
                  |stream: true
                  |max_retries: 0
                  |clients:
                  |- type: ollama
                  |  name: ollama
                  |  api_base: $root/v1
                  |  models:
                  |  - name: glimmer_1_5
                  |""".trimMargin()
            )
            val runner = Runner.build(streamCfg, null, null, interactive = false).orNull()!!
            runner.setQuiet(true)

            // First streaming turn hits /api/chat (404 {"detail":"Not Found"}) and falls back to /v1/chat/completions.
            val r1 = runner.ask("which model are you?")
            r1.isOk shouldBe true
            r1.orNull()!!.text shouldBe "I am Glimmer 1.5"
            r1.orNull()!!.usage?.totalTokens shouldBe 17
            runner.isNativeOllama shouldBe false
            runner.isOllamaOpenAiFallback shouldBe true
            Commands.infoText(runner) shouldContain "openai (/v1/chat/completions, auto-fallback)"
            runner.dryRun("check") shouldNotContain "\"truncate\""

            val nativeCallsAfterTurn1 = seen.count { it.first == "/api/chat" }
            nativeCallsAfterTurn1 shouldBe 1

            // Second turn goes directly to /v1/chat/completions without probing /api/chat again.
            val r2 = runner.ask("again")
            r2.isOk shouldBe true
            r2.orNull()!!.text shouldBe "I am Glimmer 1.5"
            seen.count { it.first == "/api/chat" } shouldBe 1
            seen.count { it.first == "/v1/chat/completions" } shouldBe 2

            // Blocking path also falls back cleanly on a fresh client.
            val blockingCfg = isolatedConfig(
                """model: glimmer_1_5
                  |stream: false
                  |max_retries: 0
                  |clients:
                  |- type: ollama
                  |  name: ollama
                  |  api_base: $root
                  |  models:
                  |  - name: glimmer_1_5
                  |""".trimMargin()
            )
            val blockingRunner = Runner.build(blockingCfg, null, null, interactive = false).orNull()!!
            blockingRunner.setQuiet(true)
            val r3 = blockingRunner.ask("hello")
            r3.isOk shouldBe true
            r3.orNull()!!.text shouldBe "Blocking ok"
        }
    }

    @Test fun `real Ollama model-not-found 404 does not fall back and keeps ollama pull hint`() {
        withMockOllama({ path, _ ->
            when (path) {
                "/api/chat" -> 404 to """{"error":"model 'glimmer_1_5' not found, try pulling it first"}"""
                "/api/show" -> 404 to """{"error":"model 'glimmer_1_5' not found"}"""
                else -> 500 to "should not be called"
            }
        }) { root, seen ->
            val cfg = isolatedConfig(
                """model: glimmer_1_5
                  |stream: true
                  |max_retries: 0
                  |clients:
                  |- type: ollama
                  |  name: local
                  |  api_base: $root
                  |""".trimMargin()
            )
            val runner = Runner.build(cfg, null, null, interactive = false).orNull()!!
            runner.setQuiet(true)

            val res = runner.ask("hello")
            res.isOk shouldBe false
            (res as Outcome.Err).message shouldContain "ollama pull glimmer_1_5"
            seen.none { it.first == "/v1/chat/completions" } shouldBe true
        }
    }
}
