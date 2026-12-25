package com.xmu.assistant

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.net.URLDecoder
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class CoursewareDownloadOutcome(
    val status: String,
    val localPath: String = "",
    val publicUri: String = "",
)

private val COURSEWARE_MIME_BY_EXTENSION = mapOf(
    "pdf" to "application/pdf",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "zip" to "application/zip",
    "rar" to "application/vnd.rar",
    "7z" to "application/x-7z-compressed",
    "mp4" to "video/mp4",
    "mov" to "video/quicktime",
    "m4v" to "video/x-m4v",
    "mkv" to "video/x-matroska",
    "avi" to "video/x-msvideo",
    "mp3" to "audio/mpeg",
    "m4a" to "audio/mp4",
    "wav" to "audio/wav",
    "m3u8" to "application/vnd.apple.mpegurl",
    "txt" to "text/plain",
    "csv" to "text/csv",
    "md" to "text/markdown",
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "gif" to "image/gif",
    "webp" to "image/webp",
)

private val COURSEWARE_EXTENSION_BY_MIME = mapOf(
    "application/pdf" to "pdf",
    "application/vnd.ms-powerpoint" to "ppt",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
    "application/msword" to "doc",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
    "application/vnd.ms-excel" to "xls",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
    "application/zip" to "zip",
    "application/x-zip-compressed" to "zip",
    "application/x-rar-compressed" to "rar",
    "application/vnd.rar" to "rar",
    "application/x-7z-compressed" to "7z",
    "video/mp4" to "mp4",
    "video/quicktime" to "mov",
    "video/x-m4v" to "m4v",
    "video/x-matroska" to "mkv",
    "audio/mpeg" to "mp3",
    "audio/mp4" to "m4a",
    "audio/x-m4a" to "m4a",
    "audio/wav" to "wav",
    "application/vnd.apple.mpegurl" to "m3u8",
    "application/x-mpegurl" to "m3u8",
    "image/png" to "png",
    "image/jpeg" to "jpg",
    "image/gif" to "gif",
    "image/webp" to "webp",
)

private val EXTENSION_SEGMENT_PATTERN = Regex("^[a-z0-9]{1,10}$")

internal fun coursewareMimeTypeForName(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
    if (ext.isNotBlank()) {
        COURSEWARE_MIME_BY_EXTENSION[ext]?.let { return it }
        runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
    }
    return "application/octet-stream"
}

/** 从响应头、最终直链路径或 MIME 推导缺失的课件扩展名（不含点号）。 */
internal fun inferCoursewareExtension(
    contentDisposition: String?,
    finalUrl: String?,
    contentType: String?,
): String? {
    val fromDisposition = parseContentDispositionFileName(contentDisposition)
        ?.let(::extractSafeExtension)
    if (fromDisposition != null) return fromDisposition

    val urlSegment = finalUrl?.toHttpUrlOrNull()?.encodedPath
        ?.substringAfterLast('/')
        ?.let(::percentDecode)
    val fromUrl = urlSegment?.let(::extractSafeExtension)
    if (fromUrl != null) return fromUrl

    val normalizedMime = contentType
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.US)
        .orEmpty()
    if (normalizedMime.isBlank() || normalizedMime == "application/octet-stream") return null
    return COURSEWARE_EXTENSION_BY_MIME[normalizedMime]
}

private fun extractSafeExtension(name: String): String? {
    val clean = name.trim()
    val dot = clean.lastIndexOf('.')
    if (dot <= 0 || dot >= clean.length - 1) return null
    val ext = clean.substring(dot + 1).lowercase(Locale.US)
    return ext.takeIf { EXTENSION_SEGMENT_PATTERN.matches(it) }
}

internal fun sanitizeDownloadSubfolder(raw: String): String {
    val cleaned = raw.replace(Regex("""[<>:"/\\|?*\u0000-\u001f]"""), "_")
        .trim(' ', '.')
    if (cleaned.isEmpty()) return ""
    var end = 0
    var bytes = 0
    val charLimit = minOf(cleaned.length, 60)
    while (end < charLimit) {
        val cp = cleaned.codePointAt(end)
        val chars = Character.charCount(cp)
        val cpBytes = utf8ByteLength(cp)
        if (end + chars > charLimit || bytes + cpBytes > 120) break
        end += chars
        bytes += cpBytes
    }
    return cleaned.substring(0, end).trim(' ', '.')
}

internal fun utf8ByteLength(codePoint: Int): Int = when {
    codePoint <= 0x7f -> 1
    codePoint <= 0x7ff -> 2
    codePoint <= 0xffff -> 3
    else -> 4
}

/**
 * Android 10+（API 29+）把已完成的课件发布到系统公共「下载/xmu助手课件[/课程名]」目录，
 * 解决私有 `Android/data` 目录在 Android 11+ 对用户和第三方软件不可见的问题。
 * 失败时安全清理 pending 条目并返回 null，不阻断已有私有文件下载。
 */
internal fun publishCoursewareToMediaStoreDownloads(
    context: Context,
    sourceFile: File,
    courseTitle: String = "",
): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !sourceFile.isFile) return null
    return publishToMediaStoreDownloadsQ(context, sourceFile, courseTitle)
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun publishToMediaStoreDownloadsQ(
    context: Context,
    sourceFile: File,
    courseTitle: String,
): Uri? {
    val subfolder = sanitizeDownloadSubfolder(courseTitle)
    val relativePath = buildString {
        append(Environment.DIRECTORY_DOWNLOADS)
        append("/xmu助手课件")
        if (subfolder.isNotBlank()) {
            append('/')
            append(subfolder)
        }
    }
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
        put(MediaStore.Downloads.MIME_TYPE, coursewareMimeTypeForName(sourceFile.name))
        put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    var insertedUri: Uri? = null
    return try {
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        insertedUri = uri
        resolver.openOutputStream(uri)?.use { output ->
            sourceFile.inputStream().use { input ->
                input.copyTo(output, 64 * 1024)
            }
        } ?: error("无法打开公共下载目录写入流")
        val published = resolver.update(
            uri,
            ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
            null,
            null,
        )
        check(published > 0) { "公共下载文件发布失败" }
        uri
    } catch (error: Exception) {
        insertedUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
        Log.w("CoursewareStorage", "发布课件到系统下载目录失败", error)
        null
    }
}

internal fun resolveReadableCoursewareUri(context: Context, item: CoursewareUiItem): Uri? {
    val file = item.savedPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
    if (file != null) {
        runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()?.let { return it }
    }
    return item.savedUri.takeIf { it.isNotBlank() }?.let(Uri::parse)
}

internal fun openDownloadedCourseware(
    context: Context,
    item: CoursewareUiItem,
    showMessage: (String) -> Unit,
) {
    if (item.downloadStatus == COURSEWARE_STATUS_ENTRY_SAVED || item.savedPath.endsWith(".url", ignoreCase = true)) {
        val url = item.sourceUrl.ifBlank { "https://lnt.xmu.edu.cn/course/${item.courseId}/learning-activity#/${item.activityId}" }
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            showMessage("无法打开平台页面")
        }
        return
    }
    val uri = resolveReadableCoursewareUri(context, item)
    if (uri == null) {
        showMessage("本地文件不存在，请重新下载")
        return
    }
    val mime = coursewareMimeTypeForName(item.savedPath.ifBlank { item.filename.ifBlank { item.title } })
    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(viewIntent, "打开课件"))
    }.onFailure {
        showMessage("未找到可打开此格式的应用，可在系统「下载/xmu助手课件」目录查看")
    }
}

internal fun shareDownloadedCourseware(
    context: Context,
    item: CoursewareUiItem,
    showMessage: (String) -> Unit,
) {
    val uri = resolveReadableCoursewareUri(context, item)
    if (uri == null) {
        showMessage("本地文件不存在，请重新下载")
        return
    }
    val mime = coursewareMimeTypeForName(item.savedPath.ifBlank { item.filename.ifBlank { item.title } })
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(shareIntent, "分享课件"))
    }.onFailure {
        showMessage("无法拉起系统分享")
    }
}

private val rfc5987FileNameRegex = Regex("""filename\*\s*=\s*[^';]*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
private val plainFileNameRegex = Regex("""filename\s*=\s*(?:"([^"]*)"|([^;]+))""", RegexOption.IGNORE_CASE)

/** Percent-decode only (`+` stays literal in filenames); returns input unchanged on bad encoding. */
internal fun percentDecode(value: String): String =
    if ('%' !in value) value else runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

/** Parse Content-Disposition filename, preferring RFC 5987 `filename*=`. */
internal fun parseContentDispositionFileName(header: String?): String? {
    if (header.isNullOrBlank()) return null
    rfc5987FileNameRegex.find(header)?.let { return percentDecode(it.groupValues[1].trim()) }
    plainFileNameRegex.find(header)?.let { match ->
        return (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim().ifEmpty { null }
    }
    return null
}