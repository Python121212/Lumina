package com.lumina.search

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lumina.search.databinding.ActivityMainBinding
import com.lumina.search.filter.ResourceTypes
import com.lumina.search.index.SearchIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SearchPrefs
    private lateinit var suggestionsAdapter: ArrayAdapter<String>

    private var currentEngine: SearchEngine = SearchEngine.GOOGLE
    private var lastQuery: String? = null
    private var showingHome = true
    private var showingResults = false
    private var suggestJob: Job? = null

    /** 入力途中のキーワードに対する補完候補のキャッシュ（メインスレッドからのみ触ります）。 */
    private val suggestionCache = object : LinkedHashMap<String, List<String>>(
        SUGGESTION_CACHE_SIZE + 1,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>): Boolean =
            size > SUGGESTION_CACHE_SIZE
    }
    private var suppressTextWatcher = false

    /** タブの一覧と、表示中のタブの位置。 */
    private val tabs = ArrayList<Tab>()
    private var activeTab = 0

    private val indexUpdater by lazy { IndexUpdater(this) }
    private lateinit var resultsAdapter: SearchResultsAdapter
    private var searchJob: Job? = null

    /** 端末内の検索インデックス（バックグラウンドで読み込みます）。 */
    @Volatile
    private var searchIndex: SearchIndex? = null

    /** タブ 1 枚の状態。WebView は 1 つを共有し、状態はタブごとに保存します。 */
    private class Tab {
        var kind = KIND_HOME
        var title = ""
        var url: String? = null
        var query: String? = null
        var lastQuery: String? = null
        var pageHost: String? = null
        var blocked = 0
        var state: Bundle? = null
    }

    private val adBlocker by lazy { AdBlocker(this) }

    /** 2 回目の要素非表示の注入（動的に追加される広告向け）。 */
    private var cosmeticSecondPass: Runnable? = null

    /** 現在表示しているページのホスト（shouldInterceptRequest から参照するため volatile）。 */
    @Volatile
    private var pageHost: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = SearchPrefs(this)
        currentEngine = SearchEngine.fromId(prefs.defaultEngineId)
        reloadAdBlockRules()

        setSupportActionBar(binding.toolbar)
        applyWindowInsets()
        setupWebView()
        setupEngineChips()
        setupSearchBox()
        setupSuggestions()
        setupHome()
        setupTabs()
        setupResults()
        setupBackHandling()
        updateSearchHint()

        val state = savedInstanceState
        val restored = state?.getInt(STATE_TAB_COUNT, 0) ?: 0
        if (state != null && restored > 0) {
            for (index in 0 until restored) {
                val tab = Tab()
                tab.kind = state.getInt("tab_kind_$index", KIND_HOME)
                tab.title = state.getString("tab_title_$index", "").orEmpty()
                tab.url = state.getString("tab_url_$index")
                tab.query = state.getString("tab_query_$index")
                tab.lastQuery = state.getString("tab_last_query_$index")
                tab.pageHost = state.getString("tab_page_host_$index")
                tab.blocked = state.getInt("tab_blocked_$index", 0)
                tab.state = state.getBundle("tab_state_$index")
                tabs.add(tab)
            }
            activeTab = state.getInt(STATE_ACTIVE_TAB, 0).coerceIn(0, tabs.lastIndex)
            restoreTab(tabs[activeTab])
        } else {
            tabs.add(Tab())
            activeTab = 0
            showHome()
            binding.searchEditText.requestFocus()
            showKeyboard()
        }
        refreshTabStrip()
        prepareSearchIndex()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
        binding.webView.resumeTimers()
    }

    override fun onPause() {
        binding.webView.onPause()
        // バックグラウンドではタイマーとアニメーションを止めて、電池と CPU を節約します。
        binding.webView.pauseTimers()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveCurrentTab()
        outState.putInt(STATE_TAB_COUNT, tabs.size)
        outState.putInt(STATE_ACTIVE_TAB, activeTab)
        tabs.forEachIndexed { index, tab ->
            outState.putInt("tab_kind_$index", tab.kind)
            outState.putString("tab_title_$index", tab.title)
            outState.putString("tab_url_$index", tab.url)
            outState.putString("tab_query_$index", tab.query)
            outState.putString("tab_last_query_$index", tab.lastQuery)
            outState.putString("tab_page_host_$index", tab.pageHost)
            outState.putInt("tab_blocked_$index", tab.blocked)
            tab.state?.let { outState.putBundle("tab_state_$index", it) }
        }
    }

    override fun onDestroy() {
        suggestJob?.cancel()
        cosmeticSecondPass?.let { binding.webView.removeCallbacks(it) }
        cosmeticSecondPass = null
        binding.webView.stopLoading()
        binding.webView.destroy()
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        menu.findItem(R.id.action_adblock)?.isChecked = prefs.adBlockEnabled
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val host = currentPageHost()
        val allowed = host != null && adBlocker.isHostAllowed(host)
        menu.findItem(R.id.action_allow_site)?.setTitle(
            if (allowed) R.string.action_block_site else R.string.action_allow_site
        )
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_home -> {
                showHome()
                true
            }
            R.id.action_new_tab -> {
                openNewTab()
                true
            }
            R.id.action_reload -> {
                reloadPage()
                true
            }
            R.id.action_open_in_browser -> {
                val url = currentPageUrl()
                if (url == null) {
                    toast(R.string.no_page_to_open)
                } else {
                    openExternally(url)
                }
                true
            }
            R.id.action_share -> {
                sharePage()
                true
            }
            R.id.action_clear_history -> {
                prefs.clearHistory()
                refreshHistory()
                toast(R.string.history_cleared)
                true
            }
            R.id.action_adblock -> {
                val enabled = !prefs.adBlockEnabled
                prefs.adBlockEnabled = enabled
                item.isChecked = enabled
                toast(if (enabled) R.string.adblock_on else R.string.adblock_off)
                reloadCurrentPage()
                true
            }
            R.id.action_allow_site -> {
                toggleSiteAllowance()
                true
            }
            R.id.action_custom_rules -> {
                showCustomRulesDialog()
                true
            }
            R.id.action_update_filters -> {
                updateFilterLists()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // region setup

    /**
     * Android 15 以降はエッジツーエッジが強制されるため、ステータスバー・ナビゲーションバー・
     * キーボードの領域をルートビューのパディングとして確保します。
     */
    private fun applyWindowInsets() {
        val applyIme = Build.VERSION.SDK_INT >= 35
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeBottom = if (applyIme) insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, imeBottom))
            insets
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.webView.apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = true
                // 描画と通信を軽くする設定
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                setGeolocationEnabled(false)
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                defaultTextEncodingName = "UTF-8"
                offscreenPreRaster = true
            }
            overScrollMode = View.OVER_SCROLL_NEVER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // レンダラープロセスを通常の優先度で維持し、バックグラウンドで終了されにくくします。
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    return handleUrl(url)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url?.toString() ?: return null
                    if (request.isForMainFrame) {
                        // ページ本体の読み込み（iframe では呼ばれない）
                        pageHost = hostOf(url)
                        adBlocker.resetBlockedCount()
                        return null
                    }
                    if (!prefs.adBlockEnabled) return null
                    val type = ResourceTypes.guess(url, request.requestHeaders)
                    if (!adBlocker.shouldBlock(url, false, pageHost, type)) return null
                    return blockedResponse(url, type)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    cosmeticSecondPass?.let { binding.webView.removeCallbacks(it) }
                    cosmeticSecondPass = null
                    if (url != null && url == view?.url) {
                        // ページ本体の読み込み（iframe では呼ばれない）
                        pageHost = hostOf(url)
                        adBlocker.resetBlockedCount()
                        supportActionBar?.subtitle = null
                    }
                    if (showingHome || showingResults) return
                    binding.progressBar.isVisible = true
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    // 最初の描画が終わった時点で進捗バーを隠します（読み込み完了を待たない）。
                    if (showingHome || showingResults) return
                    binding.progressBar.isVisible = false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (showingHome || showingResults) return
                    binding.progressBar.isVisible = false
                    currentTab().blocked = adBlocker.blockedCount()
                    updateBlockedSubtitle()
                    injectAdBlockCss(view, url)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (showingHome || showingResults || request?.isForMainFrame != true) return
                    binding.progressBar.isVisible = false
                    showLoadError()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (showingHome || showingResults) return
                    binding.progressBar.isVisible = newProgress < 100
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (title.isNullOrBlank() || showingHome || showingResults) return
                    currentTab().title = title
                    updateActiveTabTitle()
                }
            }
            setDownloadListener { url, _, _, _, _ -> openExternally(url) }
        }
    }

    private fun setupEngineChips() {
        val inflater = LayoutInflater.from(this)
        binding.engineGroup.removeAllViews()
        SearchEngine.entries.forEach { engine ->
            val chip = inflater.inflate(R.layout.item_engine_chip, binding.engineGroup, false) as Chip
            chip.id = View.generateViewId()
            chip.text = engine.label
            chip.tag = engine
            chip.isChecked = engine == currentEngine
            binding.engineGroup.addView(chip)
        }
        binding.engineGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = binding.engineGroup.findViewById<Chip>(checkedId)
                ?: return@setOnCheckedStateChangeListener
            val engine = chip.tag as? SearchEngine ?: return@setOnCheckedStateChangeListener
            if (engine == currentEngine) return@setOnCheckedStateChangeListener

            currentEngine = engine
            prefs.defaultEngineId = engine.id
            updateSearchHint()

            // 検索結果を表示中の場合は、同じキーワードで新しいエンジンで検索し直します。
            val query = lastQuery
            if (query != null && !showingHome) {
                if (engine.isLocal) showLocalResults(query) else loadUrl(engine.buildSearchUrl(query))
            }
        }
    }

    private fun setupSearchBox() {
        binding.searchEditText.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0
            if (actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                submitSearch()
                true
            } else {
                false
            }
        }
        binding.searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (suppressTextWatcher) return
                requestSuggestions(s?.toString()?.trim().orEmpty())
            }
        })
        binding.searchEditText.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) hideSuggestions()
        }
        binding.searchButton.setOnClickListener { submitSearch() }
        binding.clearButton.setOnClickListener {
            setQuery("")
            hideSuggestions()
            binding.searchEditText.requestFocus()
            showKeyboard()
        }
    }

    private fun setupSuggestions() {
        suggestionsAdapter = ArrayAdapter(this, R.layout.item_suggestion, mutableListOf())
        binding.suggestionsList.adapter = suggestionsAdapter
        binding.suggestionsList.setOnItemClickListener { _, _, position, _ ->
            val suggestion = suggestionsAdapter.getItem(position)
                ?: return@setOnItemClickListener
            setQuery(suggestion)
            submitSearch(suggestion)
        }
    }

    private fun setupHome() {
        binding.clearHistoryButton.setOnClickListener {
            prefs.clearHistory()
            refreshHistory()
            toast(R.string.history_cleared)
        }
        refreshHistory()
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.suggestionsList.isVisible -> hideSuggestions()
                    !showingHome && !showingResults && binding.webView.canGoBack() ->
                        binding.webView.goBack()
                    !showingHome || showingResults -> showHome()
                    tabs.size > 1 -> closeTab(activeTab)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // endregion

    // region search

    private fun submitSearch(query: String? = null) {
        val text = (query ?: binding.searchEditText.text?.toString())?.trim().orEmpty()
        if (text.isEmpty()) {
            toast(R.string.enter_search_term)
            return
        }
        hideSuggestions()
        hideKeyboard()
        binding.searchEditText.clearFocus()
        if (binding.searchEditText.text?.toString() != text) {
            setQuery(text)
        }

        if (isUrl(text)) {
            lastQuery = null
            loadUrl(normalizeUrl(text))
        } else {
            lastQuery = text
            prefs.addHistory(text)
            if (currentEngine.isLocal) {
                showLocalResults(text)
            } else {
                loadUrl(currentEngine.buildSearchUrl(text))
            }
        }
    }

    private fun loadUrl(url: String) {
        hideSuggestions()
        showingHome = false
        showingResults = false
        binding.homeView.isVisible = false
        binding.resultsView.isVisible = false
        binding.webView.isVisible = true
        binding.progressBar.isVisible = true
        binding.webView.loadUrl(url)
        val tab = currentTab()
        tab.blocked = 0
        tab.kind = KIND_WEB
        tab.url = url
        tab.query = null
        refreshTabStrip()
    }

    private fun showHome() {
        showingHome = true
        showingResults = false
        pageHost = null
        adBlocker.resetBlockedCount()
        currentTab().blocked = 0
        updateBlockedSubtitle()
        hideSuggestions()
        binding.webView.stopLoading()
        binding.webView.loadUrl("about:blank")
        binding.webView.clearHistory()
        binding.webView.isVisible = false
        binding.resultsView.isVisible = false
        binding.progressBar.isVisible = false
        binding.homeView.isVisible = true
        refreshHistory()
        val tab = currentTab()
        tab.kind = KIND_HOME
        tab.query = null
        refreshTabStrip()
    }

    private fun reloadPage() {
        if (showingResults) {
            currentTab().query?.let { runLocalSearch(it) }
            return
        }
        if (currentPageUrl() == null) {
            toast(R.string.no_page_to_open)
            return
        }
        binding.webView.reload()
    }

    private fun currentPageUrl(): String? {
        if (showingHome || showingResults) return null
        return binding.webView.url?.takeIf { it != "about:blank" }
    }

    private fun currentPageHost(): String? = hostOf(currentPageUrl())

    private fun hostOf(url: String?): String? {
        if (url == null) return null
        return try {
            Uri.parse(url).host?.lowercase()?.removePrefix("www.")
        } catch (e: Exception) {
            null
        }
    }

    /** 設定の変更を反映するために、表示中のページを再読み込みします。 */
    private fun reloadCurrentPage() {
        if (showingResults) {
            currentTab().query?.let { runLocalSearch(it) }
            return
        }
        if (currentPageUrl() == null) {
            updateBlockedSubtitle()
            return
        }
        binding.webView.reload()
    }

    private fun sharePage() {
        val url = currentPageUrl()
        if (url == null) {
            toast(R.string.no_page_to_open)
            return
        }
        val title = binding.webView.title ?: getString(R.string.app_name)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, url)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_via)))
    }

    private fun updateSearchHint() {
        binding.searchEditText.hint = getString(R.string.search_hint_with_engine, currentEngine.label)
    }

    private fun setQuery(text: String) {
        suppressTextWatcher = true
        binding.searchEditText.setText(text)
        binding.searchEditText.setSelection(text.length)
        suppressTextWatcher = false
    }

    private fun isUrl(text: String): Boolean {
        if (text.startsWith("http://", ignoreCase = true) ||
            text.startsWith("https://", ignoreCase = true)
        ) {
            return true
        }
        if (text.any { it.isWhitespace() }) return false
        return URL_PATTERN.matches(text)
    }

    private fun normalizeUrl(text: String): String {
        return if (text.startsWith("http", ignoreCase = true)) text else "https://$text"
    }

    // endregion

    // region suggestions

    private fun requestSuggestions(query: String) {
        suggestJob?.cancel()
        if (query.length < MIN_SUGGESTION_LENGTH || !binding.searchEditText.hasFocus()) {
            binding.suggestionsList.isVisible = false
            return
        }
        // 同じキーワードの候補が手元にあれば、通信せずすぐに表示します。
        val cached = suggestionCache[query]
        if (cached != null) {
            showSuggestions(cached)
            return
        }
        suggestJob = lifecycleScope.launch {
            delay(SUGGESTION_DELAY_MS)
            val items = withContext(Dispatchers.IO) { fetchSuggestions(query) }
            if (!isActive) return@launch
            val stillEditing = binding.searchEditText.hasFocus() &&
                binding.searchEditText.text?.toString()?.trim() == query
            if (stillEditing && items.isNotEmpty()) {
                suggestionCache[query] = items
                showSuggestions(items)
            } else {
                binding.suggestionsList.isVisible = false
            }
        }
    }

    private fun fetchSuggestions(query: String): List<String> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val endpoints = listOf(
            "https://ac.duckduckgo.com/ac/?type=list&q=$encoded",
            "https://suggestqueries.google.com/complete/search?client=firefox&hl=ja&q=$encoded"
        )
        for (endpoint in endpoints) {
            try {
                val items = parseSuggestions(fetchBody(endpoint))
                if (items.isNotEmpty()) return items
            } catch (e: Exception) {
                // 次のエンドポイントを試します。
            }
        }
        return emptyList()
    }

    @Throws(IOException::class)
    private fun fetchBody(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "LuminaSearch/$APP_VERSION")
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun parseSuggestions(body: String): List<String> {
        val trimmed = body.trim()
        val raw = when {
            trimmed.startsWith("[") -> {
                val array = JSONArray(trimmed)
                val items = array.optJSONArray(1) ?: return emptyList()
                (0 until items.length()).map { items.optString(it) }
            }
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                val items = obj.optJSONArray("suggestions") ?: return emptyList()
                (0 until items.length()).map { items.optString(it) }
            }
            else -> return emptyList()
        }
        return raw.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_SUGGESTIONS)
    }

    private fun showSuggestions(items: List<String>) {
        suggestionsAdapter.clear()
        suggestionsAdapter.addAll(items)
        suggestionsAdapter.notifyDataSetChanged()
        binding.suggestionsList.isVisible = true
    }

    private fun hideSuggestions() {
        suggestJob?.cancel()
        binding.suggestionsList.isVisible = false
    }

    // endregion

    // region history

    private fun refreshHistory() {
        val history = prefs.loadHistory()
        val inflater = LayoutInflater.from(this)
        binding.historyGroup.removeAllViews()
        history.forEach { query ->
            val chip = inflater.inflate(R.layout.item_history_chip, binding.historyGroup, false) as Chip
            chip.text = query
            chip.setOnClickListener { submitSearch(query) }
            chip.setOnCloseIconClickListener {
                prefs.removeHistory(query)
                refreshHistory()
            }
            binding.historyGroup.addView(chip)
        }
        binding.historyLabel.isVisible = history.isNotEmpty()
        binding.clearHistoryButton.isVisible = history.isNotEmpty()
    }

    // endregion

    // region ad blocking

    private fun reloadAdBlockRules() {
        adBlocker.refresh()
    }

    /** フィルタリストを取得して、最新の内容に差し替えます。 */
    private fun updateFilterLists() {
        lifecycleScope.launch {
            toast(R.string.filters_updating)
            val result = withContext(Dispatchers.IO) { adBlocker.updateLists() }
            val count = adBlocker.networkRuleCount()
            when {
                result.updated > 0 -> {
                    toast(R.string.filters_updated, count)
                    reloadCurrentPage()
                }
                result.failed == 0 -> toast(R.string.filters_unchanged, count)
                else -> toast(R.string.filters_failed)
            }
        }
    }

    /** ブロックした件数をツールバーのサブタイトルに表示します。 */
    private fun updateBlockedSubtitle() {
        val count = if (prefs.adBlockEnabled && !showingHome && !showingResults) currentTab().blocked else 0
        supportActionBar?.subtitle = if (count > 0) getString(R.string.blocked_count, count) else null
    }

    /**
     * ページ内の広告要素を隠すスタイルを注入します。
     *
     * ページにある class / id / タグ名を調べ、そのページで有効なセレクタだけを注入します。
     * 読み込み後に追加される広告のため、少し遅れて 2 回目を行います。
     */
    private fun injectAdBlockCss(view: WebView?, url: String?, secondPass: Boolean = false) {
        if (view == null || !prefs.adBlockEnabled) return
        val host = hostOf(url) ?: return
        if (hostOf(view.url) != host) return
        if (adBlocker.isHostAllowed(host)) return
        view.evaluateJavascript(CosmeticInjector.COLLECT_SCRIPT) { result ->
            if (hostOf(view.url) != host) return@evaluateJavascript
            lifecycleScope.launch {
                // 集めたキーの解析とセレクタの照合は重いので、UI スレッド之外で行います。
                val css = withContext(Dispatchers.Default) {
                    val keys = CosmeticInjector.parseKeys(result) ?: return@withContext ""
                    val selectors = adBlocker.selectorsFor(host, keys.classes, keys.ids, keys.tags)
                    CosmeticInjector.buildCss(selectors)
                }
                if (css.isEmpty() || hostOf(view.url) != host) return@launch
                view.evaluateJavascript(CosmeticInjector.injectScript(css), null)
            }
        }
        if (!secondPass) {
            val runnable = Runnable { injectAdBlockCss(view, url, secondPass = true) }
            cosmeticSecondPass = runnable
            view.postDelayed(runnable, COSMETIC_SECOND_PASS_MS)
        }
    }

    /** ブロックしたリクエストの代わりに返す空のレスポンス。 */
    private fun blockedResponse(url: String, type: Int): WebResourceResponse {
        val resolved = if (type == ResourceTypes.UNKNOWN) ResourceTypes.guess(url, null) else type
        val (mimeType, body) = when (resolved) {
            ResourceTypes.IMAGE -> "image/gif" to TRANSPARENT_GIF
            ResourceTypes.SCRIPT -> "application/javascript" to EMPTY_BODY
            ResourceTypes.STYLESHEET -> "text/css" to EMPTY_BODY
            ResourceTypes.SUBDOCUMENT -> "text/html" to EMPTY_BODY
            else -> "text/plain" to EMPTY_BODY
        }
        return WebResourceResponse(mimeType, "UTF-8", ByteArrayInputStream(body))
    }

    /** 表示中のサイトについて、広告ブロックの許可 / ブロックを切り替えます。 */
    private fun toggleSiteAllowance() {
        val host = currentPageHost()
        if (host == null) {
            toast(R.string.no_page_to_open)
            return
        }
        val wasAllowed = adBlocker.isHostAllowed(host)
        val allowed = prefs.allowedHosts.toMutableSet()
        if (wasAllowed) {
            allowed.removeAll(adBlocker.allowedEntriesFor(host))
        } else {
            allowed.add(host)
        }
        prefs.allowedHosts = allowed
        reloadAdBlockRules()
        toast(if (wasAllowed) R.string.site_blocked else R.string.site_allowed, host)
        reloadCurrentPage()
    }

    /** カスタムブロックルールを編集するダイアログを表示します。 */
    private fun showCustomRulesDialog() {
        val padding = (16 * resources.displayMetrics.density).toInt()
        val inputLayout = TextInputLayout(this)
        val input = TextInputEditText(inputLayout.context).apply {
            setText(prefs.customBlockRules)
            hint = getString(R.string.custom_rules_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
            maxLines = 12
            setHorizontallyScrolling(false)
        }
        inputLayout.addView(input)
        val container = FrameLayout(this).apply {
            setPadding(padding, padding, padding, padding)
            addView(
                inputLayout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.custom_rules_title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.customBlockRules = input.text?.toString().orEmpty()
                reloadAdBlockRules()
                toast(R.string.rules_saved)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // endregion

    // region tabs

    private fun currentTab(): Tab = tabs[activeTab]

    private fun setupTabs() {
        binding.newTabButton.setOnClickListener { openNewTab() }
    }

    private fun tabTitle(tab: Tab): String = when {
        tab.title.isNotBlank() -> tab.title
        tab.kind == KIND_RESULTS -> tab.query.orEmpty()
        else -> getString(R.string.new_tab)
    }

    private fun refreshTabStrip() {
        binding.tabBar.isVisible = tabs.size > 1
        binding.tabStrip.removeAllViews()
        tabs.forEachIndexed { index, tab ->
            val chip = layoutInflater.inflate(R.layout.item_tab, binding.tabStrip, false) as Chip
            chip.id = View.generateViewId()
            chip.text = tabTitle(tab).take(TAB_TITLE_LENGTH)
            chip.isChecked = index == activeTab
            chip.setOnClickListener { switchToTab(index) }
            chip.setOnCloseIconClickListener { closeTab(index) }
            binding.tabStrip.addView(chip)
        }
    }

    /** 表示中のタブのタイトルだけ更新します（タブの並びは作り直しません）。 */
    private fun updateActiveTabTitle() {
        if (tabs.size <= 1) return
        val chip = binding.tabStrip.getChildAt(activeTab) as? Chip ?: return
        val title = tabTitle(currentTab()).take(TAB_TITLE_LENGTH)
        if (chip.text != title) chip.text = title
    }

    private fun openNewTab() {
        saveCurrentTab()
        tabs.add(Tab())
        activeTab = tabs.lastIndex
        restoreTab(tabs[activeTab])
        refreshTabStrip()
        binding.searchEditText.requestFocus()
        showKeyboard()
    }

    private fun closeTab(index: Int) {
        if (tabs.size <= 1) {
            showHome()
            return
        }
        tabs.removeAt(index)
        when {
            index == activeTab -> {
                activeTab = index.coerceAtMost(tabs.lastIndex)
                restoreTab(tabs[activeTab])
            }
            index < activeTab -> activeTab--
        }
        refreshTabStrip()
    }

    private fun switchToTab(index: Int) {
        if (index == activeTab || index !in tabs.indices) return
        saveCurrentTab()
        activeTab = index
        restoreTab(tabs[index])
        refreshTabStrip()
    }

    /** 表示中のタブの状態を保存します（WebView の履歴とスクロール位置を含みます）。 */
    private fun saveCurrentTab() {
        if (tabs.isEmpty()) return
        val tab = currentTab()
        tab.lastQuery = lastQuery
        tab.pageHost = pageHost
        tab.blocked = adBlocker.blockedCount()
        if (tab.kind == KIND_WEB && !showingHome && !showingResults) {
            val state = Bundle()
            if (binding.webView.saveState(state) != null) tab.state = state
            binding.webView.url?.takeIf { it != "about:blank" }?.let { tab.url = it }
            binding.webView.title?.takeIf { it.isNotBlank() }?.let { tab.title = it }
        }
    }

    /** タブの状態を画面に反映します。 */
    private fun restoreTab(tab: Tab) {
        lastQuery = tab.lastQuery
        pageHost = tab.pageHost
        adBlocker.resetBlockedCount()
        searchJob?.cancel()
        when (tab.kind) {
            KIND_WEB -> {
                showingHome = false
                showingResults = false
                binding.homeView.isVisible = false
                binding.resultsView.isVisible = false
                binding.webView.isVisible = true
                binding.progressBar.isVisible = true
                val state = tab.state
                if (state == null || binding.webView.restoreState(state) == null) {
                    binding.webView.loadUrl(tab.url ?: "about:blank")
                }
            }
            KIND_RESULTS -> showLocalResults(tab.query.orEmpty())
            else -> showHome()
        }
        updateBlockedSubtitle()
    }

    // endregion

    // region local search

    private fun setupResults() {
        resultsAdapter = SearchResultsAdapter { result -> loadUrl(result.url) }
        binding.resultsList.layoutManager = LinearLayoutManager(this)
        binding.resultsList.adapter = resultsAdapter
        binding.resultsUpdateButton.setOnClickListener { updateSearchIndex() }
    }

    /** 端末内のインデックスを読み込みます。未インストールなら Wi-Fi 接続時に取得します。 */
    private fun prepareSearchIndex() {
        lifecycleScope.launch {
            val updater = indexUpdater
            val installed = withContext(Dispatchers.IO) {
                val index = updater.open()
                searchIndex = index
                index != null
            }
            if (!installed && withContext(Dispatchers.IO) { updater.isUnmetered() }) {
                updateSearchIndex()
            }
        }
    }

    private fun showLocalResults(query: String) {
        hideSuggestions()
        hideKeyboard()
        binding.searchEditText.clearFocus()
        showingHome = false
        showingResults = true
        pageHost = null
        binding.webView.stopLoading()
        binding.webView.isVisible = false
        binding.homeView.isVisible = false
        binding.progressBar.isVisible = false
        binding.resultsView.isVisible = true
        val tab = currentTab()
        tab.kind = KIND_RESULTS
        tab.query = query
        tab.title = query
        updateBlockedSubtitle()
        refreshTabStrip()
        runLocalSearch(query)
    }

    private fun runLocalSearch(query: String) {
        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            val index = searchIndex ?: withContext(Dispatchers.IO) {
                indexUpdater.open().also { searchIndex = it }
            }
            if (index == null) {
                resultsAdapter.submit(emptyList())
                binding.resultsStatus.text = ""
                binding.resultsEmpty.isVisible = true
                binding.resultsEmpty.text = getString(R.string.index_not_installed)
                return@launch
            }
            val results = withContext(Dispatchers.Default) {
                try {
                    index.search(query, MAX_LOCAL_RESULTS)
                } catch (e: RuntimeException) {
                    // インデックスが壊れている場合は、空の結果を表示します。
                    emptyList()
                }
            }
            resultsAdapter.submit(results)
            binding.resultsStatus.text = getString(R.string.results_status, results.size, index.documentCount)
            binding.resultsEmpty.isVisible = results.isEmpty()
            binding.resultsEmpty.text = getString(R.string.results_empty)
        }
    }

    private fun updateSearchIndex() {
        binding.resultsStatus.text = getString(R.string.index_updating)
        lifecycleScope.launch {
            val updater = indexUpdater
            val result = withContext(Dispatchers.IO) { updater.update() }
            searchIndex = withContext(Dispatchers.IO) { updater.open() }
            when {
                result.updated -> toast(R.string.index_updated, result.documents)
                result.failed -> toast(R.string.index_failed)
                else -> toast(R.string.index_unchanged)
            }
            if (showingResults) currentTab().query?.let { runLocalSearch(it) }
        }
    }

    // endregion

    // region web view helpers

    private fun handleUrl(url: String): Boolean {
        val scheme = try {
            Uri.parse(url).scheme?.lowercase()
        } catch (e: Exception) {
            null
        }
        val staysInApp = scheme == null ||
            scheme == "http" || scheme == "https" ||
            scheme == "about" || scheme == "javascript" || scheme == "data"
        if (staysInApp) return false

        openExternally(url)
        return true
    }

    private fun openExternally(url: String) {
        val intent = try {
            if (url.startsWith("intent://")) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
        } catch (e: Exception) {
            null
        }
        if (intent == null) {
            toast(R.string.no_app_found)
            return
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // 専用アプリが無い場合は WebView 内で開きます。
            val fallback = intent.data?.toString()
            if (fallback != null &&
                (fallback.startsWith("http://") || fallback.startsWith("https://"))
            ) {
                loadUrl(fallback)
            } else {
                toast(R.string.no_app_found)
            }
        } catch (e: SecurityException) {
            toast(R.string.no_app_found)
        }
    }

    private fun showLoadError() {
        Snackbar.make(binding.root, R.string.load_failed, Snackbar.LENGTH_LONG)
            .setAction(R.string.retry) { binding.webView.reload() }
            .show()
    }

    // endregion

    // region misc

    private fun showKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.showSoftInput(binding.searchEditText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.hideSoftInputFromWindow(binding.searchEditText.windowToken, 0)
    }

    private fun toast(resId: Int, vararg args: Any) {
        val text = if (args.isEmpty()) getString(resId) else getString(resId, *args)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    // endregion

    private companion object {
        const val APP_VERSION = "1.2.0"
        const val COSMETIC_SECOND_PASS_MS = 2500L
        val EMPTY_BODY = ByteArray(0)
        const val MIN_SUGGESTION_LENGTH = 2
        const val SUGGESTION_DELAY_MS = 250L
        const val MAX_SUGGESTIONS = 8
        const val SUGGESTION_CACHE_SIZE = 64
        const val STATE_TAB_COUNT = "tab_count"
        const val STATE_ACTIVE_TAB = "active_tab"
        const val KIND_HOME = 0
        const val KIND_WEB = 1
        const val KIND_RESULTS = 2
        const val TAB_TITLE_LENGTH = 14
        const val MAX_LOCAL_RESULTS = 30
        val URL_PATTERN = Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}(:\\d+)?(/.*)?$")

        /** 1x1 の透明 GIF（ブロックした画像の代わりに返します）。 */
        val TRANSPARENT_GIF: ByteArray = Base64.decode(
            "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
            Base64.DEFAULT
        )
    }
}
