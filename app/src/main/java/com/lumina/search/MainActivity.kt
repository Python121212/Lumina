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
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lumina.search.databinding.ActivityMainBinding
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
    private var suggestJob: Job? = null
    private var suppressTextWatcher = false

    private val adBlocker = AdBlocker()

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
        setupBackHandling()
        updateSearchHint()

        if (savedInstanceState != null) {
            lastQuery = savedInstanceState.getString(STATE_LAST_QUERY)
            val history = binding.webView.restoreState(savedInstanceState)
            val restoredUrl = history?.currentItem?.url
            if (restoredUrl != null && restoredUrl != "about:blank") {
                showingHome = false
                binding.homeView.isVisible = false
                binding.webView.isVisible = true
            }
        } else {
            showHome()
            binding.searchEditText.requestFocus()
            showKeyboard()
        }
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }

    override fun onPause() {
        binding.webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LAST_QUERY, lastQuery)
        binding.webView.saveState(outState)
    }

    override fun onDestroy() {
        suggestJob?.cancel()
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
                    if (!adBlocker.shouldBlock(url, false, pageHost)) return null
                    return blockedResponse(request, url)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (url != null && url == view?.url) {
                        // ページ本体の読み込み（iframe では呼ばれない）
                        pageHost = hostOf(url)
                        adBlocker.resetBlockedCount()
                        supportActionBar?.subtitle = null
                    }
                    if (showingHome) return
                    binding.progressBar.isVisible = true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (showingHome) return
                    binding.progressBar.isVisible = false
                    updateBlockedSubtitle()
                    injectAdBlockCss(view)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (showingHome || request?.isForMainFrame != true) return
                    binding.progressBar.isVisible = false
                    showLoadError()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (showingHome) return
                    binding.progressBar.isVisible = newProgress < 100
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
                loadUrl(engine.buildSearchUrl(query))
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
                    !showingHome && binding.webView.canGoBack() -> binding.webView.goBack()
                    !showingHome -> showHome()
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
            loadUrl(currentEngine.buildSearchUrl(text))
        }
    }

    private fun loadUrl(url: String) {
        hideSuggestions()
        showingHome = false
        binding.homeView.isVisible = false
        binding.webView.isVisible = true
        binding.progressBar.isVisible = true
        binding.webView.loadUrl(url)
    }

    private fun showHome() {
        showingHome = true
        pageHost = null
        adBlocker.resetBlockedCount()
        updateBlockedSubtitle()
        hideSuggestions()
        binding.webView.stopLoading()
        binding.webView.loadUrl("about:blank")
        binding.webView.clearHistory()
        binding.webView.isVisible = false
        binding.progressBar.isVisible = false
        binding.homeView.isVisible = true
        refreshHistory()
    }

    private fun reloadPage() {
        if (currentPageUrl() == null) {
            toast(R.string.no_page_to_open)
            return
        }
        binding.webView.reload()
    }

    private fun currentPageUrl(): String? {
        if (showingHome) return null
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
        suggestJob = lifecycleScope.launch {
            delay(SUGGESTION_DELAY_MS)
            val items = withContext(Dispatchers.IO) { fetchSuggestions(query) }
            if (!isActive) return@launch
            val stillEditing = binding.searchEditText.hasFocus() &&
                binding.searchEditText.text?.toString()?.trim() == query
            if (stillEditing && items.isNotEmpty()) {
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
        val (customHosts, customPaths) = AdBlockRules.parseCustomRules(prefs.customBlockRules)
        adBlocker.updateRules(
            hosts = AdBlockRules.defaultHosts + customHosts,
            paths = AdBlockRules.defaultPaths + customPaths,
            segments = AdBlockRules.defaultSegments,
            allowedHosts = prefs.allowedHosts
        )
    }

    /** ブロックした件数をツールバーのサブタイトルに表示します。 */
    private fun updateBlockedSubtitle() {
        val count = if (prefs.adBlockEnabled && !showingHome) adBlocker.blockedCount() else 0
        supportActionBar?.subtitle = if (count > 0) getString(R.string.blocked_count, count) else null
    }

    /** ページ内の広告要素を隠すスタイルを注入します。 */
    private fun injectAdBlockCss(view: WebView?) {
        if (view == null || !prefs.adBlockEnabled) return
        val host = hostOf(view.url) ?: return
        if (adBlocker.isHostAllowed(host)) return
        view.evaluateJavascript(AdBlockRules.cosmeticScript, null)
    }

    /** ブロックしたリクエストの代わりに返す空のレスポンス。 */
    private fun blockedResponse(request: WebResourceRequest, url: String): WebResourceResponse {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val accept = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value
            .orEmpty()
        return when {
            accept.contains("image/") || IMAGE_EXTENSIONS.any { path.endsWith(it) } ->
                WebResourceResponse("image/gif", null, ByteArrayInputStream(TRANSPARENT_GIF))
            path.endsWith(".js") ->
                WebResourceResponse("application/javascript", "UTF-8", ByteArrayInputStream(ByteArray(0)))
            else ->
                WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
        }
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
        const val APP_VERSION = "1.1.0"
        const val MIN_SUGGESTION_LENGTH = 2
        const val SUGGESTION_DELAY_MS = 250L
        const val MAX_SUGGESTIONS = 8
        const val STATE_LAST_QUERY = "last_query"
        val URL_PATTERN = Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}(:\\d+)?(/.*)?$")
        val IMAGE_EXTENSIONS = listOf(".gif", ".png", ".jpg", ".jpeg", ".webp")

        /** 1x1 の透明 GIF（ブロックした画像の代わりに返します）。 */
        val TRANSPARENT_GIF: ByteArray = Base64.decode(
            "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
            Base64.DEFAULT
        )
    }
}
