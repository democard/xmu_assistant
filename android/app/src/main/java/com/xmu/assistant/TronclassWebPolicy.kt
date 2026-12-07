package com.xmu.assistant

import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 畅课内嵌网页的纯决策逻辑（无 Android 依赖，供 JVM 单测）：
 * 导航去向、摄像头授权、文件选择与下载命名、SSO Cookie 序列化。
 * WebView 侧的接线在 TronclassWebViewPage.kt。
 */

// ── 地址解析（宽松，不用 android.net.Uri，便于纯 JVM 测试）──────────────────────

private val urlSchemeRegex = Regex("""^[a-zA-Z][a-zA-Z0-9+.\-]*:""")
private val urlAuthorityRegex = Regex("""^[a-zA-Z][a-zA-Z0-9+.\-]*://""")

/** 取 URL scheme（小写；没有 scheme 返回空串）。 */
internal fun tronclassUrlScheme(url: String?): String =
    urlSchemeRegex.find(url.orEmpty().trim())?.value?.dropLast(1)?.lowercase(Locale.US).orEmpty()

/** 取 URL 主机（小写，去掉 userinfo 与端口）；没有 scheme 时返回空串。 */
internal fun tronclassUrlHost(url: String?): String {
    val trimmed = url.orEmpty().trim()
    val prefix = urlAuthorityRegex.find(trimmed) ?: return ""
    val authority = trimmed.substring(prefix.range.last + 1)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    return authority.substringAfterLast('@').substringBefore(':').lowercase(Locale.US).trimEnd('.')
}

// ── 导航策略 ────────────────────────────────────────────────────────────────

internal enum class TronclassNavigation { LOAD, EXTERNAL, BLOCK }

/**
 * 顶层只在校内 HTTPS 域名内加载；第三方 HTTPS 子框架用于播放器等嵌入内容，HTTP 子框架拦截。
 * 校外顶层链接与 mailto/tel 交给系统打开；intent:// 等自定义 scheme 一律拦截。
 */
internal fun decideTronclassNavigation(url: String?, isMainFrame: Boolean): TronclassNavigation {
    val scheme = tronclassUrlScheme(url)
    val isHttps = scheme == "https"
    val isHttpOrHttps = scheme == "http" || isHttps
    return when {
        isHttps && isAllowedTronclassHost(tronclassUrlHost(url)) -> TronclassNavigation.LOAD
        isHttps && !isMainFrame -> TronclassNavigation.LOAD
        scheme == "http" && !isMainFrame -> TronclassNavigation.BLOCK
        isHttpOrHttps || scheme == "mailto" || scheme == "tel" -> TronclassNavigation.EXTERNAL
        scheme == "about" || scheme == "blob" || scheme == "data" -> TronclassNavigation.LOAD
        else -> TronclassNavigation.BLOCK
    }
}

/**
 * 点「刷新」后应原样重载的地址：校内 https 页面，且不是统一认证/登录页。
 * 停在登录页（会话曾过期）时返回 null，调用方改为重新落到畅课首页。
 */
internal fun tronclassRestorableUrl(url: String?): String? {
    val trimmed = url?.trim().orEmpty()
    if (trimmed.isBlank() || tronclassUrlScheme(trimmed) != "https") return null
    val host = tronclassUrlHost(trimmed)
    if (!isAllowedTronclassHost(host) || host in KNOWN_IDENTITY_HOSTS) return null
    if (trimmed.contains("/login", ignoreCase = true)) return null
    return trimmed
}

// ── 摄像头授权 ──────────────────────────────────────────────────────────────

/** 主站和移动端共用增强；移动端从首页进入扫码 SPA 前就需要安装包装。 */
internal val TRONCLASS_CAMERA_ORIGINS = setOf("https://lnt.xmu.edu.cn", "https://c-mobile.xmu.edu.cn")

/** 与 document-start 和 JS 的来源规则一致，只接纳这两个默认 HTTPS 来源。 */
internal fun shouldEnhanceTronclassCamera(url: String?): Boolean {
    val uri = runCatching { URI(url.orEmpty().trim()) }.getOrNull() ?: return false
    if (uri.port != -1 && uri.port != 443) return false
    val origin = "${uri.scheme?.lowercase(Locale.US)}://${uri.host?.lowercase(Locale.US)}"
    return origin in TRONCLASS_CAMERA_ORIGINS && !url.orEmpty().contains("/login", ignoreCase = true)
}

internal enum class TronclassCameraDecision { GRANT, ASK_SYSTEM, ASK_USER, DENY }

/**
 * 网页请求摄像头（二维码签到扫码 / 拍摄）时的放行决定。只放行摄像头，麦克风等资源一律不放行。
 * 校内来源直接放行（缺系统权限时先弹系统授权）；顶层页面是校内站点、但请求来自其内嵌的
 * 第三方页面时，需用户在应用内确认一次，避免把摄像头交给未知来源。
 */
internal fun decideTronclassCameraRequest(
    requestsVideo: Boolean,
    originScheme: String?,
    originHost: String?,
    topLevelHost: String?,
    systemPermissionGranted: Boolean,
): TronclassCameraDecision = when {
    !requestsVideo || !originScheme.equals("https", ignoreCase = true) -> TronclassCameraDecision.DENY
    isAllowedTronclassHost(originHost) ->
        if (systemPermissionGranted) TronclassCameraDecision.GRANT else TronclassCameraDecision.ASK_SYSTEM
    isAllowedTronclassHost(topLevelHost) -> TronclassCameraDecision.ASK_USER
    else -> TronclassCameraDecision.DENY
}

// ── 文件选择（上传）──────────────────────────────────────────────────────────

internal enum class TronclassCapture { NONE, IMAGE, VIDEO }

internal data class TronclassFileChooserPlan(
    val mimeTypes: List<String>,
    val allowMultiple: Boolean,
    /** accept 只含图片/视频且页面要求拍摄时，在选择器里附带相机选项。 */
    val capture: TronclassCapture,
) {
    /** 选择器 Intent 的 MIME：单一类型精确过滤，多类型交给 EXTRA_MIME_TYPES。 */
    val pickerMimeType: String get() = mimeTypes.singleOrNull() ?: "*/*"
}

/** `accept` 属性各元素自身可能逗号分隔（旧版 WebView），统一拆平去空。 */
internal fun normalizeFileChooserAcceptTypes(acceptTypes: Array<String>?): List<String> =
    acceptTypes.orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }

/**
 * 把网页的 accept 列表换算成系统选择器能用的 MIME：扩展名（.pdf/.docx）经 [mimeTypeForExtension]
 * 映射；映射不了的类型直接忽略（放宽过滤），因为系统选择器只认 MIME，收到扩展名会一个文件都筛不出来。
 */
internal fun planTronclassFileChooser(
    acceptTypes: Array<String>?,
    allowMultiple: Boolean,
    captureEnabled: Boolean,
    mimeTypeForExtension: (String) -> String?,
): TronclassFileChooserPlan {
    val mimeTypes = normalizeFileChooserAcceptTypes(acceptTypes).mapNotNull { type ->
        if ('/' in type) type.lowercase(Locale.US)
        else mimeTypeForExtension(type.trimStart('.').lowercase(Locale.US))
    }.distinct()
    val onlyImages = mimeTypes.isNotEmpty() && mimeTypes.all { it.startsWith("image/") }
    val onlyVideos = mimeTypes.isNotEmpty() && mimeTypes.all { it.startsWith("video/") }
    val capture = when {
        !captureEnabled -> TronclassCapture.NONE
        mimeTypes.isEmpty() -> TronclassCapture.IMAGE
        onlyImages -> TronclassCapture.IMAGE
        onlyVideos -> TronclassCapture.VIDEO
        else -> TronclassCapture.NONE
    }
    return TronclassFileChooserPlan(mimeTypes, allowMultiple, capture)
}

/** 选择器/相机返回后换算成回传网页的 URI 列表；空列表表示取消。 */
internal fun resolveTronclassChosenUris(
    ok: Boolean,
    dataUri: String?,
    clipUris: List<String>,
    captureUri: String?,
    captureFileReady: Boolean,
    allowMultiple: Boolean,
): List<String> {
    if (!ok) return emptyList()
    if (captureFileReady && captureUri != null) return listOf(captureUri)
    val picked = clipUris.filter { it.isNotBlank() }
        .ifEmpty { listOfNotNull(dataUri?.takeIf { it.isNotBlank() }) }
    return if (allowMultiple) picked else picked.take(1)
}

// ── 下载命名 ────────────────────────────────────────────────────────────────

private val rfc5987FileNameRegex = Regex("""filename\*\s*=\s*[^';]*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
private val plainFileNameRegex = Regex("""filename\s*=\s*(?:"([^"]*)"|([^;]+))""", RegexOption.IGNORE_CASE)
private val downloadForbiddenChars = Regex("""[\\/:*?"<>|\p{Cntrl}]""")
private const val MAX_DOWNLOAD_NAME_LENGTH = 120
private const val MAX_DOWNLOAD_NAME_BYTES = 240

/** 仅百分号解码（文件名里的 `+` 不是空格）；坏编码原样返回。 */
internal fun percentDecode(value: String): String =
    if ('%' !in value) value else runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

/** 解析 Content-Disposition 的文件名：优先 RFC 5987 的 `filename*=UTF-8''...`，其次 `filename=`。 */
internal fun parseContentDispositionFileName(header: String?): String? {
    if (header.isNullOrBlank()) return null
    rfc5987FileNameRegex.find(header)?.let { return percentDecode(it.groupValues[1].trim()) }
    plainFileNameRegex.find(header)?.let { match ->
        return (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim().ifEmpty { null }
    }
    return null
}

/** 只取最后一段路径并去掉非法字符，杜绝 `../`/子路径/死文件名；超长时保留扩展名截断。 */
internal fun sanitizeDownloadFileName(raw: String): String {
    val cleaned = raw.substringAfterLast('/').substringAfterLast('\\')
        .replace(downloadForbiddenChars, "_")
        .trim(' ', '.')
    if (cleaned.isEmpty()) return "tronclass_download"
    if (cleaned.length <= MAX_DOWNLOAD_NAME_LENGTH && cleaned.toByteArray().size <= MAX_DOWNLOAD_NAME_BYTES) return cleaned
    val dot = cleaned.lastIndexOf('.')
    val extension = if (dot in 1 until cleaned.length - 1 && cleaned.length - dot <= 20) cleaned.substring(dot) else ""
    val stem = cleaned.removeSuffix(extension)
    val charLimit = minOf(stem.length, MAX_DOWNLOAD_NAME_LENGTH - extension.length)
    var end = 0
    var bytes = extension.toByteArray().size
    while (end < charLimit) {
        val codePoint = stem.codePointAt(end)
        val charCount = Character.charCount(codePoint)
        val byteCount = when {
            codePoint <= 0x7f -> 1
            codePoint <= 0x7ff -> 2
            codePoint <= 0xffff -> 3
            else -> 4
        }
        if (end + charCount > charLimit || bytes + byteCount > MAX_DOWNLOAD_NAME_BYTES) break
        end += charCount
        bytes += byteCount
    }
    return stem.substring(0, end).trimEnd('.', ' ') + extension
}

/** 下载文件名：Content-Disposition 优先，其次取 URL 末段，最后兜底固定名。 */
internal fun tronclassDownloadFileName(url: String, contentDisposition: String?): String {
    val fromUrl = url.trim()
        .substringBefore('#')
        .substringBefore('?')
        .substringAfterLast('/')
        .let(::percentDecode)
    val name = parseContentDispositionFileName(contentDisposition) ?: fromUrl.ifBlank { "tronclass_download" }
    return sanitizeDownloadFileName(name)
}

/** 文件名没有扩展名时按 MIME 补一个：系统下载管理对显式指定的目标不再自动补扩展名。 */
internal fun ensureDownloadFileExtension(
    fileName: String,
    mimeType: String?,
    extensionForMimeType: (String) -> String?,
): String {
    val hasExtension = fileName.substringAfterLast('/').lastIndexOf('.') > 0
    if (hasExtension || mimeType.isNullOrBlank()) return fileName
    val extension = extensionForMimeType(mimeType.trim().lowercase(Locale.US))
        ?.takeIf { it.isNotBlank() }
        ?: return fileName
    return "$fileName.$extension"
}

// ── SSO Cookie 序列化（落盘用）───────────────────────────────────────────────

internal fun tronclassSsoCookiesToJson(owner: String, cookies: Map<String, List<String>>): String {
    val origins = JSONObject()
    cookies.forEach { (origin, list) ->
        origins.put(origin, JSONArray(list.filter { it.contains('=') }))
    }
    return JSONObject().put("owner", owner).put("cookies", origins).toString()
}

/** 返回 (归属账号, Cookie)；坏 JSON / 缺字段一律回空，不让持久化问题阻塞打开网页。 */
internal fun tronclassSsoCookiesFromJson(json: String): Pair<String, Map<String, List<String>>> {
    val empty: Pair<String, Map<String, List<String>>> = "" to emptyMap()
    if (json.isBlank()) return empty
    return runCatching {
        val root = JSONObject(json)
        val cookies = root.optJSONObject("cookies") ?: return@runCatching empty
        val parsed = linkedMapOf<String, List<String>>()
        cookies.keys().forEach { origin ->
            val values = cookies.optJSONArray(origin) ?: return@forEach
            parsed[origin] = (0 until values.length())
                .mapNotNull { values.optString(it).takeIf { it.isNotBlank() && '=' in it } }
        }
        root.optString("owner").orEmpty() to parsed
    }.getOrDefault(empty)
}
