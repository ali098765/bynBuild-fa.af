package com.livedub.live_dub_gemini

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object Gemini {
    class HttpEx(val code: Int, val body: String) : Exception("HTTP $code")

    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/"

    private fun open(url: String, key: String, post: Boolean): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 45000
        c.setRequestProperty("x-goog-api-key", key)
        if (post) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
        }
        return c
    }

    private fun read(c: HttpURLConnection): String {
        val code = c.responseCode
        val s = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw HttpEx(code, s)
        return s
    }

    fun errMsg(body: String): String = try {
        JSONObject(body).getJSONObject("error").optString("message").take(120)
    } catch (e: Exception) { body.take(120) }

    /** Returns {language, original, translation} or null when nothing came back. */
    fun translate(key: String, model: String, wav: ByteArray, prompt: String): JSONObject? {
        val schema = JSONObject().put("type", "OBJECT")
            .put("properties", JSONObject()
                .put("language", JSONObject().put("type", "STRING"))
                .put("original", JSONObject().put("type", "STRING"))
                .put("translation", JSONObject().put("type", "STRING")))
            .put("required", JSONArray(listOf("language", "original", "translation")))
        val safety = JSONArray()
        for (cat in listOf("HARM_CATEGORY_HARASSMENT", "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT"))
            safety.put(JSONObject().put("category", cat).put("threshold", "BLOCK_NONE"))
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "audio/wav")
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject()
                .put("temperature", 0.2)
                .put("responseMimeType", "application/json")
                .put("responseSchema", schema))
            .put("safetySettings", safety)
        val name = model.trim().removePrefix("models/")
        val c = open(BASE + "models/" + name + ":generateContent", key, true)
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val resp = JSONObject(read(c))
        val cands = resp.optJSONArray("candidates") ?: return null
        if (cands.length() == 0) return null
        val ps = cands.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until ps.length()) {
            val p = ps.getJSONObject(i)
            if (!p.optBoolean("thought", false)) sb.append(p.optString("text"))
        }
        var t = sb.toString().trim()
        if (t.startsWith("```")) t = t.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return try { JSONObject(t) } catch (e: Exception) { null }
    }

    fun listModels(key: String): List<String> {
        val r = JSONObject(read(open(BASE + "models?pageSize=200", key, false)))
        val a = r.optJSONArray("models") ?: return emptyList()
        val bad = listOf("tts", "image", "embed", "live", "robotics", "imagen", "veo", "audio")
        val out = ArrayList<String>()
        for (i in 0 until a.length()) {
            val m = a.getJSONObject(i)
            val name = m.optString("name").removePrefix("models/")
            val ms = m.optJSONArray("supportedGenerationMethods")
            var ok = false
            if (ms != null) for (j in 0 until ms.length()) if (ms.getString(j) == "generateContent") ok = true
            if (ok && name.startsWith("gemini") && bad.none { name.contains(it) }) out.add(name)
        }
        return out.sorted()
    }
}
