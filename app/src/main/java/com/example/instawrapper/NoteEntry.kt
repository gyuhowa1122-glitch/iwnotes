package com.example.instawrapper

import org.json.JSONArray
import org.json.JSONObject

/**
 * 1件のノート。
 */
data class NoteEntry(
    val author: String,
    val timeAgo: String,
    val body: String,
    val dedupeKey: String,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
    val seenCount: Int,
    /** 「○時間前」表示から逆算した投稿時刻(ミリ秒)。取れなければ検出時刻。 */
    val postedAt: Long = 0L,
    /**
     * 曲つきノートに付いている音楽(曲名・アーティスト名)。
     * 曲が付いていないノートや、記録時点で読み取れなかった場合は空文字。
     */
    val music: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("author", author)
        .put("timeAgo", timeAgo)
        .put("body", body)
        .put("dedupeKey", dedupeKey)
        .put("firstSeenAt", firstSeenAt)
        .put("lastSeenAt", lastSeenAt)
        .put("seenCount", seenCount)
        .put("postedAt", postedAt)
        .put("music", music)

    companion object {
        fun fromJson(o: JSONObject): NoteEntry = NoteEntry(
            author = o.optString("author"),
            timeAgo = o.optString("timeAgo"),
            body = o.optString("body"),
            dedupeKey = o.optString("dedupeKey"),
            firstSeenAt = o.optLong("firstSeenAt"),
            lastSeenAt = o.optLong("lastSeenAt"),
            seenCount = o.optInt("seenCount", 1),
            postedAt = o.optLong("postedAt", 0L),
            music = o.optString("music", "")
        )
    }
}
