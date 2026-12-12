package tools.fmc.aichat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class DeepSeekClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("cmf_ai_chat", Context.MODE_PRIVATE)

    fun stream(prompt: String, onText: (String) -> Unit): String {
        val apiKey = SecureConfig.apiKey(context) ?: error("Enter a DeepSeek API key")
        val model = SecureConfig.model(context)
        require(SecureConfig.validModel(model)) { "Unknown DeepSeek model" }
        val history = runCatching { JSONArray(prefs.getString("history", "[]")) }.getOrElse { JSONArray() }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content",
            "Reply clearly in the user's language. Use plain text for the watch. Write formulas in ASCII using sqrt(), ^, *, / and =. Put each step of a solution on a separate line."))
        for (i in 0 until history.length()) messages.put(history.getJSONObject(i))
        messages.put(JSONObject().put("role", "user").put("content", prompt))
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", true)
            .put("thinking", JSONObject().put("type", "disabled"))
            .put("max_tokens", 4096)

        val connection = (URL("https://api.deepseek.com/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 20_000; readTimeout = 180_000; doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
        }
        connection.outputStream.use { it.write(body.toString().toByteArray()) }
        if (connection.responseCode !in 200..299) {
            val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val reason = when (connection.responseCode) {
                401 -> "Invalid DeepSeek API key"
                402 -> "Insufficient DeepSeek balance"
                429 -> "DeepSeek rate limit reached"
                500, 502, 503 -> "DeepSeek is temporarily unavailable"
                else -> "DeepSeek HTTP ${connection.responseCode}"
            }
            error("$reason${if (detail.isBlank()) "" else ": ${detail.take(180)}"}")
        }
        val answer = StringBuilder()
        BufferedReader(InputStreamReader(connection.inputStream)).useLines { lines ->
            lines.forEach { line ->
                if (!line.startsWith("data: ")) return@forEach
                val data = line.removePrefix("data: ")
                if (data == "[DONE]") return@forEach
                val json = runCatching { JSONObject(data) }.getOrNull() ?: return@forEach
                json.optJSONObject("error")?.let { error(it.optString("message", "DeepSeek error")) }
                val delta = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                // In thinking-mode chunks DeepSeek sends content:null next to
                // reasoning_content. JSONObject.optString(null) returns the
                // literal "null", which must never reach the watch transcript.
                val text = (delta?.opt("content") as? String).orEmpty()
                if (text.isNotEmpty()) { answer.append(text); onText(text) }
            }
        }
        if (answer.isEmpty()) error("DeepSeek returned an empty reply")
        remember(history, prompt, answer.toString())
        return answer.toString()
    }

    private fun remember(history: JSONArray, prompt: String, answer: String) {
        history.put(JSONObject().put("role", "user").put("content", prompt))
        history.put(JSONObject().put("role", "assistant").put("content", answer))
        val trimmed = JSONArray()
        val from = (history.length() - 20).coerceAtLeast(0)
        for (i in from until history.length()) trimmed.put(history.getJSONObject(i))
        prefs.edit().putString("history", trimmed.toString()).apply()
    }
}
