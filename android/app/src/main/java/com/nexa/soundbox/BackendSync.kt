package com.nexa.soundbox

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object BackendSync {
    private const val BASE_URL = "https://nexa-soundbox-production.up.railway.app"
    private val executor = Executors.newSingleThreadExecutor()

    fun sendPaymentEvent(
        amount: Double,
        sender: String,
        utr: String?,
        sourceApp: String,
        bearerToken: String? = null,
        onComplete: ((Boolean, String?) -> Unit)? = null
    ) {
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$BASE_URL/api/payments/events")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    if (!bearerToken.isNullOrBlank()) {
                        setRequestProperty("Authorization", "Bearer $bearerToken")
                    }
                }

                val payload = JSONObject().apply {
                    put("amount", amount)
                    put("sender", sender)
                    put("utr", utr ?: JSONObject.NULL)
                    put("source_app", sourceApp)
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload.toString())
                    writer.flush()
                }

                val code = conn.responseCode
                val ok = code in 200..299
                onComplete?.invoke(ok, if (ok) null else "HTTP $code")
            } catch (e: Exception) {
                onComplete?.invoke(false, e.message)
            } finally {
                conn?.disconnect()
            }
        }
    }
}
