package com.ret.hdrbooster

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class CoinApiResult(val success: Boolean, val balance: Int = 0, val error: String? = null)

object CoinApi {
    private const val ENDPOINT = "https://yjqoenexcqttkgbbkuqq.supabase.co/functions/v1/hdr-booster-coins"
    private const val PUBLISHABLE_KEY = "sb_publishable_llctedx7Et_qP32670a1ag_LJvh2oFG"

    fun request(action: String, code: String, exportId: String? = null): CoinApiResult {
        val connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12000
            readTimeout = 12000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("apikey", PUBLISHABLE_KEY)
        }
        return try {
            val body = JSONObject().put("action", action).put("code", code)
            if (exportId != null) body.put("exportId", exportId)
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = JSONObject(response.ifBlank { "{}" })
            if (connection.responseCode in 200..299 && json.optBoolean("success")) {
                CoinApiResult(true, json.optInt("balance", 0))
            } else {
                CoinApiResult(false, json.optInt("balance", 0), json.optString("error", "Request failed"))
            }
        } finally {
            connection.disconnect()
        }
    }
}
