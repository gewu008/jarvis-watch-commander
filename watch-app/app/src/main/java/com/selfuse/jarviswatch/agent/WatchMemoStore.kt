package com.selfuse.jarviswatch.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class WatchMemo(
    val id: String,
    val content: String,
    val createdAt: String,
    val synced: Boolean,
)

/**
 * Strictly local-only watch memo store (filesDir/watch_memos.json).
 * NEVER auto-syncs to PC on startup or LAN reconnect; only pushes on explicit voice trigger.
 */
object WatchMemoStore {
    private const val FILE_NAME = "watch_memos.json"
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    private fun memoFile(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    @Synchronized
    private fun loadInternal(ctx: Context): MutableList<WatchMemo> {
        val f = memoFile(ctx)
        if (!f.isFile) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = ArrayList<WatchMemo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val content = o.optString("content").trim()
                if (id.isBlank() || content.isBlank()) continue
                out.add(
                    WatchMemo(
                        id = id,
                        content = content,
                        createdAt = o.optString("created_at", ""),
                        synced = o.optBoolean("synced", false),
                    )
                )
            }
            out
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun saveInternal(ctx: Context, items: List<WatchMemo>) {
        val arr = JSONArray()
        for (m in items) {
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("content", m.content)
                    put("created_at", m.createdAt)
                    put("synced", m.synced)
                }
            )
        }
        ctx.openFileOutput(FILE_NAME, Context.MODE_PRIVATE).use { fos ->
            fos.write(arr.toString().toByteArray(Charsets.UTF_8))
        }
    }

    @Synchronized
    fun add(ctx: Context, content: String): WatchMemo {
        val list = loadInternal(ctx)
        val memo = WatchMemo(
            id = UUID.randomUUID().toString().replace("-", "").take(8),
            content = content.trim(),
            createdAt = timeFmt.format(Date()),
            synced = false,
        )
        list.add(memo)
        saveInternal(ctx, list)
        return memo
    }

    @Synchronized
    fun listAll(ctx: Context): List<WatchMemo> = loadInternal(ctx)

    @Synchronized
    fun listUnsynced(ctx: Context): List<WatchMemo> = loadInternal(ctx).filter { !it.synced }

    @Synchronized
    fun countUnsynced(ctx: Context): Int = loadInternal(ctx).count { !it.synced }

    @Synchronized
    fun deleteByQuery(ctx: Context, query: String): Int {
        val q = query.trim()
        if (q.isBlank()) return 0
        val list = loadInternal(ctx)
        if (list.isEmpty()) return 0

        val qLow = q.lowercase(Locale.getDefault())
        if (q.contains("全部") || q.contains("所有") || q.contains("清空") || qLow == "all") {
            val total = list.size
            saveInternal(ctx, emptyList())
            return total
        }

        if (q.contains("最新") || q.contains("最后")) {
            list.removeAt(list.lastIndex)
            saveInternal(ctx, list)
            return 1
        }

        // Match 1-based index like "1", "第1条", "第2个"
        val digits = Regex("\\d+").find(q)?.value?.toIntOrNull()
        if (digits != null && digits in 1..list.size && q.length <= 5) {
            list.removeAt(digits - 1)
            saveInternal(ctx, list)
            return 1
        }

        val low = q.lowercase(Locale.getDefault())
        val kept = ArrayList<WatchMemo>(list.size)
        var removed = 0
        for (m in list) {
            if (m.content.lowercase(Locale.getDefault()).contains(low) || m.id == q) {
                removed++
            } else {
                kept.add(m)
            }
        }
        if (removed > 0) {
            saveInternal(ctx, kept)
        }
        return removed
    }

    @Synchronized
    fun markSynced(ctx: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        val list = loadInternal(ctx)
        var changed = false
        val updated = list.map { m ->
            if (m.id in idSet && !m.synced) {
                changed = true
                m.copy(synced = true)
            } else {
                m
            }
        }
        if (changed) {
            saveInternal(ctx, updated)
        }
    }
}
