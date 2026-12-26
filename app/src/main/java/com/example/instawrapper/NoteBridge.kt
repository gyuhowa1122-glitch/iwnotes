package com.example.instawrapper

import android.webkit.JavascriptInterface

/**
 * WebView 内の JavaScript からノート検出の通知を受け取る窓口。
 *
 * - 受け取るのは投稿者名・経過時間・本文・重複判定キー・投稿時刻の5項目。
 * - 保存は [NoteStore] (完全ローカル) へ委譲する。このクラス自体は通信しない。
 * - 表示中のノートは走査のたびに届くため、件数のログは記録が増えたときだけ出す。
 * - JavaScript 側は文字列以外を渡せないため、全引数は String で受ける。
 */
class NoteBridge(private val onNewNote: (isNew: Boolean) -> Unit = {}) {

    private var appContext: android.content.Context? = null

    fun attach(context: android.content.Context) {
        appContext = context.applicationContext
    }

    @JavascriptInterface
    fun onNotes(json: String) {
        val context = appContext ?: return
        try {
            val arr = org.json.JSONArray(json)
            val items = ArrayList<NoteStore.Inbound>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    NoteStore.Inbound(
                        author = o.optString("author"),
                        timeAgo = o.optString("timeAgo"),
                        body = o.optString("body"),
                        dedupeKey = o.optString("dedupeKey"),
                        postedAt = o.optLong("postedAt", 0L),
                        music = o.optString("music", "")
                    )
                )
            }
            val added = NoteStore.mergeAll(context, items)
            // 表示中のノートは走査のたびに届くため、記録が増えたときだけ情報ログを出す。
            if (added > 0) {
                android.util.Log.i("NOTE_BRIDGE", "新規 ${added}件を記録 (受領 ${items.size}件)")
                onNewNote(true)
            } else {
                android.util.Log.d("NOTE_BRIDGE", "変化なし (受領 ${items.size}件)")
            }
        } catch (e: Exception) {
            android.util.Log.w("NOTE_BRIDGE", "ノート通知の処理に失敗しました", e)
        }
    }
}
