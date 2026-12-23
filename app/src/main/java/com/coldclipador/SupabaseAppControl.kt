package com.coldclipador

import android.content.Context
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * Consulta o estado remoto em public.app_control.
 * Usa ETag para evitar baixar novamente o mesmo estado quando o servidor
 * informa que a representação não mudou.
 */
object SupabaseAppControl {
    private const val PROJECT_URL = "https://kkiqfepxrkdjkjknnjoz.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_Dame9qzZt-41FOlDOVPKLA_shg1XiRS"
    private const val PREFS = "supabase_control_cache"
    private const val KEY_STATUS = "last_status"
    private const val KEY_ETAG = "etag"
    private const val KEY_CHECKED_AT = "checked_at"
    private const val CACHE_TTL_MS = 3000L

    /**
     * true = ativo; false = desativado; null = não foi possível consultar.
     * A sincronização impede que Activity e Service façam a mesma consulta ao mesmo tempo.
     */
    @Synchronized
    fun isAppActive(context: Context): Boolean? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val checkedAt = prefs.getLong(KEY_CHECKED_AT, 0L)
        if (prefs.contains(KEY_STATUS) && now >= checkedAt && now - checkedAt < CACHE_TTL_MS) {
            return prefs.getBoolean(KEY_STATUS, false)
        }
        var connection: HttpURLConnection? = null
        return try {
            val endpoint = URL(
                "$PROJECT_URL/rest/v1/app_control?select=status&order=id.desc&limit=1"
            )
            connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
                useCaches = false
                setRequestProperty("apikey", PUBLISHABLE_KEY)
                setRequestProperty("Authorization", "Bearer $PUBLISHABLE_KEY")
                setRequestProperty("Accept", "application/json")
                prefs.getString(KEY_ETAG, null)?.takeIf { it.isNotBlank() }?.let {
                    setRequestProperty("If-None-Match", it)
                }
            }

            when (connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (prefs.contains(KEY_STATUS)) {
                        prefs.edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
                        prefs.getBoolean(KEY_STATUS, false)
                    } else null
                }
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val rows = JSONArray(body)
                    val active = if (rows.length() == 0) {
                        false
                    } else {
                        rows.getJSONObject(0).optString("status")
                            .equals("active", ignoreCase = true)
                    }
                    val etag = connection.getHeaderField("ETag")
                    prefs.edit().putBoolean(KEY_STATUS, active)
                        .putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply {
                            if (etag.isNullOrBlank()) remove(KEY_ETAG) else putString(KEY_ETAG, etag)
                        }
                    active
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
