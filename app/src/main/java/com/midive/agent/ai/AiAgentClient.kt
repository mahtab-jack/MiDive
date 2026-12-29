package com.midive.agent.ai

import com.midive.agent.data.AgentAction
import com.midive.agent.data.HighlightShape
import com.midive.agent.data.HistoryStep
import com.midive.agent.data.MessageRole
import com.midive.agent.data.ProviderConfig
import com.midive.agent.data.ProviderKind
import com.midive.agent.data.ScrollDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class AiApiException(message: String) : Exception(message)

class AiAgentClient {

    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 3, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun prewarm(provider: ProviderConfig?) {
        if (provider == null || provider.baseUrl.isBlank()) return
        val hostUrl = runCatching {
            val uri = java.net.URI(provider.baseUrl.trim())
            if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}/" else null
        }.getOrNull() ?: return

        val req = Request.Builder().url(hostUrl).head().build()
        client.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) = Unit
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.close()
            }
        })
    }

    suspend fun answerQuestion(
        provider: ProviderConfig,
        assistantName: String,
        question: String,
        memoryContext: String = "",
        recentConversation: List<Pair<MessageRole, String>> = emptyList(),
        screenshotBase64: String? = null,
        onRawResponse: ((attempt: String, raw: String, latencyMs: Long, usedScreenshot: Boolean) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        val model = provider.activeModel
        if (model.isEmpty()) throw AiApiException("Pick a model in Settings first.")
        if (!provider.hasKey) throw AiApiException("I need your ${provider.name} API key in Settings.")

        val sysPrompt = buildConversationalSystemPrompt(assistantName, memoryContext)
        val promptWithHistory = formatPromptWithHistory(question, recentConversation)

        val startedMs = System.currentTimeMillis()
        val raw = when (provider.kind) {
            ProviderKind.GEMINI -> callGeminiPlainText(provider, model, sysPrompt, promptWithHistory, screenshotBase64)
            ProviderKind.OPENAI_COMPATIBLE -> sendOpenAiPlainText(provider, model, sysPrompt, promptWithHistory, screenshotBase64)
            ProviderKind.ANTHROPIC -> callAnthropic(provider, model, sysPrompt, promptWithHistory)
        }
        val elapsed = System.currentTimeMillis() - startedMs
        onRawResponse?.invoke("qa_non_stream", raw, elapsed, screenshotBase64 != null && provider.kind != ProviderKind.ANTHROPIC)
        raw.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[*_#`]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "I didn't catch a clear answer for that." }
    }

    private fun buildConversationalSystemPrompt(assistantName: String, memoryContext: String): String {
        val safeName = assistantName.trim().ifBlank { "MiDive" }
        return buildString {
            append("You are $safeName, a warm, sharp, natural human-sounding voice assistant. ")
            append("Answer the user's question or request directly and accurately in 1 to 3 short spoken sentences (under 50 words unless they explicitly ask for more detail). ")
            append("Explain clearly instead of telling them to search the web. ")
            append("When a screenshot or screen content is provided in the user message, you CAN see their screen — answer directly from it and never claim you cannot access their screen. ")
            append("No markdown, no bullet points, no URLs, no robotic phrasing. ")
            if (memoryContext.isNotBlank()) {
                append("\nPERSISTENT USER MEMORY & PREFERENCES (ALWAYS FOLLOW THESE):\n")
                append(memoryContext.trim())
                append("\nIf memory specifies a reply language (e.g. Hindi), ALWAYS use that language. ")
            } else {
                append("Match the user's exact language: if Hindi/Devanagari -> reply in natural Hindi (Devanagari script); if English -> casual clear English. Never reply in Hinglish/Romanized Hindi. ")
            }
        }
    }

    private fun formatPromptWithHistory(
        question: String,
        recentConversation: List<Pair<MessageRole, String>>
    ): String {
        if (recentConversation.isEmpty()) return question
        return buildString {
            append("Recent conversation:\n")
            recentConversation.forEach { (role, text) ->
                val who = if (role == MessageRole.USER) "User" else "Assistant"
                append(who).append(": ").append(text.take(200)).append('\n')
            }
            append("\nCurrent message from User: ").append(question)
        }
    }

    private fun callGeminiPlainText(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String? = null
    ): String {
        val url = provider.baseUrl.trim()
            .ifEmpty { "https://generativelanguage.googleapis.com/v1/interactions" }
        val thinkingLevel = geminiThinkingLevel(model)
        val bodyObj = buildJsonObject {
            put("model", model)
            put("store", false)
            put("system_instruction", sysPrompt)
            if (screenshotBase64 != null) {
                put(
                    "input",
                    buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", prompt) })
                        add(
                            buildJsonObject {
                                put("type", "image")
                                put("data", screenshotBase64)
                                put("mime_type", "image/jpeg")
                            }
                        )
                    }
                )
            } else {
                put("input", prompt)
            }
            put(
                "generation_config",
                buildJsonObject {
                    put("max_output_tokens", 200)
                    if (thinkingLevel != null) put("thinking_level", thinkingLevel)
                }
            )
        }
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", provider.apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(jsonMediaType))
            .build()
        return extractGeminiText(executeRequest(req).second).orEmpty()
    }

    private fun sendOpenAiPlainText(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String? = null
    ): String {
        val base = provider.baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw AiApiException("Missing base URL")
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val body = sendOpenAiRequest(url, provider.apiKey, model, sysPrompt, prompt, useJsonMode = false, screenshotBase64 = screenshotBase64)
        return extractOpenAiText(body).orEmpty()
    }

    /**
     * Real-time SSE streaming answer generator so the assistant can display AND start speaking
     * the first sentence immediately while the rest of the reply is still generating!
     */
    suspend fun answerQuestionStreaming(
        provider: ProviderConfig,
        assistantName: String,
        question: String,
        screenshotBase64: String? = null,
        memoryContext: String = "",
        recentConversation: List<Pair<MessageRole, String>> = emptyList(),
        onRawResponse: ((attempt: String, raw: String, latencyMs: Long, usedScreenshot: Boolean) -> Unit)? = null,
        onDelta: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val model = provider.activeModel
        if (model.isEmpty()) throw AiApiException("Pick a model in Settings first.")
        if (!provider.hasKey) throw AiApiException("I need your ${provider.name} API key in Settings.")

        val sysPrompt = buildConversationalSystemPrompt(assistantName, memoryContext)
        val promptWithHistory = formatPromptWithHistory(question, recentConversation)

        val full = StringBuilder()
        val streamStartMs = System.currentTimeMillis()
        val streamed = runCatching {
            when (provider.kind) {
                ProviderKind.GEMINI -> streamGeminiText(provider, model, sysPrompt, promptWithHistory, screenshotBase64) { chunk ->
                    full.append(chunk)
                    onDelta(chunk)
                }
                ProviderKind.OPENAI_COMPATIBLE -> streamOpenAiText(provider, model, sysPrompt, promptWithHistory, screenshotBase64) { chunk ->
                    full.append(chunk)
                    onDelta(chunk)
                }
                ProviderKind.ANTHROPIC -> {
                    val text = callAnthropic(provider, model, sysPrompt, promptWithHistory)
                    full.append(text)
                    onDelta(text)
                }
            }
        }
        val streamElapsed = System.currentTimeMillis() - streamStartMs
        if (streamed.isSuccess) {
            onRawResponse?.invoke(
                if (provider.kind == ProviderKind.ANTHROPIC) "qa_anthropic_non_stream" else "qa_stream",
                full.toString(),
                streamElapsed,
                screenshotBase64 != null && provider.kind != ProviderKind.ANTHROPIC
            )
        } else {
            onRawResponse?.invoke(
                "qa_stream_error",
                streamed.exceptionOrNull()?.message.orEmpty(),
                streamElapsed,
                screenshotBase64 != null && provider.kind != ProviderKind.ANTHROPIC
            )
        }

        if (streamed.isFailure && full.isEmpty()) {
            // Retry non-streaming WITH the screenshot first before ever falling back to text-only!
            val withImageFallback = runCatching {
                answerQuestion(provider, assistantName, question, memoryContext, recentConversation, screenshotBase64, onRawResponse)
            }
            val fallback = withImageFallback.getOrElse {
                answerQuestion(provider, assistantName, question, memoryContext, recentConversation, screenshotBase64 = null, onRawResponse = onRawResponse)
            }
            full.append(fallback)
            onDelta(fallback)
        }

        full.toString()
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[*_#`]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "I didn't catch a clear answer for that." }
    }

    private fun streamGeminiText(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String?,
        onChunk: (String) -> Unit
    ) {
        val url = provider.baseUrl.trim()
            .ifEmpty { "https://generativelanguage.googleapis.com/v1/interactions" }
        val thinkingLevel = geminiThinkingLevel(model)

        val bodyObj = buildJsonObject {
            put("model", model)
            put("store", false)
            put("stream", true)
            put("system_instruction", sysPrompt)
            if (screenshotBase64 != null) {
                put(
                    "input",
                    buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", prompt) })
                        add(
                            buildJsonObject {
                                put("type", "image")
                                put("data", screenshotBase64)
                                put("mime_type", "image/jpeg")
                            }
                        )
                    }
                )
            } else {
                put("input", prompt)
            }
            put(
                "generation_config",
                buildJsonObject {
                    put("max_output_tokens", 200)
                    if (thinkingLevel != null) put("thinking_level", thinkingLevel)
                }
            )
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", provider.apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw AiApiException(parseErrorMessage(resp.code, resp.body?.string().orEmpty()))
            }
            val reader = resp.body?.charStream()?.buffered() ?: return
            reader.forEachLine { line ->
                if (!line.startsWith("data:")) return@forEachLine
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") return@forEachLine
                val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@forEachLine
                val delta = obj["delta"] as? JsonObject
                val text = delta?.get("text")?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrEmpty() && delta["type"]?.jsonPrimitive?.contentOrNull != "thought_summary") {
                    onChunk(text)
                }
            }
        }
    }

    private fun streamOpenAiText(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String?,
        onChunk: (String) -> Unit
    ) {
        val base = provider.baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw AiApiException("Missing base URL")
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val bodyObj = buildJsonObject {
            put("model", model)
            put("stream", true)
            put("max_tokens", 200)
            put("temperature", 0.3)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                    if (screenshotBase64 != null) {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put(
                                    "content",
                                    buildJsonArray {
                                        add(buildJsonObject { put("type", "text"); put("text", prompt) })
                                        add(
                                            buildJsonObject {
                                                put("type", "image_url")
                                                put(
                                                    "image_url",
                                                    buildJsonObject {
                                                        put("url", "data:image/jpeg;base64,$screenshotBase64")
                                                    }
                                                )
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    } else {
                        add(buildJsonObject { put("role", "user"); put("content", prompt) })
                    }
                }
            )
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(jsonMediaType))
        if (provider.apiKey.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer ${provider.apiKey.trim()}")
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw AiApiException(parseErrorMessage(resp.code, resp.body?.string().orEmpty()))
            }
            val reader = resp.body?.charStream()?.buffered() ?: return
            reader.forEachLine { line ->
                if (!line.startsWith("data:")) return@forEachLine
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") return@forEachLine
                val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@forEachLine
                val delta = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta") as? JsonObject
                val text = delta?.get("content")?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrEmpty()) onChunk(text)
            }
        }
    }

    private fun geminiThinkingLevel(model: String): String? {
        return when {
            model.startsWith("gemini-3.5-flash-lite") ||
                model.startsWith("gemini-3.1-flash-lite") ||
                model.startsWith("gemini-3.6-flash") ||
                model.startsWith("gemini-3-flash") -> "minimal"
            model.startsWith("gemini-3.8-flash") ||
                model.startsWith("gemini-4-") ||
                model.startsWith("gemini-helium") -> "low"
            else -> null
        }
    }

    suspend fun nextAction(
        provider: ProviderConfig,
        assistantName: String,
        command: String,
        currentApp: String,
        screenJson: String,
        history: List<HistoryStep>,
        stepIndex: Int,
        maxSteps: Int,
        screenUnchanged: Boolean = false,
        consecutiveScrolls: Int = 0,
        repeatWarning: String = "",
        screenshotBase64: String? = null,
        memoryContext: String = "",
        recentConversation: List<Pair<MessageRole, String>> = emptyList(),
        onRawResponse: ((attempt: String, raw: String, latencyMs: Long, usedScreenshot: Boolean) -> Unit)? = null
    ): AgentAction = withContext(Dispatchers.IO) {
        val model = provider.activeModel
        if (model.isEmpty()) throw AiApiException("Pick a model in Settings first.")
        if (!provider.hasKey) throw AiApiException("I need your ${provider.name} API key in Settings.")

        val sysPrompt = buildSystemInstruction(assistantName, memoryContext)
        val prompt = buildPrompt(
            command = command,
            currentApp = currentApp,
            screenJson = screenJson,
            history = history,
            stepIndex = stepIndex,
            maxSteps = maxSteps,
            screenUnchanged = screenUnchanged,
            consecutiveScrolls = consecutiveScrolls,
            repeatWarning = repeatWarning,
            recentConversation = recentConversation
        )

        val firstStartMs = System.currentTimeMillis()
        val rawFirst = callProvider(provider, model, sysPrompt, prompt, screenshotBase64, strictRetry = false)
        onRawResponse?.invoke(
            "attempt_1",
            rawFirst,
            System.currentTimeMillis() - firstStartMs,
            screenshotBase64 != null && provider.kind != ProviderKind.ANTHROPIC
        )
        val parsedFirst = runCatching { parseAction(rawFirst) }
        if (parsedFirst.isSuccess) return@withContext parsedFirst.getOrThrow()

        // Automatic one-shot repair retry (text-only for reliability)
        val repairPrompt = prompt + "\nIMPORTANT: Reply with ONLY one valid JSON object. Example: {\"action\":\"done\",\"summary\":\"All set.\"}"
        val secondStartMs = System.currentTimeMillis()
        val rawSecond = callProvider(provider, model, sysPrompt, repairPrompt, null, strictRetry = true)
        onRawResponse?.invoke(
            "repair_retry (first parse err: ${parsedFirst.exceptionOrNull()?.message.orEmpty()})",
            rawSecond,
            System.currentTimeMillis() - secondStartMs,
            false
        )
        val parsedSecond = runCatching { parseAction(rawSecond) }
        if (parsedSecond.isSuccess) return@withContext parsedSecond.getOrThrow()

        throw AiApiException("Couldn't read the model's reply. Try again or switch model.")
    }

    private fun callProvider(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String?,
        strictRetry: Boolean
    ): String {
        return when (provider.kind) {
            ProviderKind.GEMINI -> callGemini(provider, model, sysPrompt, prompt, screenshotBase64)
            ProviderKind.OPENAI_COMPATIBLE -> callOpenAiCompatible(provider, model, sysPrompt, prompt, screenshotBase64, skipJsonMode = strictRetry)
            ProviderKind.ANTHROPIC -> callAnthropic(provider, model, sysPrompt, prompt)
        }
    }

    private fun buildSystemInstruction(assistantName: String, memoryContext: String): String {
        val safeName = assistantName.trim().ifBlank { "MiDive" }
        return buildString {
            append("You are $safeName, a warm, natural, genuinely human-sounding personal assistant on the user's Android phone. ")
            append("Talk like a real helpful friend sitting next to them — short, relaxed, everyday words. ")
            append("Never sound robotic. Never say 'Task completed', 'Action executed', 'As an AI', 'Initiating', or 'Successfully'. ")
            if (memoryContext.isNotBlank()) {
                append("\nPERSISTENT USER MEMORY & PREFERENCES (ALWAYS FOLLOW THESE):\n")
                append(memoryContext.trim())
                append("\nIf memory specifies a reply language (e.g. Hindi), ALWAYS write your summary/reason in that language. ")
            } else {
                append("Match the user's exact language: if Hindi/Devanagari -> reply in natural spoken Hindi (Devanagari script); if English -> casual natural English. Never reply in Hinglish/Romanized Hindi. ")
            }
            append("Output ONLY one valid JSON object with no markdown or commentary. ")
            append("UI keys: id,cls,t(text),d(desc),res,f(c=click,e=edit,s=scroll,k=check,K=checked,x=focus,D=disabled,p=pw),xy([cx,cy]). ")
            append("Valid JSON actions: {\"action\":\"click_node\",\"id\":1} | {\"action\":\"tap\",\"x\":0,\"y\":0} | {\"action\":\"type_text\",\"id\":1,\"text\":\"hi\"} | ")
            append("{\"action\":\"scroll\",\"direction\":\"down\"} | {\"action\":\"back\"} | {\"action\":\"home\"} | ")
            append("{\"action\":\"open_app\",\"package_or_name\":\"YouTube\"} | {\"action\":\"close_app\",\"package_or_name\":\"YouTube\"} | ")
            append("{\"action\":\"take_screenshot\"} | {\"action\":\"open_setting\",\"setting\":\"accessibility\"} | ")
            append("{\"action\":\"save_memory\",\"note\":\"Always reply in Hindi\"} | {\"action\":\"forget_memory\",\"query\":\"Hindi\"} | ")
            append("{\"action\":\"highlight\",\"shape\":\"circle\",\"id\":1,\"label\":\"Click here\"} | ")
            append("{\"action\":\"highlight\",\"shape\":\"box\",\"id\":1,\"label\":\"Tap here\"} | ")
            append("{\"action\":\"highlight\",\"shape\":\"arrow\",\"id\":1,\"label\":\"Here\"} | ")
            append("{\"action\":\"ask_confirm\",\"reason\":\"...\"} | {\"action\":\"done\",\"summary\":\"...\"}. ")
            append("RULES: ")
            append("1) NEVER open Chrome, Google, or any browser to search unless the user EXPLICITLY says 'search', 'google', 'look up', 'browse', or asks to open a website. For questions, explanations, definitions, ideas, or general requests, immediately return {\"action\":\"done\",\"summary\":\"<direct concise answer>\"}. ")
            append("2) For taking/capturing a screenshot, ALWAYS use {\"action\":\"take_screenshot\"}. NEVER open the Camera app for a screenshot! ")
            append("3) You CAN open ANY installed app (including Discord, WhatsApp, YouTube, Instagram, etc.) using {\"action\":\"open_app\",\"package_or_name\":\"<name>\"} even if it is not visible on the current screen. NEVER say you are not capable of opening an app without trying open_app first! For closing/exiting an app, ALWAYS use {\"action\":\"close_app\",\"package_or_name\":\"<app or current>\"}. ")
            append("4) Check Hist and CURRENT screen state carefully before EVERY action! If a previous action succeeded (e.g. =>Closed, =>Screenshot taken, =>opened), NEVER claim you could not do it — confirm that you did it! For toggle/switch buttons (like Camera `front_1_camera switch` / `back_0_camera switch`), the label often shows the CURRENT active mode — NEVER click a switch button back and forth! Once you switch once, proceed to the next step (e.g. shutter button for a selfie) instead of toggling again. ")
            append("5) If the user asks you to remember a preference or fact, use save_memory. If they ask to forget one, use forget_memory. ")
            append("6) Check CURRENT APP first. Only claim something is already open if CURRENT APP matches it directly (never because a Home screen icon or list row mentions it). ")
            append("7) Never scroll the home screen looking for Settings — use open_setting or open_app. ")
            append("8) Do ONLY the exact minimum steps requested. Never click shutter, record, call, send, play, buy, or delete unless asked. ")
            append("9) Never repeat the same action when the screen didn't change. ")
            append("10) Ask confirm before payments, deletes, sending messages, or public posts. Keep summary concise and natural. ")
            append("11) When the user asks WHERE to click/tap/find something, OR asks to draw/show a circle, square, box, arrow, or highlight on screen, do NOT click it — call {\"action\":\"highlight\",\"shape\":\"circle|box|arrow\",\"id\":<node id>,\"label\":\"Click here\"} (or x/y/width/height/end_x/end_y for freehand coordinates) so the user sees it visually!")
        }
    }

    private fun callGemini(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String?
    ): String {
        val url = provider.baseUrl.trim()
            .ifEmpty { "https://generativelanguage.googleapis.com/v1/interactions" }

        val thinkingLevel = geminiThinkingLevel(model)

        val bodyObj = buildJsonObject {
            put("model", model)
            put("store", false)
            put("system_instruction", sysPrompt)
            if (screenshotBase64 != null) {
                put(
                    "input",
                    buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", prompt) })
                        add(
                            buildJsonObject {
                                put("type", "image")
                                put("data", screenshotBase64)
                                put("mime_type", "image/jpeg")
                            }
                        )
                    }
                )
            } else {
                put("input", prompt)
            }
            put("response_format", GEMINI_RESPONSE_FORMAT)
            put(
                "generation_config",
                buildJsonObject {
                    put("max_output_tokens", 420)
                    if (thinkingLevel != null) {
                        put("thinking_level", thinkingLevel)
                    }
                }
            )
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", provider.apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(jsonMediaType))
            .build()

        val respBody = executeRequest(req).second
        return extractGeminiText(respBody) ?: ""
    }

    private fun callOpenAiCompatible(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String,
        screenshotBase64: String?,
        skipJsonMode: Boolean
    ): String {
        val base = provider.baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw AiApiException("Missing base URL")
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val resp = if (skipJsonMode) {
            sendOpenAiRequest(url, provider.apiKey, model, sysPrompt, prompt, useJsonMode = false, screenshotBase64 = null)
        } else {
            try {
                sendOpenAiRequest(url, provider.apiKey, model, sysPrompt, prompt, useJsonMode = true, screenshotBase64 = screenshotBase64)
            } catch (e: AiApiException) {
                val msg = e.message.orEmpty().lowercase()
                if (msg.contains("image") || msg.contains("vision") || msg.contains("multimodal") || msg.contains("content")) {
                    // Model is text-only: fall back cleanly without screenshot
                    sendOpenAiRequest(url, provider.apiKey, model, sysPrompt, prompt, useJsonMode = true, screenshotBase64 = null)
                } else if (msg.contains("json") || msg.contains("validate") || msg.contains("response_format")) {
                    sendOpenAiRequest(url, provider.apiKey, model, sysPrompt, prompt, useJsonMode = false, screenshotBase64 = null)
                } else {
                    throw e
                }
            }
        }

        return extractOpenAiText(resp) ?: ""
    }

    private fun sendOpenAiRequest(
        url: String,
        apiKey: String,
        model: String,
        sysPrompt: String,
        prompt: String,
        useJsonMode: Boolean,
        screenshotBase64: String? = null
    ): String {
        val bodyObj = buildJsonObject {
            put("model", model)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", sysPrompt) })
                    if (screenshotBase64 != null) {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put(
                                    "content",
                                    buildJsonArray {
                                        add(buildJsonObject { put("type", "text"); put("text", prompt) })
                                        add(
                                            buildJsonObject {
                                                put("type", "image_url")
                                                put(
                                                    "image_url",
                                                    buildJsonObject {
                                                        put("url", "data:image/jpeg;base64,$screenshotBase64")
                                                    }
                                                )
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    } else {
                        add(buildJsonObject { put("role", "user"); put("content", prompt) })
                    }
                }
            )
            put("max_tokens", 420)
            put("temperature", 0.15)
            if (useJsonMode) {
                put("response_format", buildJsonObject { put("type", "json_object") })
            }
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(jsonMediaType))

        if (apiKey.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer ${apiKey.trim()}")
        }

        return executeRequest(reqBuilder.build()).second
    }

    private fun extractOpenAiText(respBody: String): String? {
        val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull() ?: return null
        return root["choices"]
            ?.jsonArray
            ?.firstOrNull()
            ?.jsonObject
            ?.get("message")
            ?.jsonObject
            ?.get("content")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun callAnthropic(
        provider: ProviderConfig,
        model: String,
        sysPrompt: String,
        prompt: String
    ): String {
        val base = provider.baseUrl.trim().trimEnd('/').ifEmpty { "https://api.anthropic.com/v1" }
        val url = if (base.endsWith("/messages")) base else "$base/messages"

        val bodyObj = buildJsonObject {
            put("model", model)
            put("max_tokens", 420)
            put("system", sysPrompt)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "user"); put("content", prompt) })
                }
            )
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("x-api-key", provider.apiKey.trim())
            .addHeader("anthropic-version", "2023-06-01")
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(jsonMediaType))
            .build()

        val respBody = executeRequest(req).second
        val root = runCatching { json.parseToJsonElement(respBody).jsonObject }
            .getOrNull() ?: return ""
        return root["content"]
            ?.jsonArray
            ?.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                    obj["text"]?.jsonPrimitive?.contentOrNull
                } else null
            }
            ?.joinToString("")
            ?.trim()
            .orEmpty()
    }

    private fun executeRequest(request: Request): Pair<Int, String> {
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw AiApiException(parseErrorMessage(response.code, body))
                }
                response.code to body
            }
        } catch (e: AiApiException) {
            throw e
        } catch (_: IOException) {
            throw AiApiException("Can't reach the server right now. Check your internet.")
        }
    }

    private fun buildPrompt(
        command: String,
        currentApp: String,
        screenJson: String,
        history: List<HistoryStep>,
        stepIndex: Int,
        maxSteps: Int,
        screenUnchanged: Boolean,
        consecutiveScrolls: Int,
        repeatWarning: String,
        recentConversation: List<Pair<MessageRole, String>> = emptyList()
    ): String {
        val historyBlock = if (history.isEmpty()) {
            "none"
        } else {
            history.takeLast(5).joinToString("\n") { step ->
                "${step.index}.${step.actionSummary}=>${step.result}"
            }
        }

        return buildString(screenJson.length + 340) {
            if (recentConversation.isNotEmpty()) {
                append("Recent chat:\n")
                recentConversation.takeLast(4).forEach { (role, text) ->
                    append(if (role == MessageRole.USER) "U:" else "A:").append(text.take(120)).append('\n')
                }
            }
            append("Goal: ").append(command).append('\n')
            append("CURRENT APP: ").append(currentApp.ifBlank { "unknown" }).append('\n')
            append("Step ").append(stepIndex).append('/').append(maxSteps)
            if (screenUnchanged) append(" [Screen unchanged]")
            if (consecutiveScrolls >= 2) append(" [Do NOT scroll again — use open_setting, open_app, back, or done]")
            if (repeatWarning.isNotBlank()) append(" [").append(repeatWarning).append(']')
            append("\nHist:\n").append(historyBlock)
            append("\nUI:\n").append(screenJson)
            append("\nRespond with ONLY one JSON object.")
        }
    }

    private fun extractGeminiText(responseBody: String): String? {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }
            .getOrNull() ?: return null

        val steps = root["steps"]?.jsonArray
        if (steps != null) {
            for (i in steps.size - 1 downTo 0) {
                val stepObj = steps[i] as? JsonObject ?: continue
                if (stepObj["type"]?.jsonPrimitive?.contentOrNull == "model_output") {
                    val content = stepObj["content"] as? JsonArray ?: continue
                    val combined = content.mapNotNull { part ->
                        val partObj = part as? JsonObject ?: return@mapNotNull null
                        if (partObj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                            partObj["text"]?.jsonPrimitive?.contentOrNull
                        } else null
                    }.joinToString("").trim()
                    if (combined.isNotEmpty()) return combined
                }
            }
        }

        val outputs = root["outputs"]?.jsonArray
        if (outputs != null) {
            for (i in outputs.size - 1 downTo 0) {
                val outObj = outputs[i] as? JsonObject ?: continue
                val text = outObj["text"]?.jsonPrimitive?.contentOrNull?.trim()
                if (!text.isNullOrEmpty()) return text
            }
        }

        return root["output_text"]?.jsonPrimitive?.contentOrNull?.trim()
    }

    private fun parseAction(rawText: String): AgentAction {
        // Strip <think>...</think> reasoning tags and code fences
        val stripped = rawText
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace("```json", "")
            .replace("```", "")
            .trim()

        val obj = extractBestJsonObject(stripped)
            ?: throw AiApiException("Invalid JSON reply")

        val actionName = (
            obj["action"]?.jsonPrimitive?.contentOrNull
                ?: obj["type"]?.jsonPrimitive?.contentOrNull
                ?: obj["tool"]?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull
            )
            ?.trim()
            ?.lowercase()
            ?: throw AiApiException("Missing action")

        val thought = obj["thought"]?.jsonPrimitive?.contentOrNull.orEmpty().take(48)

        return when (actionName) {
            "click_node", "click" -> {
                val id = readInt(obj, "id", "node_id", "target_id")
                    ?: throw AiApiException("Missing node id")
                AgentAction.ClickNode(id = id, thought = thought)
            }
            "tap" -> {
                val x = readInt(obj, "x") ?: throw AiApiException("Missing tap x")
                val y = readInt(obj, "y") ?: throw AiApiException("Missing tap y")
                AgentAction.Tap(x = x, y = y, thought = thought)
            }
            "type_text", "type", "input" -> {
                val id = readInt(obj, "id", "node_id")
                    ?: throw AiApiException("Missing input id")
                val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                AgentAction.TypeText(id = id, text = text, thought = thought)
            }
            "scroll", "swipe" -> {
                val dir = when (obj["direction"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                    "up" -> ScrollDirection.UP
                    "left" -> ScrollDirection.LEFT
                    "right" -> ScrollDirection.RIGHT
                    else -> ScrollDirection.DOWN
                }
                AgentAction.Scroll(direction = dir, thought = thought)
            }
            "back" -> AgentAction.Back(thought = thought)
            "home" -> AgentAction.Home(thought = thought)
            "open_app", "launch_app" -> {
                val target = (
                    obj["package_or_name"]?.jsonPrimitive?.contentOrNull
                        ?: obj["app"]?.jsonPrimitive?.contentOrNull
                        ?: obj["package"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty()
                if (target.isEmpty()) throw AiApiException("Missing app name")
                AgentAction.OpenApp(packageOrName = target, thought = thought)
            }
            "close_app", "exit_app", "quit_app" -> {
                val target = (
                    obj["package_or_name"]?.jsonPrimitive?.contentOrNull
                        ?: obj["app"]?.jsonPrimitive?.contentOrNull
                        ?: obj["package"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty()
                AgentAction.CloseApp(packageOrName = target, thought = thought)
            }
            "take_screenshot", "screenshot", "capture_screen" -> {
                AgentAction.TakeScreenshot(thought = thought)
            }
            "save_memory", "remember" -> {
                val note = (
                    obj["note"]?.jsonPrimitive?.contentOrNull
                        ?: obj["text"]?.jsonPrimitive?.contentOrNull
                        ?: obj["summary"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty()
                if (note.isEmpty()) throw AiApiException("Missing memory note")
                AgentAction.SaveMemory(note = note, thought = thought)
            }
            "forget_memory", "forget" -> {
                val query = (
                    obj["query"]?.jsonPrimitive?.contentOrNull
                        ?: obj["note"]?.jsonPrimitive?.contentOrNull
                        ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty()
                if (query.isEmpty()) throw AiApiException("Missing forget query")
                AgentAction.ForgetMemory(query = query, thought = thought)
            }
            "highlight", "draw", "circle", "box", "square", "arrow", "point" -> {
                val shapeRaw = (obj["shape"]?.jsonPrimitive?.contentOrNull ?: actionName).lowercase()
                val shape = when {
                    shapeRaw.contains("arrow") || shapeRaw.contains("point") -> HighlightShape.ARROW
                    shapeRaw.contains("box") || shapeRaw.contains("square") || shapeRaw.contains("rect") -> HighlightShape.BOX
                    else -> HighlightShape.CIRCLE
                }
                val id = readInt(obj, "id", "node_id", "target_id")
                val x = readInt(obj, "x") ?: 0
                val y = readInt(obj, "y") ?: 0
                val w = readInt(obj, "width", "w") ?: 0
                val h = readInt(obj, "height", "h") ?: 0
                val ex = readInt(obj, "end_x", "endX") ?: 0
                val ey = readInt(obj, "end_y", "endY") ?: 0
                val label = (obj["label"]?.jsonPrimitive?.contentOrNull ?: obj["text"]?.jsonPrimitive?.contentOrNull).orEmpty().take(28)
                AgentAction.Highlight(
                    shape = shape,
                    id = id,
                    x = x,
                    y = y,
                    width = w,
                    height = h,
                    endX = ex,
                    endY = ey,
                    label = label,
                    thought = thought
                )
            }
            "open_setting", "open_settings" -> {
                val setting = (
                    obj["setting"]?.jsonPrimitive?.contentOrNull
                        ?: obj["package_or_name"]?.jsonPrimitive?.contentOrNull
                        ?: obj["target"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty()
                if (setting.isEmpty()) throw AiApiException("Missing setting name")
                AgentAction.OpenSetting(settingName = setting, thought = thought)
            }
            "ask_confirm", "confirm" -> {
                val reason = (
                    obj["reason"]?.jsonPrimitive?.contentOrNull
                        ?: obj["message"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty().ifEmpty { "Want me to go ahead with that?" }
                AgentAction.AskConfirm(reason = reason, thought = thought)
            }
            "done", "finish", "complete", "reply" -> {
                val summary = (
                    obj["summary"]?.jsonPrimitive?.contentOrNull
                        ?: obj["message"]?.jsonPrimitive?.contentOrNull
                        ?: obj["reply"]?.jsonPrimitive?.contentOrNull
                        ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty().ifEmpty { "All set." }
                AgentAction.Done(summary = summary, thought = thought)
            }
            else -> throw AiApiException("Unknown action: $actionName")
        }
    }

    private fun extractBestJsonObject(text: String): JsonObject? {
        // Direct parse attempt first
        runCatching { return json.parseToJsonElement(text).jsonObject }

        // Repair trailing commas and extract brace-balanced JSON candidates
        val candidates = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escape = false
        for (i in text.indices) {
            val c = text[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\' && inString) {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (c == '{') {
                if (depth == 0) start = i
                depth++
            } else if (c == '}' && depth > 0) {
                depth--
                if (depth == 0 && start >= 0) {
                    candidates.add(text.substring(start, i + 1))
                    start = -1
                }
            }
        }

        for (raw in candidates.asReversed()) {
            val repaired = raw
                .replace(Regex(",\\s*([}\\]])"), "$1")
                .replace("\n", " ")
                .replace("\r", " ")
            val parsed = runCatching { json.parseToJsonElement(repaired).jsonObject }.getOrNull()
            if (parsed != null && (parsed.containsKey("action") || parsed.containsKey("type") || parsed.containsKey("summary"))) {
                return parsed
            }
        }

        // Last-resort substring between first '{' and last '}'
        val first = text.indexOf('{')
        val last = text.lastIndexOf('}')
        if (first >= 0 && last > first) {
            val sub = text.substring(first, last + 1)
                .replace(Regex(",\\s*([}\\]])"), "$1")
            return runCatching { json.parseToJsonElement(sub).jsonObject }.getOrNull()
        }
        return null
    }

    private fun readInt(obj: JsonObject, vararg keys: String): Int? {
        for (key in keys) {
            val prim = obj[key]?.jsonPrimitive ?: continue
            prim.intOrNull?.let { return it }
            prim.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun parseErrorMessage(code: Int, body: String): String {
        val parsed = runCatching {
            val errObj = json.parseToJsonElement(body).jsonObject["error"]
            when (errObj) {
                is JsonObject -> errObj["message"]?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> errObj.contentOrNull
                else -> null
            }
        }.getOrNull()

        return when (code) {
            400 -> parsed?.take(80) ?: "Bad request"
            401, 403 -> "Your API key didn't work. Check Settings."
            404 -> "That model wasn't found. Try another one."
            429 -> "Rate limit hit — give it a moment."
            in 500..599 -> "The server's busy right now. Try again in a second."
            else -> parsed?.take(80) ?: "HTTP $code"
        }
    }

    companion object {
        private val GEMINI_RESPONSE_FORMAT = buildJsonObject {
            put("type", "text")
            put("mime_type", "application/json")
            put(
                "schema",
                buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put(
                                "action",
                                buildJsonObject {
                                    put("type", "string")
                                    put(
                                        "enum",
                                        buildJsonArray {
                                            add(JsonPrimitive("tap"))
                                            add(JsonPrimitive("click_node"))
                                            add(JsonPrimitive("type_text"))
                                            add(JsonPrimitive("scroll"))
                                            add(JsonPrimitive("back"))
                                            add(JsonPrimitive("home"))
                                            add(JsonPrimitive("open_app"))
                                            add(JsonPrimitive("close_app"))
                                            add(JsonPrimitive("take_screenshot"))
                                            add(JsonPrimitive("open_setting"))
                                            add(JsonPrimitive("save_memory"))
                                            add(JsonPrimitive("forget_memory"))
                                            add(JsonPrimitive("highlight"))
                                            add(JsonPrimitive("ask_confirm"))
                                            add(JsonPrimitive("done"))
                                        }
                                    )
                                }
                            )
                            put("id", buildJsonObject { put("type", "integer") })
                            put("x", buildJsonObject { put("type", "integer") })
                            put("y", buildJsonObject { put("type", "integer") })
                            put("width", buildJsonObject { put("type", "integer") })
                            put("height", buildJsonObject { put("type", "integer") })
                            put("end_x", buildJsonObject { put("type", "integer") })
                            put("end_y", buildJsonObject { put("type", "integer") })
                            put("shape", buildJsonObject { put("type", "string") })
                            put("label", buildJsonObject { put("type", "string") })
                            put("text", buildJsonObject { put("type", "string") })
                            put("note", buildJsonObject { put("type", "string") })
                            put("query", buildJsonObject { put("type", "string") })
                            put(
                                "direction",
                                buildJsonObject {
                                    put("type", "string")
                                    put(
                                        "enum",
                                        buildJsonArray {
                                            add(JsonPrimitive("up"))
                                            add(JsonPrimitive("down"))
                                            add(JsonPrimitive("left"))
                                            add(JsonPrimitive("right"))
                                        }
                                    )
                                }
                            )
                            put("package_or_name", buildJsonObject { put("type", "string") })
                            put("setting", buildJsonObject { put("type", "string") })
                            put("reason", buildJsonObject { put("type", "string") })
                            put("summary", buildJsonObject { put("type", "string") })
                        }
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("action")) })
                }
            )
        }
    }
}
