package com.example.instawrapper

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * ノート履歴の完全ローカル保存。
 *
 * - 保存先はアプリ私有の SharedPreferences のみ。外部への送信は一切行わない。
 * - 重複判定は [NoteEntry.dedupeKey] を第一候補とし、一致しなければ
 *   「投稿者・本文・曲」がすべて同じときだけ同じノートとみなす。
 *   1文字でも違う場合や、本文が同じでも曲が付いている場合は別のノートとして記録する。
 *   情報が何も変わらない場合は読み書きすら行わない。
 * - 「記録済みかどうか」の判定はこのクラスだけが持ち、WebView 側には持たせない。
 *   (WebView に持たせると履歴を消去しても記録済みフラグだけが残ってしまう)
 * - 保存件数に上限は設けていない。古いノートを自動削除することもしない。
 */
object NoteStore {

    private const val TAG = "NOTE_STORE"
    private const val PREFS = "note_history"
    private const val KEY_ENTRIES = "entries"

    /** JavaScript から届いた1件。保存前の生データ。 */
    data class Inbound(
        val author: String,
        val timeAgo: String,
        val body: String,
        val dedupeKey: String,
        val postedAt: Long,
        /** 曲つきノートの音楽(曲名・アーティスト名)。無ければ空文字。 */
        val music: String = ""
    )

    /**
     * 1回の走査で届いたノートをまとめて取り込む。新しく記録した件数を返す。
     *
     * 表示中のノートは走査のたびに届くため、既知のノートで情報が変わらない限り
     * 何も書き換えない(読み書きも発生しない)。
     * 「全く同じノートを別の時間に見た」だけの再走査は重複として記録しない。
     * 履歴を消去した直後に届いた分はすべて未知になるので、
     * 画面上に残っているノートから記録し直される。
     */
    @Synchronized
    fun mergeAll(context: Context, incoming: List<Inbound>): Int {
        if (incoming.isEmpty()) {
            return 0
        }
        val entries = load(context).toMutableList()
        val now = System.currentTimeMillis()
        var dirty = false
        var added = 0
        for (item in incoming) {
            if (item.author.isBlank() || item.body.isBlank() || item.dedupeKey.isBlank()) {
                continue
            }
            var index = entries.indexOfFirst { it.dedupeKey == item.dedupeKey }
            if (index < 0) {
                // 同じノートでも出どころで重複キーが食い違う。ノート棚には経過時間が
                // 表示されないため空文字、会話側は「3時間前」などになる。
                // ここでは「投稿者・本文・曲」が1文字も違わないときだけ同じノートとみなす。
                // 1文字でも違う場合や、同じ本文でも曲が付いていた場合は別のノートとして記録する。
                index = entries.indexOfFirst {
                    it.author == item.author &&
                        it.body == item.body &&
                        it.music == item.music
                }
            }
            if (index < 0) {
                entries.add(
                    NoteEntry(
                        author = item.author,
                        timeAgo = item.timeAgo,
                        body = item.body,
                        dedupeKey = item.dedupeKey,
                        firstSeenAt = now,
                        lastSeenAt = now,
                        seenCount = 1,
                        postedAt = if (item.postedAt > 0L) item.postedAt else now,
                        music = item.music
                    )
                )
                added++
                dirty = true
                continue
            }
            val old = entries[index]
            // 新たに分かる情報があるときだけ書き換える。
            //   - 経過時間: ノート棚には無いが会話側にある
            //   - 音楽:     記録した時点では読み取れなかったが、その後読めるようになった
            val betterTime = old.timeAgo.isBlank() && item.timeAgo.isNotBlank()
            val betterMusic = old.music.isBlank() && item.music.isNotBlank()
            if (!betterTime && !betterMusic) {
                continue
            }
            entries[index] = old.copy(
                timeAgo = if (betterTime) item.timeAgo else old.timeAgo,
                music = if (betterMusic) item.music else old.music,
                // 投稿時刻は経過時間から逆算できたときだけ上書きする。
                postedAt = if (betterTime && item.postedAt > 0L) item.postedAt else old.postedAt,
                lastSeenAt = now,
                seenCount = old.seenCount + 1
            )
            dirty = true
        }
        if (!dirty) {
            return 0
        }
        // 新しい順に並べる(件数の上限は設けていない)。
        entries.sortByDescending { it.lastSeenAt }
        save(context, entries)
        return added
    }

    @Synchronized
    fun all(context: Context): List<NoteEntry> {
        val entries = load(context).toMutableList()
        // 不正データの掃除: 未来すぎる postedAt(端末時計ずれの混入)は検出時刻へ戻す。
        // 該当するのは時刻表示に使う postedAt だけ。1回直したら保存し直す。
        val now = System.currentTimeMillis()
        var fixed = false
        for (i in entries.indices) {
            val e = entries[i]
            if (e.postedAt > now + 24L * 60L * 60L * 1000L) {
                entries[i] = e.copy(postedAt = e.firstSeenAt)
                fixed = true
            }
            // 修正済みの取り込みロジックで入った inbox| 分は残す。
            // 位置判定が甘かった時期の誤ペアは新しいロジックで上書きされるまで残るが、
            // 履歴を開くたび消すと自動保存が消えたように見えるため消さない。
        }
        // 曲つきノートが「本文だけの別件」として二重記録されているものは、
        // ここで1件にまとめる(修正後は新規に起きないが、既に保存済みの分を收拾する)。
        val repaired = repairMusicDuplicates(entries)
        if (fixed || repaired != null) {
            save(context, repaired ?: entries)
        }
        return (repaired ?: entries).sortedByDescending { it.lastSeenAt }
    }

    /**
     * 曲つきノートが「本文だけの別件」として二重記録されているのを1件にまとめる。
     *
     * 消すのは、同じ投稿者のノートの中で
     *   - music が空で、本文が他のノートの music の文字列と(区切り記号を除いて)完全一致
     * しているものだけ。音楽を曲名として持っていた側は残す。
     * 直すべき要素が無ければ null を返して保存し直さない。
     */
    private fun repairMusicDuplicates(entries: List<NoteEntry>): List<NoteEntry>? {
        val withMusic = entries.filter { it.music.isNotBlank() }
        if (withMusic.isEmpty()) {
            return null
        }
        var changed = false
        val dropIds = HashSet<String>()
        val extraTime = HashMap<String, String>()
        for (plain in entries) {
            if (plain.music.isNotBlank() || plain.body.isBlank()) {
                continue
            }
            val twin = withMusic.firstOrNull { it.author == plain.author && sameText(it.music, plain.body) }
            if (twin == null) {
                continue
            }
            dropIds += plain.dedupeKey
            changed = true
            if (twin.timeAgo.isBlank() && plain.timeAgo.isNotBlank()) {
                extraTime[twin.dedupeKey] = plain.timeAgo
            }
        }
        if (!changed) {
            return null
        }
        val merged = entries.mapNotNull { e ->
            if (dropIds.contains(e.dedupeKey) && e.music.isBlank()) {
                null
            } else {
                val t = extraTime[e.dedupeKey]
                if (t != null) e.copy(timeAgo = t) else e
            }
        }
        Log.i(TAG, "曲つきノートの二重記録 ${dropIds.size}件を統合しました")
        return merged
    }

    /** 区切り記号(空白や中黒)を無視して2つの文字列が同じかを判定する。 */
    private fun sameText(a: String, b: String): Boolean =
        stripSeparators(a) == stripSeparators(b) && stripSeparators(a).isNotEmpty()

    private fun stripSeparators(s: String): String =
        s.filterNot { it.isWhitespace() || it == '•' || it == '·' || it == '‧' || it == '∙' || it == '・' }

    /** ノート1件だけを履歴から消去する。他の履歴には影響しない。 */
    @Synchronized
    fun delete(context: Context, entry: NoteEntry) {
        val entries = load(context)
        val kept = entries.filterNot {
            it.dedupeKey == entry.dedupeKey &&
                it.author == entry.author &&
                it.firstSeenAt == entry.firstSeenAt
        }
        if (kept.size != entries.size) {
            save(context, kept)
        }
    }

    /** フォルダ一覧の1件。投稿者ごとの件数と、最後に確認した時刻。 */
    data class NoteFolder(val author: String, val count: Int, val lastSeenAt: Long)

    /** 投稿者ごとのフォルダ一覧。最近確認した相手が先頭にくる。 */
    @Synchronized
    fun folders(context: Context): List<NoteFolder> {
        return all(context)
            .groupBy { it.author }
            .map { (author, list) ->
                NoteFolder(
                    author = author,
                    count = list.size,
                    lastSeenAt = list.maxOf { it.lastSeenAt }
                )
            }
            .sortedByDescending { it.lastSeenAt }
    }

    /** 1人分のノートだけを新しい順に返す。 */
    @Synchronized
    fun byAuthor(context: Context, author: String): List<NoteEntry> {
        return all(context).filter { it.author == author }
    }

    /** 1人分のノートだけを消去する。他の相手の履歴は残す。 */
    @Synchronized
    fun clearAuthor(context: Context, author: String) {
        save(context, load(context).filterNot { it.author == author })
    }

    private fun load(context: Context): List<NoteEntry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i -> NoteEntry.fromJson(arr.getJSONObject(i)) }
        } catch (e: Exception) {
            Log.w(TAG, "履歴の読み込みに失敗しました", e)
            emptyList()
        }
    }

    private fun save(context: Context, entries: List<NoteEntry>) {
        try {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(e.toJson())
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENTRIES, arr.toString())
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "履歴の保存に失敗しました", e)
        }
    }

    /** ノート履歴を全件消去する。全てローカルのみで、外部への影響は無い。 */
    @Synchronized
    fun clear(context: Context) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ENTRIES)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "履歴の消去に失敗しました", e)
        }
    }
}
