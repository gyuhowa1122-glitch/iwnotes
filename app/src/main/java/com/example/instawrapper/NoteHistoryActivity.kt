package com.example.instawrapper

import android.app.DatePickerDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * ノート履歴の画面。
 *
 * - 最初は投稿者ごとのフォルダ一覧を出す。相手ごとに履歴が混ざらないようにするため。
 * - フォルダをタップすると、その相手のノートだけを新しい順に表示する。
 * - 端末の戻る操作で1つ前の階層へ戻る。
 * - 消去はフォルダ一覧では全件、フォルダ内ではその相手の分だけ。
 *   どちらも誤タップ防止のため確認ダイアログを挟む。
 * - 並びは上から「見出し(右端に小さく消去) → 検索 → 絞り込み → 一覧 →
 *   見方のタブ」。見方のタブ(投稿者/曲/アーティスト)だけは画面のいちばん下、
 *   端末のナビゲーションバーのすぐ上に置く。
 * - 消去は小さく右上に置く。フォルダ一覧では全件、フォルダ内ではその相手の分だけ。
 * - ノートの行は「投稿者 / ♪+曲名・アーティスト名 / 本文 / 投稿時刻」を
 *   それぞれ別の行として出す。空の行は詰める。行は区切り線で分ける。
 * - 見方は「投稿者別 / 曲別 / アーティスト別」の3種類を切り替えられる。
 *   どれも保存データは [NoteStore] のまま。並べ方を変えただけの追加ビュー。
 * - 検索・期間フィルターは一覧と詳細のどちらでも掛けられ、互いに併用できる。
 *   条件は「条件解除」でまとめて消える。
 * - 履歴の中身は [NoteStore] が記録したものをそのまま出す。表示側でまとめたり
 *   間引いたりはしない(同じノートを二度記録しない判定は [NoteStore] 側の役割)。
 * - 表示するのは [NoteStore] に保存された完全ローカルの履歴のみ。
 * - 既存の DM画面とは独立している。
 */
class NoteHistoryActivity : AppCompatActivity() {

    private val postedFormat = SimpleDateFormat("M/d H時ごろ", Locale.JAPAN)
    private val dayFormat = SimpleDateFormat("M/d", Locale.JAPAN)

    private lateinit var titleView: TextView
    private lateinit var viewTabs: View
    private lateinit var tabAuthors: TextView
    private lateinit var tabSongs: TextView
    private lateinit var tabArtists: TextView
    private lateinit var searchInput: EditText
    private lateinit var dateFilterView: TextView
    private lateinit var resetFilterView: TextView
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var clearButton: TextView
    private lateinit var hintView: TextView

    /** ルート一覧の見方。 */
    private enum class ViewMode { AUTHORS, SONGS, ARTISTS }

    /** 期間フィルター。基準は投稿時刻(取れなければ初回記録時刻)。 */
    private enum class DateFilter { NONE, TODAY, WEEK, MONTH, CUSTOM }

    private var viewMode = ViewMode.AUTHORS
    private var dateFilter = DateFilter.NONE
    private var customRangeStart = 0L
    private var customRangeEnd = 0L
    private var customRangeLabel = ""

    /** null ならルート一覧、値があればその投稿者のノートだけを表示する。 */
    private var selectedAuthor: String? = null
    /** 値があればその曲(music 文字列)のノートだけを表示する。 */
    private var selectedSong: String? = null
    /** 値があればそのアーティストのノートだけを表示する。 */
    private var selectedArtist: String? = null

    /** 検索語。大文字小文字・全角半角・空白の違いを吸収して部分一致する。 */
    private var searchQuery = ""

    /** 直近に表示した行。タップ時の遷移先の判定に使う。 */
    private var currentRows: List<Row> = emptyList()

    /** 直近の一覧がフォルダ行(タップで詳細へ移動する行)かどうか。 */
    private var currentIsFolder = true

    /** 選択した1件だけを消す長押しが使えるかどうか。 */
    private var canDeleteRow = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_note_history)

        titleView = findViewById(R.id.noteHistoryTitle)
        viewTabs = findViewById(R.id.noteViewTabs)
        tabAuthors = findViewById(R.id.tabAuthors)
        tabSongs = findViewById(R.id.tabSongs)
        tabArtists = findViewById(R.id.tabArtists)
        searchInput = findViewById(R.id.noteSearch)
        dateFilterView = findViewById(R.id.filterDate)
        resetFilterView = findViewById(R.id.filterReset)
        listView = findViewById(R.id.noteHistoryList)
        emptyView = findViewById(R.id.noteHistoryEmpty)
        clearButton = findViewById(R.id.noteHistoryClear)
        hintView = findViewById(R.id.noteHistoryHint)

        if (savedInstanceState != null) {
            selectedAuthor = savedInstanceState.getString(KEY_SELECTED_AUTHOR)
            selectedSong = savedInstanceState.getString(KEY_SELECTED_SONG)
            selectedArtist = savedInstanceState.getString(KEY_SELECTED_ARTIST)
            searchQuery = savedInstanceState.getString(KEY_QUERY) ?: ""
            dateFilter = runCatching {
                DateFilter.valueOf(savedInstanceState.getString(KEY_DATE_FILTER) ?: "")
            }.getOrDefault(DateFilter.NONE)
            customRangeStart = savedInstanceState.getLong(KEY_RANGE_START)
            customRangeEnd = savedInstanceState.getLong(KEY_RANGE_END)
            customRangeLabel = savedInstanceState.getString(KEY_RANGE_LABEL) ?: ""
            viewMode = runCatching {
                ViewMode.valueOf(savedInstanceState.getString(KEY_VIEW_MODE) ?: "")
            }.getOrDefault(ViewMode.AUTHORS)
            // リスナー登録前に戻す。入力イベントで二重に render しないため。
            if (searchQuery.isNotEmpty()) {
                searchInput.setText(searchQuery)
            }
        }

        // 見方の切り替え(画面のいちばん下に置くタブ)。詳細(ノート一覧)にいるときは見せない。
        tabAuthors.setOnClickListener { switchView(ViewMode.AUTHORS) }
        tabSongs.setOnClickListener { switchView(ViewMode.SONGS) }
        tabArtists.setOnClickListener { switchView(ViewMode.ARTISTS) }

        // 検索は入力のたびに反映する。解除は「条件解除」側でまとめて行う。
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString() ?: ""
                render()
            }
        })

        dateFilterView.setOnClickListener { showDateFilterDialog() }
        resetFilterView.setOnClickListener {
            dateFilter = DateFilter.NONE
            searchInput.setText("")
            searchQuery = ""
            render()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val row = currentRows.getOrNull(position) ?: return@setOnItemClickListener
            when {
                row.author != null -> openDetail { selectedAuthor = row.author }
                row.songKey != null -> openDetail { selectedSong = row.songKey }
                row.artistKey != null -> openDetail { selectedArtist = row.artistKey }
                // 検索結果と曲/アーティスト詳細のノート行は、その投稿者のフォルダへ。
                row.entry != null && selectedAuthor == null -> {
                    // 上の条件で非nullが分かっているので、そのまま使える。
                    val entry = row.entry
                    openDetail {
                        viewMode = ViewMode.AUTHORS
                        selectedAuthor = entry.author
                    }
                }
            }
        }

        // 長押しで、選んだノート1件だけを履歴から消去する。
        // フォルダ行(投稿者/曲/アーティスト)には効かせない。
        // 誤タップで消えないようタイマーは僅かに伸ばし、確認ダイアログを挟む。
        listView.setOnItemLongClickListener { _, _, position, _ ->
            val row = currentRows.getOrNull(position)
            if (!canDeleteRow || currentIsFolder || row?.entry == null) {
                if (!currentIsFolder) {
                    Toast.makeText(this, "消せるノートがありません", Toast.LENGTH_SHORT).show()
                }
                return@setOnItemLongClickListener false
            }
            confirmDeleteNote(row.entry)
            true
        }

        clearButton.setOnClickListener { confirmClear() }

        render()
    }

    /** 詳細へ入る。検索・期間の条件はそのまま引き継ぐ(条件解除でまとめて消える)。 */
    private fun openDetail(go: () -> Unit) {
        selectedAuthor = null
        selectedSong = null
        selectedArtist = null
        go()
        render()
    }

    private fun switchView(mode: ViewMode) {
        if (viewMode == mode) {
            return
        }
        viewMode = mode
        render()
    }

    // 端末の戻る操作は、詳細にいるときだけ1つ前の階層へ戻す。
    override fun onBackPressed() {
        if (selectedAuthor != null || selectedSong != null || selectedArtist != null) {
            selectedAuthor = null
            selectedSong = null
            selectedArtist = null
            render()
            return
        }
        super.onBackPressed()
    }

    // 画面回転などで作り直されても、開いていた表示と絞り込み条件を保つ。
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SELECTED_AUTHOR, selectedAuthor)
        outState.putString(KEY_SELECTED_SONG, selectedSong)
        outState.putString(KEY_SELECTED_ARTIST, selectedArtist)
        outState.putString(KEY_VIEW_MODE, viewMode.name)
        outState.putString(KEY_QUERY, searchQuery)
        outState.putString(KEY_DATE_FILTER, dateFilter.name)
        outState.putLong(KEY_RANGE_START, customRangeStart)
        outState.putLong(KEY_RANGE_END, customRangeEnd)
        outState.putString(KEY_RANGE_LABEL, customRangeLabel)
    }

    private fun render() {
        val author = selectedAuthor
        val song = selectedSong
        val artist = selectedArtist
        val atRoot = author == null && song == null && artist == null

        // 視点タブはルート一覧のときだけ出す。
        viewTabs.visibility = if (atRoot) View.VISIBLE else View.GONE
        updateChrome()

        // 期間とお気に入りはどのビュー・階層でも効かせる。
        // 検索語は分岐ごとに必要な対象へ掛ける。
        val base = filteredBase()
        val q = normalize(searchQuery)

        when {
            author != null -> renderNoteList(
                "ノート履歴 / $author",
                base.filter { it.author == author && matchesQuery(it, q) },
                showAuthor = false,
                emptyMessage = scopedEmpty("この人のノートはまだありません")
            )
            // 見出しの曲名もフォルダと同じルールで表示する
            // (フォルダの分け目は保存の文字列のままだが、表示は曲名だけ。
            //  同じ曲名のフォルダが複数あるときだけアーティスト名を添える)。
            song != null -> renderNoteList(
                "ノート履歴 / ♪ ${songLabel(song, base.map { it.music }.distinct())}",
                base.filter { it.music == song && matchesQuery(it, q) },
                showAuthor = true,
                emptyMessage = scopedEmpty("この曲のノートはまだありません")
            )
            artist != null -> renderNoteList(
                "ノート履歴 / $artist",
                base.filter {
                    it.music.isNotBlank() && splitMusic(it.music).second == artist && matchesQuery(it, q)
                },
                showAuthor = true,
                emptyMessage = scopedEmpty("このアーティストのノートはまだありません")
            )
            // フォルダ一覧で検索をかけたら、投稿者・本文・曲を横断したノートを
            // 平坦に並べる。行をタップすると投稿者フォルダへ移動する。
            viewMode == ViewMode.AUTHORS && q.isNotEmpty() -> renderNoteList(
                "ノート履歴 / 検索結果",
                base.filter { matchesQuery(it, q) },
                showAuthor = true,
                emptyMessage = "一致するノートがありません"
            )
            viewMode == ViewMode.AUTHORS -> renderFolders(base)
            viewMode == ViewMode.SONGS -> renderSongs(base, q)
            else -> renderArtists(base, q)
        }
    }

    /** タブの選択状態とフィルターボタンの文言を表示に合わせる。 */
    private fun updateChrome() {
        selectTab(tabAuthors, viewMode == ViewMode.AUTHORS)
        selectTab(tabSongs, viewMode == ViewMode.SONGS)
        selectTab(tabArtists, viewMode == ViewMode.ARTISTS)

        dateFilterView.text = when (dateFilter) {
            DateFilter.NONE -> "期間"
            DateFilter.TODAY -> "期間: 今日"
            DateFilter.WEEK -> "期間: 過去7日"
            DateFilter.MONTH -> "期間: 今月"
            DateFilter.CUSTOM -> "期間: $customRangeLabel"
        }
        resetFilterView.visibility = if (filtering()) View.VISIBLE else View.GONE

        // 消去ボタン: フォルダ一覧は全件、フォルダ内はその人だけ。
        // 曲/アーティスト詳細は対象が一意にならないので隠す。
        clearButton.visibility =
            if (selectedSong != null || selectedArtist != null) View.GONE else View.VISIBLE
        clearButton.text =
            if (selectedAuthor != null) "このフォルダを消去" else "すべて消去"
    }

    private fun selectTab(tab: TextView, selected: Boolean) {
        tab.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    /** 検索・期間のどちらかが効いているか。 */
    private fun filtering(): Boolean =
        searchQuery.isNotBlank() || dateFilter != DateFilter.NONE

    /** 絞り込み中に0件になったときは条件側のメッセージにする。 */
    private fun scopedEmpty(scoped: String): String =
        if (filtering()) "条件に合うノートがありません" else scoped

    /** 期間フィルターを掛ける(ソート済みの全ノートから)。 */
    private fun filteredBase(): List<NoteEntry> {
        var list = NoteStore.all(this)
        val range = activeRange()
        if (range != null) {
            val (start, end) = range
            list = list.filter { e ->
                // 投稿時刻が取れていない既存データは初回記録時刻で代用する
                // (行に表示している時刻と同じ基準)。
                val posted = timeOf(e)
                posted >= start && posted < end
            }
        }
        return list
    }

    /** 選択中の期間 [開始, 終了)。未指定なら null。 */
    private fun activeRange(): Pair<Long, Long>? {
        val today = startOfDay(System.currentTimeMillis())
        return when (dateFilter) {
            DateFilter.NONE -> null
            DateFilter.TODAY -> today to addDays(today, 1)
            // 過去7日は今日を含めて7日分。
            DateFilter.WEEK -> addDays(today, -6) to addDays(today, 1)
            DateFilter.MONTH -> monthStart() to addMonths(monthStart(), 1)
            DateFilter.CUSTOM -> {
                val start = startOfDay(customRangeStart)
                val end = if (customRangeEnd > 0L) customRangeEnd else addDays(start, 1)
                start to end
            }
        }
    }

    private fun startOfDay(time: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = time
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private fun addDays(time: Long, days: Int): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = time
        c.add(Calendar.DAY_OF_MONTH, days)
        return c.timeInMillis
    }

    private fun addMonths(time: Long, months: Int): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = time
        c.add(Calendar.MONTH, months)
        return c.timeInMillis
    }

    private fun monthStart(): Long {
        val c = Calendar.getInstance()
        c.set(Calendar.DAY_OF_MONTH, 1)
        return startOfDay(c.timeInMillis)
    }

    /**
     * 検索語と候補文字列を正規化して部分一致させる。
     * NFKC で全角/半角を揃え、小文字化し、空白類は落とすことで
     * 「大文字小文字」「全角半角」「スペースの有無」での不一致を避ける。
     */
    private fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), "")

    /** 投稿者名・本文・曲(曲名+アーティスト名)のどれかに一致するか。 */
    private fun matchesQuery(e: NoteEntry, q: String): Boolean {
        if (q.isEmpty()) return true
        return normalize(e.author).contains(q) ||
            normalize(e.body).contains(q) ||
            normalize(e.music).contains(q)
    }

    /**
     * music は「曲名 アーティスト名」を繋げた1文字列(保存形式は変えない)。
     * 最初の空白で振り分ける簡易判定。曲名側に "- " や "( " で始まる続きが
     * ある場合は最後の空白で分ける(例:「烏 - Raven 米津玄師」)。
     * 分割できない場合は曲名側を返し、アーティストは空にする。
     */
    private fun splitMusic(music: String): Pair<String, String> {
        val m = music.trim()
        val first = m.indexOf(' ')
        if (first <= 0) return m to ""
        val rest = m.substring(first + 1)
        val cut = if (rest.startsWith("-") || rest.startsWith("(")) m.lastIndexOf(' ') else first
        if (cut <= 0 || cut >= m.length - 1) return m to ""
        return m.substring(0, cut).trim() to m.substring(cut + 1).trim()
    }

    /**
     * 曲名で見たときに出す文字(フォルダ名と、開きっぱなしの見出しで共用)。
     *
     * アーティスト名は隣に出さない。ただし同じ曲名のフォルダが2つ以上あるときだけ、
     * 区別できるように「曲名 (アーティスト名)」とする。
     * フォルダを分けるのは保存している音楽の文字列(曲名 + アーティスト名)のままなので、
     * 内部的には同じ曲名でもアーティストが違えば別フォルダのまま。
     */
    private fun songLabel(music: String, allMusic: Collection<String>): String {
        val (song, artist) = splitMusic(music)
        val sameTitleCount = allMusic.count { splitMusic(it).first == song }
        return if (sameTitleCount > 1 && artist.isNotBlank()) "$song ($artist)" else song
    }

    /** 投稿者ごとのフォルダ一覧(既存の基本構成)。件数は絞り込み後の実数。 */
    private fun renderFolders(base: List<NoteEntry>) {
        titleView.text = "ノート履歴"
        if (base.isEmpty()) {
            showEmpty(
                if (filtering()) {
                    "条件に合うノートがありません"
                } else {
                    "まだノートがありません。\n" +
                        "DM の一覧や会話でノートを表示すると、ここに自動で記録されます。"
                }
            )
            return
        }
        val folders = base.groupBy { it.author }
            .entries
            .sortedByDescending { it.value.maxOf { e -> e.lastSeenAt } }
        showList(
            folders.map { (author, list) ->
                Row("${author}\n${list.size}件のノート", author = author)
            },
            isFolder = true
        )
    }

    /** 曲(music 文字列)ごとの一覧。音楽なしノートは対象外。 */
    private fun renderSongs(base: List<NoteEntry>, q: String) {
        titleView.text = "ノート履歴 / 曲"
        val groups = base.filter { it.music.isNotBlank() }
            .groupBy { it.music }
            .filter { (music, list) ->
                q.isEmpty() || normalize(music).contains(q) || list.any { matchesQuery(it, q) }
            }
            .entries
            .sortedByDescending { it.value.maxOf { e -> e.lastSeenAt } }
        if (groups.isEmpty()) {
            showEmpty(scopedEmpty("音楽付きノートはまだありません"))
            return
        }
        // フォルダの分け目は保存している音楽の文字列(曲名 + アーティスト名)のままなので、
        // 同じ曲名でもアーティストが違えば別のフォルダになる。表示は曲名だけで、
        // 曲名が同じフォルダが2つ以上あるときだけアーティスト名を添える。
        val allMusic = groups.map { it.key }
        showList(
            groups.map { (music, list) ->
                Row("♪ ${songLabel(music, allMusic)}\n${list.size}件のノート", songKey = music)
            },
            isFolder = true
        )
    }

    /** アーティストごとの一覧。アーティスト名を推測できないノートは対象外。 */
    private fun renderArtists(base: List<NoteEntry>, q: String) {
        titleView.text = "ノート履歴 / アーティスト"
        val groups = base.asSequence()
            .filter { it.music.isNotBlank() }
            .mapNotNull { e -> splitMusic(e.music).second.takeIf { a -> a.isNotBlank() }?.let { it to e } }
            .groupBy({ it.first }, { it.second })
            .filter { (artist, list) ->
                q.isEmpty() || normalize(artist).contains(q) || list.any { matchesQuery(it, q) }
            }
            .entries
            .sortedByDescending { it.value.maxOf { e -> e.lastSeenAt } }
        if (groups.isEmpty()) {
            showEmpty(scopedEmpty("アーティスト情報付きのノートはまだありません"))
            return
        }
        showList(
            groups.map { (artist, list) ->
                Row("$artist\n${list.size}件のノート", artistKey = artist)
            },
            isFolder = true
        )
    }

    /** ノート一覧(投稿者・曲・アーティスト・検索結果の詳細)。 */
    private fun renderNoteList(
        title: String,
        notes: List<NoteEntry>,
        showAuthor: Boolean,
        emptyMessage: String
    ) {
        titleView.text = title
        if (notes.isEmpty()) {
            showEmpty(emptyMessage)
            return
        }
        showList(notes.map { e -> noteRow(e, showAuthor) }, isFolder = false)
    }

    /** ノート1行。showAuthor は投稿者が画面から分からない一覧でのみ付ける。 */
    private fun noteRow(e: NoteEntry, showAuthor: Boolean): Row = Row(
        authorLine = if (showAuthor) e.author else "",
        musicLine = e.music,
        bodyLine = bodyOf(e),
        // 記録時刻ではなく、ノートの表示(○時間前)から逆算した投稿時刻を出す。
        timeLine = postedFormat.format(Date(timeOf(e))),
        entry = e
    )

    /** 期間フィルターの選択ダイアログ。日付指定は日単位で選ぶ。 */
    private fun showDateFilterDialog() {
        val options = arrayOf("期間なし", "今日", "過去7日", "今月", "日付を指定...")
        val checked = when (dateFilter) {
            DateFilter.NONE -> 0
            DateFilter.TODAY -> 1
            DateFilter.WEEK -> 2
            DateFilter.MONTH -> 3
            DateFilter.CUSTOM -> 4
        }
        AlertDialog.Builder(this)
            .setTitle("投稿日時で絞り込む")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                when (which) {
                    0 -> { dateFilter = DateFilter.NONE; dialog.dismiss(); render() }
                    1 -> { dateFilter = DateFilter.TODAY; dialog.dismiss(); render() }
                    2 -> { dateFilter = DateFilter.WEEK; dialog.dismiss(); render() }
                    3 -> { dateFilter = DateFilter.MONTH; dialog.dismiss(); render() }
                    else -> { dialog.dismiss(); showDatePicker() }
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showDatePicker() {
        val now = Calendar.getInstance()
        if (dateFilter == DateFilter.CUSTOM && customRangeStart > 0L) {
            now.timeInMillis = customRangeStart
        }
        DatePickerDialog(
            this,
            { _, year, month, day ->
                val picked = Calendar.getInstance()
                picked.set(year, month, day, 0, 0, 0)
                picked.set(Calendar.MILLISECOND, 0)
                customRangeStart = picked.timeInMillis
                customRangeEnd = addDays(customRangeStart, 1)
                customRangeLabel = dayFormat.format(picked.time)
                dateFilter = DateFilter.CUSTOM
                render()
            },
            now.get(Calendar.YEAR),
            now.get(Calendar.MONTH),
            now.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    /** 行に出す投稿時刻の基準。投稿時刻が取れていない記録は初回記録時刻で代用する。 */
    private fun timeOf(e: NoteEntry): Long = if (e.postedAt > 0L) e.postedAt else e.firstSeenAt

    /**
     * 本文から先頭の音楽を取り除く。
     *
     * 本文には区切り記号(空白や「•」)が含まれるため、音楽の文字列とは完全一致に
     * ならないことがある。その場合は区切り記号を無視して先頭から突き合わせ、
     * 音楽に相当する長さだけ落として残りを返す。一致しなければ本文をそのまま返す。
     */
    private fun textWithoutMusic(body: String, music: String): String {
        var i = 0
        var j = 0
        var cut = 0
        while (i < body.length && j < music.length) {
            if (body[i] == music[j]) {
                i++
                j++
                cut = i
                continue
            }
            if (isSeparator(body[i])) {
                i++
                continue
            }
            if (isSeparator(music[j])) {
                j++
                continue
            }
            // 途中で食い違ったので、音乐の文字列ではないとみなす
            return body
        }
        if (j < music.length) {
            return body
        }
        return body.substring(cut)
    }

    private fun isSeparator(c: Char): Boolean =
        c.isWhitespace() || c == '•' || c == '·' || c == '‧' || c == '∙' || c == '・'

    /** 本文から音楽を取り除いた生の残り(表示の整形前)。 */
    private fun remainderOf(e: NoteEntry): String =
        if (e.music.isBlank()) e.body else textWithoutMusic(e.body, e.music)

    /**
     * 1行に出す本文。
     *
     * 本文の先頭には音楽(曲名・アーティスト名)が混ざっているため、その部分を落として
     * 残りだけを出す。音楽は別の行(♪ の行)に出すので、ここでは重複させない。
     */
    private fun bodyOf(e: NoteEntry): String =
        remainderOf(e).replace(MULTI_SPACE, " ").trim()

    // isFolder=true のときだけ音符マークを持たない行レイアウトを使う。
    private fun showList(rows: List<Row>, isFolder: Boolean) {
        emptyView.visibility = View.GONE
        listView.visibility = View.VISIBLE
        setClearEnabled(true)
        currentRows = rows
        currentIsFolder = isFolder
        canDeleteRow = true
        hintView.visibility = if (isFolder) View.GONE else View.VISIBLE
        listView.adapter = RowAdapter(
            this,
            rows,
            if (isFolder) R.layout.item_note_folder else R.layout.item_note_row
        )
        // 開き直し・絞り込み・階層移動のたびに先頭から見せる。
        listView.setSelection(0)
    }

    private fun showEmpty(message: String) {
        emptyView.text = message
        emptyView.visibility = View.VISIBLE
        listView.visibility = View.GONE
        setClearEnabled(false)
        currentRows = emptyList()
        currentIsFolder = true
        canDeleteRow = false
        hintView.visibility = View.GONE
        listView.adapter = null
    }

    /** 消去は文字だけのボタンなので、押せないときは薄くして分かるようにする。 */
    private fun setClearEnabled(enabled: Boolean) {
        clearButton.isEnabled = enabled
        clearButton.alpha = if (enabled) 1f else 0.4f
    }

    /**
     * 選んだ1件だけを消去するか確認する。
     *
     * 「すべて消去」「フォルダを消去」と同じく誤操作を避けるため確認を挟む。
     * 消すのはその1件だけで、同じフォルダの他のノートは残る。
     */
    private fun confirmDeleteNote(entry: NoteEntry) {
        // 表示は本文から音楽の文字列を落とした残り。曲名と本文を順に確認文言へ載せる。
        val label = listOf(entry.music, bodyOf(entry))
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .ifBlank { entry.body }
        AlertDialog.Builder(this)
            .setTitle("このノートを消去")
            .setMessage("次のノートを履歴から消しますか？\n\n$label\n\nこの操作は取り消せません。")
            .setPositiveButton("消去する") { _, _ ->
                NoteStore.delete(this, entry)
                render()
                Toast.makeText(this, "ノートを1件消去しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun confirmClear() {
        val author = selectedAuthor
        val hasEntries = if (author == null) {
            NoteStore.all(this).isNotEmpty()
        } else {
            NoteStore.byAuthor(this, author).isNotEmpty()
        }
        if (!hasEntries) {
            Toast.makeText(this, "消去する履歴がありません", Toast.LENGTH_SHORT).show()
            return
        }
        val title: String
        val message: String
        if (author == null) {
            title = "履歴を消去"
            message = "すべてのノート履歴を消去しますか？\nこの操作は取り消せません。"
        } else {
            title = "フォルダを消去"
            message = "「$author」のノート履歴を消去しますか？\nこの操作は取り消せません。"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("消去する") { _, _ ->
                if (author == null) {
                    NoteStore.clear(this)
                } else {
                    NoteStore.clearAuthor(this, author)
                }
                render()
                Toast.makeText(this, "ノート履歴を消去しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private companion object {
        const val KEY_SELECTED_AUTHOR = "selectedAuthor"
        const val KEY_SELECTED_SONG = "selectedSong"
        const val KEY_SELECTED_ARTIST = "selectedArtist"
        const val KEY_VIEW_MODE = "viewMode"
        const val KEY_QUERY = "query"
        const val KEY_DATE_FILTER = "dateFilter"
        const val KEY_RANGE_START = "rangeStart"
        const val KEY_RANGE_END = "rangeEnd"
        const val KEY_RANGE_LABEL = "rangeLabel"
        /** 本文から音楽の文字列を除いた後、連続する空白を1つにまとめるための型。 */
        val MULTI_SPACE = Regex("\\s{2,}")
    }

    /**
     * 履歴の1行。
     *
     * - folder行: author を持ち、タップでその投稿者の詳細へ
     * - 曲行/アーティスト行: songKey / artistKey を持ち、タップでその詳細へ
     * - note行: 各行の文字を持ち、entry で(詳細から見たとき)投稿者フォルダへの移動に使う
     */
    private data class Row(
        /** フォルダ行の文字(投稿者・曲・アーティストと件数)。ノート行では使わない。 */
        val text: String = "",
        /** ノート行: 投稿者名(投稿者が画面から分からない一覧でのみ入る)。 */
        val authorLine: String = "",
        /** ノート行: 曲名・アーティスト名(♪ の行)。 */
        val musicLine: String = "",
        /** ノート行: 本文(曲名を除いた残り)。 */
        val bodyLine: String = "",
        /** ノート行: 投稿時刻。 */
        val timeLine: String = "",
        val entry: NoteEntry? = null,
        val author: String? = null,
        val songKey: String? = null,
        val artistKey: String? = null
    )

    /**
     * 1行を描画するアダプタ。フォルダ行とノート行でレイアウトを切り替える。
     *
     * ノート行は「投稿者 / ♪+曲名 / 本文 / 投稿時刻」を1行ずつ別の View に出し、
     * 中身が無い行は消して余白を残さない。1つの TextView に改行で詰めると、
     * 文字が重なって見えたり時刻が本文に紛れたりするため分けている。
     */
    private class RowAdapter(
        private val context: Context,
        private val rows: List<Row>,
        private val layoutRes: Int
    ) : BaseAdapter() {
        private val isFolderRow = layoutRes == R.layout.item_note_folder

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Row = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context).inflate(layoutRes, parent, false)
            val row = rows[position]
            if (isFolderRow) {
                view.findViewById<TextView>(R.id.noteFolderText).text = row.text
                return view
            }
            bindLine(view, R.id.noteRowAuthor, row.authorLine)
            bindLine(view, R.id.noteRowBody, row.bodyLine)
            // 曲名の行は「♪ + 曲名」で1組なので、曲が無いときは行ごと消す。
            val musicLine = view.findViewById<View>(R.id.noteRowMusicLine)
            if (row.musicLine.isBlank()) {
                musicLine.visibility = View.GONE
            } else {
                musicLine.visibility = View.VISIBLE
                view.findViewById<TextView>(R.id.noteRowMusicText).text = row.musicLine
            }
            view.findViewById<TextView>(R.id.noteRowTime).text = row.timeLine
            return view
        }

        /** 文字が無い行は高さごと消す(空の行の余白を残さない)。 */
        private fun bindLine(view: View, id: Int, value: String) {
            val text = view.findViewById<TextView>(id)
            text.text = value
            text.visibility = if (value.isBlank()) View.GONE else View.VISIBLE
        }
    }
}
