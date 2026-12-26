package com.example.instawrapper

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val DM_URL = "https://www.instagram.com/direct/inbox/"
    private val HOME_URL = "https://www.instagram.com/"

    // DM側でブロックする画面(ホーム・発見・リール・投稿作成)
    private val commonBlockedPaths = listOf("/explore", "/reels", "/reel/", "/create")

    private lateinit var webViewContainer: FrameLayout
    private lateinit var tabBar: LinearLayout
    private lateinit var tabDm: TextView
    private lateinit var btnOpenApp: TextView
    private lateinit var btnNotes: TextView

    private lateinit var dmWebView: WebView
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null

    private var lastBackPressedAt = 0L
    private val BACK_PRESS_EXIT_INTERVAL_MS = 2000L

    // 「アプリ」ボタンの誤タップ防止。この時間内に2回押されたときだけ開く。
    private var lastOpenAppPressedAt = 0L
    private val OPEN_APP_DOUBLE_TAP_INTERVAL_MS = 2000L

    // 禁止画面へ短時間に繰り返し飛ばされたかの判定用。
    // InstagramのSPAは同じ画面へ遷移し戻してくるため、
    // この情報がないと「戻る」「読み込み直し」を延々としてしまう。
    private var lastBlockedUrl = ""
    private var lastBlockedHandledAt = 0L
    private val BLOCKED_RETRY_INTERVAL_MS = 5000L

    // ブロック画面(ホームフィード等)を一瞬も見せないための表示ガード。
    // パスが禁止中のときだけ本文を不可視にし、許可された画面へ戻ったら解除する。
    // 解除し忘れると受信箱まで真っ白になるため、遷移のたびに
    // 「現在のパスを見て付け外しする」方式にしている。
    private val blockedPageGuardJs = """
        (function() {
            var path = location.pathname || '/';
            // ホームフィード("/")は完全一致でのみ禁止する。
            // 前方一致にすると "/" がすべてのパスに一致してしまうため。
            var blocked = (path === '/');
            var BLOCKED_PREFIX = ['/explore', '/reels', '/reel/', '/create'];
            for (var i = 0; i < BLOCKED_PREFIX.length; i++) {
                if (path.indexOf(BLOCKED_PREFIX[i]) === 0) { blocked = true; break; }
            }
            var style = document.getElementById('iw-blocked-guard');
            if (blocked) {
                if (!style) {
                    style = document.createElement('style');
                    style.id = 'iw-blocked-guard';
                    (document.head || document.documentElement).appendChild(style);
                }
                style.textContent = 'body > div { visibility: hidden !important; }';
            } else if (style) {
                style.textContent = '';
            }
        })();
    """.trimIndent()

    // WebView(Webページ)内の送信用のファイル選択ランチャー。
    // 例: DMタブで画像アイコンから写真を選んだ場合。ギャラリー等の写真アプリから選ぶ。
    // 選んだファイルはInstagramアプリへ渡さず、WebViewへ返してWeb側から
    // アップロード・送信させる。ここでInstagramアプリへ渡してしまうと、
    // DMで写真を送りたいだけなのにストーリー投稿画面が開いてしまい、
    // 画像を送信できなくなる。
    private val webViewFilePickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFileChooserCallback
        pendingFileChooserCallback = null
        if (result.resultCode != Activity.RESULT_OK) {
            callback?.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data
        val uris = mutableListOf<Uri>()
        // 複数選択の場合。
        val clip = data?.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        }
        // 単一選択の場合。
        data?.data?.let { uris.add(it) }
        callback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webViewContainer = findViewById(R.id.webViewContainer)
        tabBar = findViewById(R.id.tabBar)
        tabDm = findViewById(R.id.tabDm)
        btnOpenApp = findViewById(R.id.btnOpenApp)
        btnNotes = findViewById(R.id.btnNotes)

        CookieManager.getInstance().setAcceptCookie(true)

        dmWebView = createMobileWebView()
        webViewContainer.addView(dmWebView)
        dmWebView.loadUrl(DM_URL)

        // DMは唯一の画面になったため、押しても表示状態を整えるだけ。
        tabDm.setOnClickListener { updateTabStyles() }

        // 「アプリ」: 誤タップで抜けてしまわないよう、2回続けて押したときだけ開く。
        btnOpenApp.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastOpenAppPressedAt > OPEN_APP_DOUBLE_TAP_INTERVAL_MS) {
                lastOpenAppPressedAt = now
                Toast.makeText(this, "もう一度押すとアプリを開きます", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lastOpenAppPressedAt = 0L
            openInstagramAppOrBrowser()
        }

        // ノート履歴の一覧を開く。既存の画面遷移には一切影響しない。
        btnNotes.setOnClickListener {
            startActivity(Intent(this, NoteHistoryActivity::class.java))
        }

        updateTabStyles()
    }

    // Dark mode helpers.
    // WebView forceDark and tab styles must follow the system theme,
    // even when it changes while the app is in the background.
    private fun isDarkModeOn(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Update wrapper UI colors.
        updateTabStyles()
        // Recreate the WebView so its dark-mode rendering matches
        // the new system theme without a stale light/dark page.
        dmWebView.destroy()
        webViewContainer.removeAllViews()
        dmWebView = createMobileWebView()
        webViewContainer.addView(dmWebView)
        dmWebView.loadUrl(DM_URL)
    }

    // 本物のInstagramアプリを開く。
    // 開けない環境ではブラウザのWeb版へフォールバックする。
    //
    // getLaunchIntentForPackage()は端末によってnullを返すことがあるため、
    // まず明示的なLAUNCHERインテントを試し、ダメならパッケージ名指定の
    // MAINインテント、さらにブラウザのWeb版へフォールバックする。
    private fun openInstagramAppOrBrowser() {
        if (openInstagramApp()) {
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HOME_URL)))
        } catch (e: Exception) {
            Toast.makeText(this, "Instagramアプリを開けません", Toast.LENGTH_SHORT).show()
        }
    }

    // 本物のInstagramアプリを起動する。起動できた場合はtrueを返す。
    //
    // getLaunchIntentForPackage()は環境によってnullを返すため、
    // 明示的なLAUNCHERインテントとコンポーネント指定のMAINインテントを順に試す。
    private fun openInstagramApp(): Boolean {
        val candidates = listOf(
            // 実機で確認したInstagramのLAUNCHER Activity
            Intent().apply {
                component = android.content.ComponentName(
                    "com.instagram.android",
                    "com.instagram.android.activity.MainTabActivity"
                )
            },
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage("com.instagram.android")
            }
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return true
            } catch (e: Exception) {
                // 次の候補を試す
            }
        }
        return false
    }

    // ファイル選択をキャンセルとして確定させるヘルパー。
    // WebViewの <input type="file"> は一度開くと必ず値を返さないと固まるため、
    // 何も渡さないまま終わる経路では必ず明示的に解放する。
    private fun clearPendingFileChooserCallback() {
        pendingFileChooserCallback?.onReceiveValue(null)
        pendingFileChooserCallback = null
    }

    // DMなど、Webページ内のファイル選択用。ギャラリー等の写真アプリを開く。
    // 選んだファイルをInstagramアプリへ渡さずWebViewへ返すことで、
    // Webページ側がそのままアップロードして送信する。
    // OpenMultipleDocuments(ドキュメントUI)では「Googleのサービス的な画面」に
    // 見えることがあるため、ACTION_PICK + 画像・動画の外部メディアURIで
    // ギャラリー系アプリに直接開かせる。無い端末向けにフォールバック付き。
    private fun launchWebViewFilePicker(acceptTypes: Array<String>) {
        val allowMultiple = true
        val wantsVideo = acceptTypes.any { it.contains("video", ignoreCase = true) || it == "*/*" }
        val mime = if (acceptTypes.size == 1 && acceptTypes[0].contains("image")) {
            "image/*"
        } else if (acceptTypes.size == 1 && acceptTypes[0].contains("video")) {
            "video/*"
        } else {
            "*/*"
        }
        val baseUri = if (wantsVideo && mime == "video/*") {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val pick = Intent(Intent.ACTION_PICK, baseUri).apply {
            type = mime
            if (allowMultiple) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        try {
            webViewFilePickerLauncher.launch(Intent.createChooser(pick, "写真や動画を選ぶ"))
        } catch (e: Exception) {
            // ギャラリーが無い端末向けのフォールバック(従来のドキュメント選択)。
            try {
                val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = mime
                    addCategory(Intent.CATEGORY_OPENABLE)
                    if (allowMultiple) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                webViewFilePickerLauncher.launch(Intent.createChooser(fallback, "写真や動画を選ぶ"))
            } catch (e2: Exception) {
                clearPendingFileChooserCallback()
            }
        }
    }

    // Webページが受け付けるファイル種別(inputのaccept属性)を尊重する。
    // ページから指定が無い場合のみ、画像・動画に限定する。
    private fun resolveAcceptTypes(params: WebChromeClient.FileChooserParams?): Array<String> {
        val types = params?.acceptTypes?.filter { it.isNotBlank() && it != "null" } ?: emptyList()
        return if (types.isEmpty()) arrayOf("image/*", "video/*") else types.toTypedArray()
    }

    // タブバーの配色。DMが唯一の画面なので、常に「選択中」の見た目にする。
    private fun updateTabStyles() {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val active = if (isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val inactive = if (isDark) 0xFF888888.toInt() else 0xFF9E9E9E.toInt()

        tabDm.setTextColor(active)
        // btnOpenAppはXMLで色指定が無く、テーマ既定色のまま背景と同化して
        // 見えなくなっていたため、非アクティブ色(グレー)を明示的に当てる。
        btnOpenApp.setTextColor(inactive)
        // ノート履歴ボタン
        btnNotes.setTextColor(if (isDark) 0x66FFFFFF else 0x669E9E9E)

        // タブバーの背景はXMLで白に固定されていたため、ダークモードだと
        // 文字が白地のまま描かれて全く見えなくなっていた。
        // 背景も合わせて切り替える。
        tabBar.setBackgroundColor(if (isDark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt())
    }

    // ============================================================
    // 共通 WebView 生成
    // ============================================================

    private val noteBridge = NoteBridge()

    private fun createMobileWebView(): WebView {
        val webView = WebView(this)
        noteBridge.attach(this)
        webView.addJavascriptInterface(noteBridge, "IwNoteBridge")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            // Dark mode: let Instagram follow the system theme.
            // forceDark is set from the current uiMode every time this
            // WebView is created, so toggling the system theme while
            // the app is in background is picked up on next launch.
            runCatching {
                if (isDarkModeOn()) forceDark = WebSettings.FORCE_DARK_ON
                else forceDark = WebSettings.FORCE_DARK_OFF
            }.onFailure {
                forceDark = WebSettings.FORCE_DARK_AUTO
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                wv: WebView?,
                cb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                pendingFileChooserCallback = cb
                // 選んだファイルをWebView(Webページ)へ返して、
                // Webページ側がそのままアップロード・送信する。
                launchWebViewFilePicker(resolveAcceptTypes(params))
                return true
            }
        }

        val fallbackUrl = DM_URL

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (isBlockedPath(url)) {
                    showBlockedToast()
                    return true
                }
                return false
            }

            // InstagramはSPA(React)のため、アプリ内リンクの多くはpushStateで
            // 遷移し、shouldOverrideUrlLoadingを通らない。ここでも同じ判定を
            // 行うことでSPA内遷移によるブロック回避を防ぐ。
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // 先に表示ガードを現在のパスに合わせる(禁止中なら隠す / 戻ったら解除)。
                applyBlockedPageGuard(view)
                if (!isReload && isBlockedPath(url)) {
                    handleBlockedNavigation(view, url, fallbackUrl)
                }
                // SPA遷移ではonPageFinishedが呼ばれないため、
                // ノート検出JSを入れ直してすぐ再検出する。
                view.postDelayed({ view.evaluateJavascript(NotesJs.SCRIPT, null) }, 800)
            }

            // JSからのlocation変更などで「まるごと読み直し」が起きた場合は
            // doUpdateVisitedHistoryを通らないため、読み込み開始時点でも
            // ブロック判定をする(ホームフィードへの遷移を確実に止める)。
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (isBlockedPath(url)) {
                    applyBlockedPageGuard(view)
                    showBlockedToast()
                    view.stopLoading()
                    view.loadUrl(fallbackUrl)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                // 読み込み完了時も表示ガードを合わせ直す(解除漏れの防止)。
                applyBlockedPageGuard(view)
                // ノート検出 JS は起動時に注入しておく。
                // (ノートは SPA 遷移・再読込を繰り返すため、毎回入れ直す必要あり)
                view.evaluateJavascript(NotesJs.SCRIPT, null)
            }
        }
        return webView
    }

    // ブロックする画面。DMの受信箱だけを使うため、ホームフィード・発見・
    // リール・投稿作成には到達させない。
    private fun isBlockedPath(url: String): Boolean {
        return try {
            val path = Uri.parse(url).path ?: "/"
            if (path == "/" || path.isEmpty()) return true
            commonBlockedPaths.any { path.startsWith(it) }
        } catch (e: Exception) {
            false
        }
    }

    private fun showBlockedToast() {
        runOnUiThread {
            Toast.makeText(this, "この機能は無効化されています", Toast.LENGTH_SHORT).show()
        }
    }

    // ブロック画面へ遷移しようとした時の処理。
    //
    // Instagramの左上「←」はSPAの history.back() を呼ぶため、履歴に
    // ホームフィード("/")が残っていると、複数回押すだけでホームフィードへ
    // 入りこんでしまう。そのため、連打で同じURLへ再挑戦された場合も
    // 「中身を消すだけ」で終わらせず、必ず受信箱側へ戻す。
    // トーストは連打で大量に出ないよう、初回だけにする。
    private fun handleBlockedNavigation(view: WebView, url: String, fallbackUrl: String) {
        val now = System.currentTimeMillis()
        val isRepeated = url == lastBlockedUrl && (now - lastBlockedHandledAt) < BLOCKED_RETRY_INTERVAL_MS
        lastBlockedUrl = url
        lastBlockedHandledAt = now

        if (!isRepeated) {
            showBlockedToast()
        }
        if (view.canGoBack()) {
            view.goBack()
        } else {
            view.loadUrl(fallbackUrl)
        }
    }

    // 禁止パスでは本文を不可視にし、許可された画面へ戻ったら解除する。
    // 遷移の隙間にホームフィードなどが一瞬でも描画されないようにするため。
    private fun applyBlockedPageGuard(view: WebView) {
        view.evaluateJavascript(blockedPageGuardJs, null)
    }

    // ============================================================
    // 戻る操作
    // ============================================================

    override fun onBackPressed() {
        if (dmWebView.canGoBack()) {
            dmWebView.goBack()
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackPressedAt < BACK_PRESS_EXIT_INTERVAL_MS) {
                moveTaskToBack(true)
            } else {
                lastBackPressedAt = now
                Toast.makeText(this, "もう一度押すと終了します", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        dmWebView.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        dmWebView.onResume()
        // 履歴を消去して戻ってきた直後など、ページが動いていないと
        // 自動走査が走らないため、復帰時に一度スキャンを促す。
        // (記録済み判定はアプリ側なので、消去後の初回スキャンで記録し直される)
        rescanNotes()
    }

    private fun rescanNotes() {
        val js = "window.__iwNotes && window.__iwNotes.report && window.__iwNotes.report();"
        dmWebView.evaluateJavascript(js, null)
    }
}
