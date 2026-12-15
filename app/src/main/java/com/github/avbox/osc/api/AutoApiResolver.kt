package com.github.avbox.osc.api

import com.github.avbox.osc.base.App
import com.github.avbox.osc.io.FileUtils
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.ApiLineSignal
import com.github.avbox.osc.util.HistoryHelper
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import com.github.avbox.osc.util.MD5
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 自动获取影视接口。
 *
 * 候选地址来自两个地方（按优先级）：
 * 1. [REMOTE_LIST_URL]：远端维护的列表（格式与 auto_api.json 相同，{"urls":[...]}）。留空则不启用。
 * 2. assets/auto_api.json：随包内置的列表，用户也可以自行替换。
 *
 * 每一项既可以是一个完整接口配置（含 sites 的 JSON），也可以是一个"接口集合"（含 urls 的 JSON）。
 * 找到第一个能解析出 sites 的接口后，直接写入 KV 并落地配置缓存，随后启动流程会直接用它。
 */
object AutoApiResolver {

    private const val ASSET_NAME = "auto_api.json"

    /** 远端列表地址：填了之后优先用它（改列表不用重新打包），留空只用 assets/auto_api.json */
    private const val REMOTE_LIST_URL = ""

    private const val MAX_DEPOT_LINES = 6
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    sealed interface Result {
        data class Ok(val name: String, val url: String) : Result
        data class Skipped(val reason: String) : Result
        data class Failed(val reason: String) : Result
    }

    /** 启动流程里调用：只有当前没有配置接口时才动手 */
    suspend fun ensureConfigured(): Result = withContext(Dispatchers.IO) {
        if (KV.get(KVKeys.API_URL, "").isNotEmpty()) {
            return@withContext Result.Skipped("already-configured")
        }
        resolve()
    }

    /** 手动触发（设置页按钮）：不管当前是否已配置，都重新挑一个可用接口 */
    suspend fun resolve(): Result = withContext(Dispatchers.IO) {
        val candidates = loadCandidates()
        if (candidates.isEmpty()) {
            return@withContext Result.Skipped("empty-candidates")
        }
        var lastError = ""
        for (candidate in candidates) {
            val body = fetch(candidate.second)
            if (body == null) {
                lastError = "fetch-failed:" + candidate.second
                continue
            }
            val depotLines = parseDepot(body)
            if (depotLines.isNotEmpty()) {
                for (line in depotLines.take(MAX_DEPOT_LINES)) {
                    val lineUrl = HistoryHelper.apiLineUrl(line)
                    val lineName = HistoryHelper.apiLineName(line).ifEmpty { lineUrl }
                    val lineBody = fetch(lineUrl) ?: continue
                    if (!isUsableConfig(lineBody)) continue
                    commit(lineName, lineUrl, lineBody, lineUrl, depotLines)
                    return@withContext Result.Ok(lineName, lineUrl)
                }
                lastError = "depot-no-usable-line:" + candidate.second
                continue
            }
            if (!isUsableConfig(body)) {
                lastError = "config-unusable:" + candidate.second
                continue
            }
            commit(candidate.first, candidate.second, body, null, ArrayList())
            return@withContext Result.Ok(candidate.first, candidate.second)
        }
        Result.Failed(if (lastError.isEmpty()) "no-usable-candidate" else lastError)
    }

    // ------------------------------------------------------------------ 候选

    private fun loadCandidates(): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()

        fun add(name: String, url: String) {
            val cleanUrl = url.trim()
            if (cleanUrl.isEmpty() || !cleanUrl.startsWith("http")) return
            if (cleanUrl.contains("example.com")) return
            if (!seen.add(cleanUrl)) return
            result.add(name.trim().ifEmpty { cleanUrl } to cleanUrl)
        }

        if (REMOTE_LIST_URL.isNotBlank()) {
            val remote = fetch(REMOTE_LIST_URL)
            if (remote != null) {
                for (line in parseDepot(remote)) {
                    add(HistoryHelper.apiLineName(line), HistoryHelper.apiLineUrl(line))
                }
            }
        }
        for (entry in readAssetCandidates()) {
            add(entry.first, entry.second)
        }
        return result
    }

    private fun readAssetCandidates(): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        try {
            val text = FileUtils.asOpen(ASSET_NAME)
            if (text.isBlank()) return list
            if (text.trim().startsWith("{")) {
                for (line in parseDepot(text)) {
                    list.add(HistoryHelper.apiLineName(line) to HistoryHelper.apiLineUrl(line))
                }
                return list
            }
            // 也支持纯文本：一行一个地址，可用 "名称,地址"，# 或 // 开头为注释
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
                val parts = line.split(",", limit = 2)
                if (parts.size == 2) {
                    list.add(parts[0].trim() to parts[1].trim())
                } else {
                    list.add("" to line)
                }
            }
        } catch (th: Throwable) {
            AppLog.e("AutoApiResolver", th)
        }
        return list
    }

    /** 解析"接口集合"：{"urls":[{"name":"..","url":".."} 或 "地址"]} */
    private fun parseDepot(body: String): ArrayList<String> {
        val lines = ArrayList<String>()
        val json = jsonOf(body) ?: return lines
        if (json.has("sites")) return lines
        val urls: JsonArray = try {
            json.getAsJsonArray("urls")
        } catch (th: Throwable) {
            null
        } ?: return lines
        for (element in urls) {
            val lineUrl: String
            var lineName = ""
            if (element.isJsonPrimitive) {
                lineUrl = element.asString.trim()
            } else if (element.isJsonObject) {
                val obj = element.asJsonObject
                val urlEl = obj.get("url")
                if (urlEl == null || !urlEl.isJsonPrimitive) continue
                lineUrl = urlEl.asString.trim()
                val nameEl = obj.get("name")
                if (nameEl != null && nameEl.isJsonPrimitive) lineName = nameEl.asString.trim()
            } else {
                continue
            }
            if (lineUrl.isEmpty() || !lineUrl.startsWith("http")) continue
            lines.add(HistoryHelper.buildApiLine(lineName.ifEmpty { lineUrl }, lineUrl))
        }
        return lines
    }

    // ------------------------------------------------------------------ 校验/落地

    private fun isUsableConfig(body: String): Boolean {
        val json = jsonOf(body) ?: return false
        if (json.has("urls") && !json.has("sites")) return false
        val sites = try {
            json.getAsJsonArray("sites")
        } catch (th: Throwable) {
            null
        } ?: return false
        return sites.size() > 0
    }

    private fun jsonOf(body: String): JsonObject? {
        return try {
            val content = ApiConfig.FindResult(body, null) ?: body
            val trimmed = ConfigParser.trimJsonObject(content)
            if (!trimmed.startsWith("{")) return null
            val element = JsonParser.parseString(trimmed)
            if (!element.isJsonObject) null else element.asJsonObject
        } catch (th: Throwable) {
            null
        }
    }

    private fun commit(
        name: String,
        url: String,
        body: String,
        depotUrl: String?,
        depotLines: ArrayList<String>,
    ) {
        try {
            val app = App.getInstance()
            val md5 = MD5.encode(url)
            if (app != null && md5 != null) {
                FileUtils.saveCache(File(app.filesDir, md5), body)
            }
            KV.put(KVKeys.API_URL, url)
            HistoryHelper.setApiHistory(url)
            if (depotUrl != null && depotLines.isNotEmpty()) {
                KV.put(KVKeys.API_LINE_LIST, depotLines)
                KV.put(KVKeys.API_LINE_SOURCE, depotUrl)
            } else {
                HistoryHelper.clearApiLineList()
            }
            ApiLineSignal.notifyChanged()
            AppLog.i("echo-auto-api: selected name=$name url=$url")
        } catch (th: Throwable) {
            AppLog.e("AutoApiResolver", th)
        }
    }

    // ------------------------------------------------------------------ 网络

    private fun fetch(url: String): String? {
        var connection: HttpURLConnection? = null
        try {
            if (!url.startsWith("http")) return FileUtils.asOpen(ASSET_NAME)
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) CatTV")
                setRequestProperty("Accept", "*/*")
            }
            if (connection.responseCode != 200) return null
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.isEmpty() || bytes.size > MAX_BODY_BYTES) return null
            return String(bytes, Charsets.UTF_8)
        } catch (th: Throwable) {
            AppLog.d("AutoApiResolver", "fetch failed: " + th.message)
            return null
        } finally {
            connection?.disconnect()
        }
    }
}
