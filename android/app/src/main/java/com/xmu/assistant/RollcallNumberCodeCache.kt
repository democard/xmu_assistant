package com.xmu.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal interface RollcallNumberCodeLookup {
    fun get(rollcallId: String, courseId: String? = null): String?
    fun remember(rollcallId: String, courseId: String?, numberCode: String)
}

/**
 * Persistent cache of observed 4-digit rollcall codes, keyed by account hash,
 * rollcallId, and optional courseId. Stored as a private JSON file (not
 * SharedPreferences) so codes survive process exit, service stops, cookie
 * rotation, and same-account re-login without touching PrefStores contracts.
 */
internal class RollcallNumberCodeCache internal constructor(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(
        val accountHash: String,
        val rollcallId: String,
        val courseId: String,
        val numberCode: String,
        val observedAtMillis: Long,
    )

    private val lock = Any()
    private var loaded = false
    private val entries = mutableListOf<Entry>()

    fun forAccount(accountId: String): RollcallNumberCodeLookup = object : RollcallNumberCodeLookup {
        override fun get(rollcallId: String, courseId: String?): String? =
            this@RollcallNumberCodeCache.get(accountId, rollcallId, courseId)

        override fun remember(rollcallId: String, courseId: String?, numberCode: String) =
            this@RollcallNumberCodeCache.remember(accountId, rollcallId, courseId, numberCode)
    }

    fun get(accountId: String, rollcallId: String, courseId: String? = null): String? {
        val id = rollcallId.trim()
        if (id.isEmpty()) return null
        val targetAccountHash = hashAccountId(accountId)
        val normalizedCourseId = courseId?.trim().orEmpty()
        synchronized(lock) {
            ensureLoadedLocked()
            if (pruneExpiredLocked(clock())) persistLocked()
            val matches = entries.filter { it.accountHash == targetAccountHash && it.rollcallId == id }
            if (matches.isEmpty()) return null
            if (normalizedCourseId.isNotEmpty()) {
                return matches.firstOrNull { it.courseId == normalizedCourseId }?.numberCode
                    ?: matches.firstOrNull { it.courseId.isEmpty() }?.numberCode
            }
            val distinctCodes = matches.map { it.numberCode }.distinct()
            return distinctCodes.singleOrNull()
        }
    }

    fun remember(
        accountId: String,
        rollcallId: String,
        courseId: String?,
        numberCode: String,
        observedAtMillis: Long = clock(),
    ) {
        val id = rollcallId.trim()
        val code = numberCode.trim()
        if (id.isEmpty() || !NUMBER_CODE_PATTERN.matches(code)) return
        val targetAccountHash = hashAccountId(accountId)
        val normalizedCourseId = courseId?.trim().orEmpty()
        synchronized(lock) {
            ensureLoadedLocked()
            val pruned = pruneExpiredLocked(clock())
            val exact = entries.firstOrNull {
                it.accountHash == targetAccountHash &&
                    it.rollcallId == id &&
                    it.courseId == normalizedCourseId
            }
            if (exact != null && exact.numberCode == code) {
                if (pruned) persistLocked()
                return
            }

            entries.removeAll {
                it.accountHash == targetAccountHash &&
                    it.rollcallId == id &&
                    (it.courseId == normalizedCourseId || (normalizedCourseId.isNotEmpty() && it.courseId.isEmpty()))
            }
            entries += Entry(
                accountHash = targetAccountHash,
                rollcallId = id,
                courseId = normalizedCourseId,
                numberCode = code,
                observedAtMillis = observedAtMillis,
            )
            while (entries.size > MAX_ENTRIES) {
                val oldestIndex = entries.indices.minByOrNull { entries[it].observedAtMillis } ?: break
                entries.removeAt(oldestIndex)
            }
            persistLocked()
        }
    }

    private fun isExpired(entry: Entry, nowMillis: Long): Boolean =
        nowMillis - entry.observedAtMillis >= TTL_MILLIS

    private fun pruneExpiredLocked(nowMillis: Long): Boolean =
        entries.removeAll { isExpired(it, nowMillis) }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        entries.clear()
        val nowMillis = clock()
        runCatching {
            if (!file.exists() || file.length() == 0L) return
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optInt("version", 0) != CACHE_VERSION) return
            val rows = root.optJSONArray("entries") ?: return
            for (index in 0 until rows.length()) {
                val obj = rows.optJSONObject(index) ?: continue
                val accountHash = obj.optString("accountHash")
                val rollcallId = obj.optRealString("rollcallId")
                val courseId = obj.optRealString("courseId")
                val numberCode = obj.optRealString("numberCode")
                val observedAtMillis = obj.optLong("observedAtMillis", 0L)
                if (rollcallId.isBlank() || !NUMBER_CODE_PATTERN.matches(numberCode)) continue
                if (observedAtMillis <= 0L) continue
                val entry = Entry(
                    accountHash = accountHash,
                    rollcallId = rollcallId,
                    courseId = courseId,
                    numberCode = numberCode,
                    observedAtMillis = observedAtMillis,
                )
                if (isExpired(entry, nowMillis)) continue
                entries += entry
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val array = JSONArray()
            entries.forEach { entry ->
                array.put(
                    JSONObject()
                        .put("accountHash", entry.accountHash)
                        .put("rollcallId", entry.rollcallId)
                        .put("courseId", entry.courseId)
                        .put("numberCode", entry.numberCode)
                        .put("observedAtMillis", entry.observedAtMillis),
                )
            }
            val content = JSONObject()
                .put("version", CACHE_VERSION)
                .put("entries", array)
                .toString()
            writeAtomically(file, content)
        }
    }

    private fun writeAtomically(target: File, content: String) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        try {
            temp.writeText(content, Charsets.UTF_8)
            for (attempt in 0..3) {
                val moved = try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    true
                } catch (_: AtomicMoveNotSupportedException) {
                    try {
                        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        true
                    } catch (_: IOException) {
                        false
                    }
                } catch (_: IOException) {
                    false
                }
                if (moved) return
                if (attempt < 3) Thread.sleep(20)
            }
        } finally {
            temp.delete()
        }
    }

    companion object {
        private const val CACHE_FILE = "rollcall_number_code_cache.json"
        private const val CACHE_VERSION = 1
        private const val MAX_ENTRIES = 200
        internal const val TTL_MILLIS = 30 * 60 * 1000L
        private val NUMBER_CODE_PATTERN = Regex("^[0-9]{4}$")
        private val instancesLock = Any()
        private val instances = mutableMapOf<String, RollcallNumberCodeCache>()

        fun forContext(context: Context, accountId: String): RollcallNumberCodeLookup {
            val baseContext = context.applicationContext ?: context
            val file = File(baseContext.filesDir, CACHE_FILE)
            val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            val cache = synchronized(instancesLock) {
                instances.getOrPut(key) { RollcallNumberCodeCache(file) }
            }
            return cache.forAccount(accountId)
        }

        internal fun hashAccountId(accountId: String): String {
            val normalized = accountId.trim()
            if (normalized.isEmpty()) return ""
            return MessageDigest
                .getInstance("SHA-256")
                .digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
        }
    }
}
