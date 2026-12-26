# Clients and the wire format

Databricks AI Gateway, Azure AI Foundry, and any OpenAI-compatible server
including Ollama. All three go through one codec.

## Wire-format findings (verified against the live endpoint, 2026-09-15)

Tested `POST https://adb-7193300288064453.13.azuredatabricks.net/serving-endpoints/chat/completions`
against `databricks-qwen35-122b-a10b`. **These are not theoretical - the client must handle them.**

1. **Routing.** The gateway accepts the collection route `/serving-endpoints/chat/completions`
   with `model` in the request body. No per-endpoint `/invocations` URL rewrite is needed, which
   is why the `patch:` block was safely commented out in the reference config.

2. **`content` is an array of typed parts, not a string.** This is an OpenAI
   chat-completions *envelope* wrapping Responses-API-style content:

   ```json
   "content": [
     {"type":"reasoning","summary":[{"type":"summary_text","text":"Thinking Process:..."}]},
     {"type":"text","text":"4"}
   ]
   ```

   Streaming carries the same shape: each SSE chunk's `delta.content` is an *array of parts*,
   not a string. Any stock OpenAI decoder - including the `openai-compatible` client in aichat -
   will throw or silently render nothing. **`ContentCodec` must accept `String | Array[Part]`
   on both the non-stream and delta paths** and route `reasoning` parts to a channel separate
   from `text` parts.

3. **Reasoning is verbose, unpredictable, and eats the output budget.** "What is 2+2? Answer
   briefly." spent 279 completion tokens, 278 of them reasoning. At `max_tokens: 16` the
   response hit `finish_reason: "length"` *inside* the reasoning block and returned no visible
   text at all. Worse, the length is not proportional to task difficulty: **"Count from 1 to 3,
   digits only." consumed a full 2048-token budget and still emitted zero text parts.**
   Therefore:
   - **Do not default `max_tokens` at all.** Any cap we pick is a truncated-reply bug waiting to
     happen; the endpoint's own default is large and is the safer failure mode. `Config.maxTokens`
     defaults to `null` for this reason, and tests that expect an answer must not set it.
   - Detect and explain the degenerate reply (empty text + non-empty reasoning) rather than
     printing nothing -- `Runner.warnIfDegenerate`.
   - A `reasoning: show | collapse | hide` display setting, defaulting to `collapse`. That is
     **display only**; `reasoning_effort` / `/think` is the request-side control -- see
     "`/think`" below.
   - **Never replay reasoning parts back into request history** (pure token burn, and endpoints
     may reject unknown part types on input). `Session.appendResponse` strips them.

4. **`usage` is present on every stream chunk**, cumulative. Token and percent-of-context
   accounting is free - no local tokenizer estimate needed. **This is a Databricks courtesy,
   not the OpenAI contract**: everyone else sends no `usage` on a stream at all unless the
   request carries `stream_options: {"include_usage": true}`. `DatabricksClient` sets it for
   the Ollama and generic-OpenAI providers and not for Databricks, where it is redundant and
   an unknown body key on the live-tested path is a risk with nothing to buy. Omitting it is
   what made the token counter sit at zero for a whole Ollama session - see docs/history.md.

5. **Tool calls use the standard OpenAI shape** (`tool_calls[].function.arguments` as a JSON
   *string*, `finish_reason: "tool_calls"`), arriving alongside a `reasoning` part in the same
   message. Verified working with a real tool definition.

---

### `/think`: asking for less thinking, which is not the same as hiding it

Two settings, one letter apart in the config file and completely different in effect:

| | What it is | What it changes |
| --- | --- | --- |
| `reasoning: show \| collapse \| hide` | a **renderer** setting | what reaches the screen |
| `reasoning_effort: default \| none \| minimal \| low \| medium \| high` | a **request** parameter | whether the tokens are generated at all |

**`reasoning: hide` costs nothing and saves nothing.** The model still thinks, the tokens are
still billed, and they still consume the output budget -- finding 3 above has "Count from 1 to 3,
digits only" spending a full 2048-token budget inside the reasoning block and emitting no visible
text, which hiding the display would not have improved by one token. `/info` therefore labels the
display key `(display only)`, because the confusion is the expensive kind.

**One parameter for all three providers**, which is only possible because they converged on
OpenAI's spelling: Azure/OpenAI defines `reasoning_effort`, Ollama passes it through on `/v1`, and
a Databricks-served model either honours it or ignores it. Anthropic's
`thinking: {budget_tokens}` shape is deliberately **not** modelled -- a token budget is a
different kind of control, and supporting both would make one setting mean two things depending
on the endpoint.

Decisions worth keeping:

- **Absent is not `none`.** `default` sends no field at all and lets the provider decide; `none`
  asks it not to think. Collapsing those would make adding this key change what every existing
  config puts on the wire, and there is a test asserting it does not.
- **`off` maps to `none`.** That is what someone types when they mean "stop thinking", and the
  parser also takes `no`, `false`, `disable`, `disabled`, plus `provider`/`unset` for default.
- **An unknown level is passed through, with a warning, rather than refused.** The levels are
  provider-defined and new ones keep appearing (`minimal` arrived with GPT-5), so rejecting one
  kotllm has not heard of would age worse than letting the endpoint rule on it. `/think` says it
  is unrecognised and sends it anyway.
- **`/think` is its own command, not only `/set reasoning_effort`.** This is the knob people reach
  for mid-session when a model is burning its budget thinking, and `/set` is where settings go to
  be forgotten. Both work; the completer offers the levels. Named `/think` rather than
  `/reasoning`, which would read as the sibling display key.
- **Support is stated up front, never inferred.** `kotllm cannot tell whether the setting was
  honoured`: a model that ignores the field and thinks anyway is byte-for-byte indistinguishable
  from one that honoured it and decided to think. So `/think` prints what is known about the
  current provider and points at the one real measurement -- `/status` reports reasoning volume in
  characters, which is what actually shows whether anything changed.

Verified under a real pty (piping stdin will not do: a `/` in an empty buffer triggers the
completion widget, as the chrome notes explain): `/think` reports `default`, `/think low` sets it,
`/think` again still reports `low`. And on the wire, through `--dry-run`: no `reasoning_effort`
key by default, `low` when configured, `none` for `off`.

## Ollama: native `/api/chat` (default) and optional `/v1`

Local (or remote) Ollama servers (`type: ollama`, or unlabelled port `:11434`) default to
**Ollama's native `/api/chat` transport** (`OllamaClient`, NDJSON streaming) while keeping the
OpenAI-compatible `/v1/chat/completions` transport (`DatabricksClient`) available as an opt-out
(`native_api: false` or `api: openai`, or `/ollama api openai` at runtime).

OpenAI-compatible servers that listen on port `11434` without implementing Ollama's native
`/api/chat` route (such as Muse Inference, vLLM, or llama.cpp) are handled seamlessly in both
configurations:

* Configuring `type: openai-compatible` (or `type: openai`) on port `11434` defaults directly to
  `/v1/chat/completions` (unless `native_api: true` / `api: native` is explicitly set on the
  client), while preserving local free-cost accounting and `/v1` base URL normalisation.
* Configuring `type: ollama` against an OpenAI-only server automatically falls back to
  `/v1/chat/completions` on the first route-not-found (`404`/`405`/`501`) from `/api/chat` and
  stays on `/v1` for the rest of the session — while real Ollama model-not-found errors
  (`model '...' not found`) still surface the `ollama pull` hint.

Moving `Provider.Ollama` to `/api/chat` unlocks controls that Ollama's `/v1` shim does not expose,
while leaving Databricks, Azure Foundry, and generic OpenAI-compatible endpoints completely
untouched:

* **Auto-discovered metadata & capabilities (`/api/show`, `/api/tags`).** Fetches native
  `context_length`, Modelfile `num_ctx`, quantization/parameter info, and `capabilities`
  (`vision`, `tools`, `thinking`, `embedding`). Vision-capable Ollama models accept images without
  manual `supports_vision: true`, and `/model discover` filters out embedding-only models.
* **Explicit capped `num_ctx` per request.** Sends `options.num_ctx` on every `/api/chat` call so
  Ollama allocates the exact context window shown in the footer and used by compaction. Priority:
  session override (`/ollama context <n>`) → model `max_input_tokens` → `ollama.num_ctx` →
  Modelfile `num_ctx` → `min(model_context_length, default_num_ctx_cap)` (default cap `32768`,
  beating Ollama's 2k/4k fallback without OOMing VRAM on 128k+ models).
* **Overflow protection (`truncate: false`) with automatic compaction.** Sends `"truncate": false`
  so Ollama errors instead of silently discarding older messages. On an overflow error, `Runner`
  runs `compactNow()` and retries the turn once. Older Ollama servers that reject `truncate`
  degrade cleanly after a single 400.
* **Native `think` control.** Maps `/think` (`reasoning_effort`) to Ollama's native `think` field
  (`false` for `none`/`off`, level strings like `"low"|"medium"|"high"` for models declaring
  `thinking.values` or level-capable families, and `true` for boolean thinking models), gated by
  `/api/show` capabilities with automatic fallback on 400.
* **Model residency (`keep_alive`), background warm-up, and unload.** Configurable `keep_alive`
  (`"5m"`, `"30m"`, `"-1"`, `"0"`), background warm-up on interactive REPL startup and `/model`
  switch (`warmup: true`), and optional `unload_on_swap` / `unload_on_exit` (`keep_alive: 0`).
* **Live server / VRAM inspection (`/api/ps`) and native timing.** `/ollama status` and `/ollama ps`
  show loaded models, VRAM footprint, context length, and expiry. Native `load_duration`,
  `prompt_eval_duration`, and `eval_duration` flow into `/status` for accurate generation and
  prompt-eval throughput.
* **Convenience & reliability.** Respects `OLLAMA_HOST` when `api_base` is omitted, warns on
  empty or incomplete streams (`done != true`), and surfaces actionable hints (`ollama pull`,
  `ollama serve`, `/ollama context`).

### Configuration keys (top-level `ollama:` or per-client)

```yaml
clients:
- type: ollama
  name: local
  # api_base is optional (defaults to OLLAMA_HOST or http://localhost:11434/v1)
  ollama:
    native_api: true          # or api: native | openai
    default_num_ctx_cap: 32768
    # num_ctx: 65536          # optional fixed override
    no_truncate: true         # sends truncate: false
    keep_alive: 30m           # optional residency duration or -1 / 0
    warmup: true              # background preload on interactive startup / swap
    unload_on_swap: false
    unload_on_exit: false
```

### `/ollama` REPL command

`/ollama` exposes `status`, `info [model]`, `ps`, `context [n|auto]`, `keepalive [dur|default]`,
`api [native|openai]`, `warmup [model]` (`preload`), `unload [model]`, and `refresh` — alongside
automatic integration into `/think`, `/info`, `/status`, and `/model discover`.

### The four Ollama ergonomics (preserved across both `/api/chat` and `/v1`)

- **`type: ollama` and port `11434`** both infer `Provider.Ollama`, with `api_base` optional
  (defaulting to `OLLAMA_HOST` or `http://localhost:11434/v1`) and no `api_key` required.
- **`/v1` vs root normalisation.** Both `http://host:11434` and `http://host:11434/v1` work
  seamlessly: `ClientConfig.ollamaRoot` strips `/v1` / `/api` for native endpoints while
  `normaliseOllamaBase` keeps `/v1` for the OpenAI path.
- **Colons in Ollama tags (`qwen3:27b`).** `client:model` only splits when the prefix matches a
  configured client; undeclared model names pass through on an Ollama client without editing
  `config.yaml`.
- **Local turns are `local, free`, never `unpriced`.** Costing is derived per turn from the
  provider rather than the model name.

### Generic improvements kept on the `/v1` path

- **`client/Models.kt`: `GET /v1/models`** remains the fallback and standard discovery path for
  vLLM, llama.cpp, LM Studio, LocalAI, and hosted gateways.
- **Three spellings of the reasoning channel** (`reasoning_content`, `thinking`, `reasoning`) are
  decoded on both `/v1` and `/api/chat`.

