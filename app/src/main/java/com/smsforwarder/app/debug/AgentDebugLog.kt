package com.smsforwarder.app.debug

import android.content.Context
import android.util.Base64
import android.util.Log
import com.smsforwarder.app.data.Prefs
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Debug logger — **on-device file only**.
 * Use Copy debug log / Copy short log → paste in chat.
 * Short form is gzip + Base64 (not encryption) with prefix [COMPACT_PREFIX].
 */
object AgentDebugLog {
    private const val TAG = "AgentDebug"
    private const val SESSION = "d2c7ac"
    private const val LOG_FILE = "debug-d2c7ac.ndjson"
    /** Magic prefix for compact paste (gzip → Base64 URL-safe). */
    const val COMPACT_PREFIX = "SFDBG1:"
    private val io = Executors.newSingleThreadExecutor()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var roleHint: String = "?"

    fun init(context: Context) {
        appContext = context.applicationContext
        refreshRole()
    }

    fun refreshRole() {
        val ctx = appContext ?: return
        roleHint = runCatching {
            Prefs(ctx).role.name
        }.getOrDefault("?")
    }

    fun logFile(context: Context = requireNotNull(appContext)): File {
        // External files dir is shared across :recv and main process
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, LOG_FILE)
    }

    fun readAll(context: Context = requireNotNull(appContext)): String {
        val f = logFile(context)
        return if (f.exists()) f.readText() else ""
    }

    fun lineCount(context: Context = requireNotNull(appContext)): Int {
        val text = readAll(context)
        if (text.isBlank()) return 0
        return text.lines().count { it.isNotBlank() }
    }

    fun clear(context: Context = requireNotNull(appContext)) {
        logFile(context).writeText("")
    }

    /**
     * Compact export for chat paste: `SFDBG1:` + Base64URL(gzip(NDJSON)).
     * Empty log → empty string.
     */
    fun exportCompact(context: Context = requireNotNull(appContext)): String {
        val raw = readAll(context)
        if (raw.isBlank()) return ""
        val gzipped = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gzip ->
                gzip.write(raw.toByteArray(Charsets.UTF_8))
            }
            bos.toByteArray()
        }
        val b64 = Base64.encodeToString(
            gzipped,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return COMPACT_PREFIX + b64
    }

    /**
     * Expand compact paste or pass through raw NDJSON.
     * @throws IllegalArgumentException when the text is neither compact nor NDJSON.
     */
    fun importCompact(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith(COMPACT_PREFIX)) {
            val payload = trimmed.removePrefix(COMPACT_PREFIX).trim()
            require(payload.isNotEmpty()) { "Short log payload is empty" }
            val gzipped = try {
                Base64.decode(
                    payload,
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                )
            } catch (_: IllegalArgumentException) {
                // Retry with standard Base64 in case a messenger rewrote URL-safe chars.
                Base64.decode(payload, Base64.DEFAULT)
            }
            return GZIPInputStream(ByteArrayInputStream(gzipped)).use { gis ->
                gis.readBytes().toString(Charsets.UTF_8)
            }
        }
        if (trimmed.startsWith("{")) {
            return trimmed
        }
        throw IllegalArgumentException(
            "Not a short log ($COMPACT_PREFIX…) or NDJSON — copy again from the app"
        )
    }

    fun log(
        hypothesisId: String,
        location: String,
        message: String,
        data: Map<String, Any?> = emptyMap(),
        runId: String = "pre-fix",
        onResult: ((ok: Boolean, detail: String) -> Unit)? = null
    ) {
        if (roleHint == "?" || roleHint == "NONE") {
            refreshRole()
        }
        val payload = JSONObject()
            .put("sessionId", SESSION)
            .put("role", roleHint)
            .put("runId", runId)
            .put("hypothesisId", hypothesisId)
            .put("location", location)
            .put("message", message)
            .put("timestamp", System.currentTimeMillis())
            .put("data", JSONObject(data.mapValues { it.value?.toString() ?: "null" }))
        val body = payload.toString()
        Log.i(TAG, body)

        io.execute {
            try {
                val ctx = appContext
                if (ctx == null) {
                    onResult?.invoke(false, "App context missing")
                    return@execute
                }
                logFile(ctx).appendText(body + "\n")
                val n = lineCount(ctx)
                onResult?.invoke(true, "Saved on phone ($n lines). Tap Copy short log → paste in chat.")
            } catch (e: Exception) {
                onResult?.invoke(false, "File write failed: ${e.message}")
            }
        }
    }

    fun sendTestPing(onResult: (ok: Boolean, detail: String) -> Unit) {
        log(
            hypothesisId = "PING",
            location = "AgentDebugLog.sendTestPing",
            message = "Manual debug ping (on-device file)",
            data = mapOf("source" to "debug_button", "note" to "no_http"),
            runId = "ping",
            onResult = onResult
        )
    }
}
