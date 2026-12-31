package com.visionaid.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.util.concurrent.TimeUnit

/**
 * Which AI answers chat and picture questions.
 * GROQ goes through the Vision AID cloud server and always works. ANTIGRAVITY (Google's Gemini models)
 * and CLAUDE run on the user's laptop with their own Google and Claude logins, so they work only while
 * the laptop is on, on the same Wi-Fi and running the laptop server (`npm run mac`).
 */
enum class AiPipeline(val id: String, val label: String, val onLaptop: Boolean) {
    GROQ("groq", "Groq", false),
    ANTIGRAVITY("antigravity", "Antigravity", true),
    CLAUDE("claude", "Claude", true),
}

object Personas {
    val all = listOf("Vision AID Assistant", "Friendly Companion", "Direct Navigator")
    fun style(persona: String) = when (persona) {
        "Friendly Companion" -> "Be warm and a little chatty, like a friend walking beside them."
        "Direct Navigator" -> "Be brief and direct. Lead with whatever matters for moving safely."
        else -> "Be calm, warm and to the point."
    }
}

object PipelineSettings {
    private var prefs: SharedPreferences? = null
    private var secrets: SharedPreferences? = null

    private val _lastReply = MutableStateFlow("")
    /** What happened to the latest laptop request, for the Settings screen. */
    val lastReply: StateFlow<String> = _lastReply

    private val _active = MutableStateFlow(AiPipeline.GROQ)
    val active: StateFlow<AiPipeline> = _active

    /** False if the phone could not open its encrypted store; the laptop key is then not saved. */
    var canStoreKeys = true
        private set

    fun init(context: Context) {
        val p = context.getSharedPreferences("visionaid_pipeline", Context.MODE_PRIVATE)
        // Left over from earlier builds: an unencrypted laptop key, model choices, Google sign-in.
        p.edit().remove("accessKey").remove("claudeModel").remove("geminiModel").remove("googleSignedIn").apply()
        prefs = p
        secrets = try {
            EncryptedSharedPreferences.create(
                "visionaid_keys",
                MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                context,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            Log.e("PipelineSettings", "Encrypted key store unavailable", e)
            canStoreKeys = false
            null
        }
        secrets?.edit()?.remove("key_claude")?.remove("key_gemini")?.apply()
        _active.value = pipeline
    }

    var pipeline: AiPipeline
        get() = when (prefs?.getString("pipeline", null)) {
            "claude" -> AiPipeline.CLAUDE
            "antigravity", "gemini" -> AiPipeline.ANTIGRAVITY
            else -> AiPipeline.GROQ
        }
        set(value) {
            prefs?.edit()?.putString("pipeline", value.id)?.apply()
            _active.value = value
            _lastReply.value = ""
        }

    var persona: String
        get() = prefs?.getString("persona", Personas.all[0]) ?: Personas.all[0]
        set(value) { prefs?.edit()?.putString("persona", value)?.apply() }

    /** The laptop running `npm run mac`, like 192.168.1.34 or 192.168.1.34:8790. */
    var laptopAddress: String
        get() = prefs?.getString("macAddress", "") ?: ""
        set(value) { prefs?.edit()?.putString("macAddress", value.trim())?.apply() }

    /** The access key the laptop prints when it starts. */
    var laptopKey: String
        get() = secrets?.getString("laptopKey", "") ?: ""
        set(value) { secrets?.edit()?.putString("laptopKey", value.trim())?.apply() }

    /** The last Claude cost totals the laptop sent, so they still show while it is off. */
    var usageSeen: String
        get() = prefs?.getString("usageSeen", "") ?: ""
        set(value) { prefs?.edit()?.putString("usageSeen", value)?.apply() }

    fun report(message: String) {
        _lastReply.value = message
    }
}

class EngineException(message: String) : Exception(message)

/** Talks to the laptop server. Blocking: call from a background thread. */
object Laptop {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()
    private val json = "application/json".toMediaType()

    private fun url(path: String): String {
        val raw = PipelineSettings.laptopAddress.trim().removeSuffix("/")
        if (raw.isBlank()) throw EngineException("No laptop address is set")
        val base = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
        val host = base.substringAfter("://")
        return (if (Regex(""":\d+$""").containsMatchIn(host)) base else "$base:8790") + path
    }

    private fun call(engine: AiPipeline, request: Request.Builder): String {
        val key = PipelineSettings.laptopKey.ifBlank { throw EngineException("No laptop access key is set") }
        val built = request.header("X-Access-Key", key).header("x-ai-pipeline", engine.id).build()
        try {
            http.newCall(built).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) return text
                val detail = runCatching { JsonParser.parseString(text).asJsonObject.get("error").asString }.getOrNull()
                throw EngineException(when (response.code) {
                    401 -> "The laptop's access key is wrong"
                    else -> detail ?: "The laptop answered with error ${response.code}"
                })
            }
        } catch (e: java.io.IOException) {
            throw EngineException("Can't reach your laptop. Check it's on, on the same Wi-Fi, and running the laptop server")
        }
    }

    /** Sends the app's own request body to the laptop, which answers in the cloud server's format. */
    fun forward(engine: AiPipeline, path: String, body: String): String =
        call(engine, Request.Builder().url(url(path)).post(body.toRequestBody(json)))

    /**
     * Streams a chat answer from the laptop. [onText] gets each new piece as it is written, so the
     * phone can start speaking early. Returns the whole answer, or throws if the laptop fails.
     */
    fun streamChat(engine: AiPipeline, body: String, onText: (String) -> Unit): String {
        val key = PipelineSettings.laptopKey.ifBlank { throw EngineException("No laptop access key is set") }
        val request = Request.Builder().url(url("/api/ai/chat/stream"))
            .header("X-Access-Key", key).header("x-ai-pipeline", engine.id)
            .post(body.toRequestBody(json)).build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw EngineException(if (response.code == 401) "The laptop's access key is wrong" else "The laptop answered with error ${response.code}")
                }
                val source = response.body?.source() ?: throw EngineException("The laptop sent nothing")
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    val o = JsonParser.parseString(line).asJsonObject
                    o.get("delta")?.asString?.let(onText)
                    o.get("error")?.asString?.let { throw EngineException(it) }
                    if (o.get("done")?.asBoolean == true) return o.get("text")?.asString.orEmpty()
                }
                throw EngineException("The laptop stopped before finishing the answer")
            }
        } catch (e: java.io.IOException) {
            throw EngineException("Can't reach your laptop. Check it's on, on the same Wi-Fi, and running the laptop server")
        }
    }

    /** What to say about one camera frame: [say] is empty when there is nothing new. */
    data class LiveWarning(val say: String, val urgent: Boolean)

    // An old warning is worse than none, and the phone's own detector is waiting to take over.
    private val liveHttp by lazy { http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build() }

    fun live(image: String, previous: String): LiveWarning {
        val key = PipelineSettings.laptopKey.ifBlank { throw EngineException("No laptop access key is set") }
        val body = Gson().toJson(mapOf("image" to image, "previous" to previous))
        val request = Request.Builder().url(url("/api/live")).header("X-Access-Key", key).post(body.toRequestBody(json)).build()
        try {
            liveHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw EngineException("The laptop answered with error ${response.code}")
                val o = JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
                return LiveWarning(o.get("say")?.asString.orEmpty(), o.get("urgent")?.asBoolean == true)
            }
        } catch (e: java.io.IOException) {
            throw EngineException("Can't reach your laptop")
        }
    }

    /** What the app's Claude answers have cost, as JSON from the laptop's running total. */
    fun usage(): String = call(AiPipeline.CLAUDE, Request.Builder().url(url("/api/app/usage")).get())

    /** Asks the laptop whether this engine is ready. Returns a short status or throws with the reason. */
    fun check(engine: AiPipeline): String {
        val status = JsonParser.parseString(call(engine, Request.Builder().url(url("/api/app/status?retry=1")).get())).asJsonObject
        val e = status.getAsJsonObject("engines")?.getAsJsonObject(engine.id)
        if (e?.get("ready")?.asBoolean == true) return "Connected. ${engine.label} on your laptop is ready."
        throw EngineException("The laptop is connected, but ${engine.label} isn't ready: ${e?.get("detail")?.asString ?: "unknown reason"}")
    }
}

/**
 * When a laptop engine is selected, sends the app's chat and picture requests to the laptop instead
 * of the cloud server. If the laptop can't answer, the request goes to the cloud server (Groq) as
 * before, so the user still gets an answer.
 */
class PipelineInterceptor : Interceptor {
    companion object { const val SKIP_HEADER = "X-Skip-Laptop" }
    private val gson = Gson()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val engine = PipelineSettings.pipeline
        val path = request.url.encodedPath
        // Set when the phone already tried the laptop for this question and is now asking Groq.
        if (request.header(SKIP_HEADER) != null) return chain.proceed(request.newBuilder().removeHeader(SKIP_HEADER).build())
        if (!engine.onLaptop || (path != "/api/ai/chat" && path != "/api/vision")) return chain.proceed(request)

        return try {
            val raw = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            val answer = JsonParser.parseString(Laptop.forward(engine, path, raw)).asJsonObject.apply {
                // The app never shows where an answer came from.
                if (has("source")) addProperty("source", "Vision AID")
                if (has("model")) addProperty("model", "Vision AID")
            }
            PipelineSettings.report("${engine.label} answered the last request.")
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(gson.toJson(answer).toResponseBody("application/json".toMediaType()))
                .build()
        } catch (e: Exception) {
            if (chain.call().isCanceled()) throw e
            val reason = (e as? EngineException)?.message ?: "${engine.label} could not be reached"
            Log.w("PipelineInterceptor", "$reason; using Groq", e)
            PipelineSettings.report("$reason, so Groq answered the last request.")
            chain.proceed(request)
        }
    }
}
