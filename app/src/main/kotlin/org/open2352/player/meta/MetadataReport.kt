package org.open2352.player.meta

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

enum class FailureKind { MISSING, HTTP, DNS, TIMEOUT, TLS, PARSE, CACHE, OTHER }
open class MetadataHttpException(val code: Int, url: String) : IOException("HTTP $code: $url")
class MetadataParseException(message: String, cause: Throwable? = null, val code: Int? = null) : IOException(message, cause)
data class MetadataFailure(val source: String, val stage: String, val kind: FailureKind,
    val detail: String, val code: Int? = null, val exception: String? = null) {
    fun summary(): String {
        val reason = when (kind) {
            FailureKind.MISSING -> "未找到记录"
            FailureKind.HTTP -> "服务器返回 HTTP $code"
            FailureKind.DNS -> "域名解析失败，请检查网络连接"
            FailureKind.TIMEOUT -> "连接超时，请检查网络连接"
            FailureKind.TLS -> "TLS 安全连接失败"
            FailureKind.PARSE -> "响应解析失败"
            FailureKind.CACHE -> "缓存读写失败"
            FailureKind.OTHER -> detail
        }
        val concrete = detail.replace(Regex("\\s+"), " ").trim().take(180)
        val status = code?.takeUnless { reason.contains(it.toString()) || concrete.contains(it.toString()) }
            ?.let { "；状态码 $it" }.orEmpty()
        val original = if (concrete.isNotEmpty() && concrete != reason) "；$concrete" else ""
        return "$stage${if (stage == "专辑封面") "联网获取" else "获取"}失败：$reason$status$original（$source）"
    }
    companion object {
        fun from(source: String, stage: String, error: Throwable, cache: Boolean = false): MetadataFailure {
            val kind = when {
                cache -> FailureKind.CACHE
                error is MetadataHttpException -> FailureKind.HTTP
                error is SocketTimeoutException -> FailureKind.TIMEOUT
                error is UnknownHostException -> FailureKind.DNS
                error is SSLException -> FailureKind.TLS
                error is MetadataParseException -> FailureKind.PARSE
                else -> FailureKind.OTHER
            }
            return MetadataFailure(source, stage, kind, error.message ?: error.javaClass.simpleName,
                (error as? MetadataHttpException)?.code ?: (error as? MetadataParseException)?.code, error.stackTraceToString())
        }
    }
}
class MetadataReport(val discId: String, val bypassCache: Boolean) {
    val startedAt = System.currentTimeMillis()
    val failures = mutableListOf<MetadataFailure>()
    val events = mutableListOf<String>()
    fun summary() = failures.map { it.summary() }.distinct().joinToString("\n")
    fun log(appVersion: String, systemVersion: String): String = buildString {
        appendLine("Open2352 $appVersion; $systemVersion")
        appendLine("request=$startedAt disc=$discId bypassCache=$bypassCache")
        events.forEach { appendLine(it) }
        failures.forEach { appendLine("source=${it.source} stage=${it.stage} kind=${it.kind} code=${it.code ?: "n/a"}: ${it.detail}"); it.exception?.let(::appendLine) }
    }
}
data class MetadataResult(val meta: AlbumMeta?, val report: MetadataReport)
