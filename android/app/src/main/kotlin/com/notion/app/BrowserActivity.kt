package com.notion.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.ClipData
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextUtils
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.TypedValue
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.Locale

class BrowserActivity : Activity() {
    private lateinit var titleView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var content: LinearLayout
    private lateinit var browserLoadingOverlay: FrameLayout
    private lateinit var browserLoadingSpinner: ProgressBar
    private lateinit var browserLoadingMessage: TextView
    private lateinit var browserLoadingRetryButton: Button
    private var webView: WebView? = null
    private lateinit var editorToolbar: LinearLayout
    private lateinit var editorFormatRow: HorizontalScrollView
    private lateinit var turnIntoPanel: LinearLayout
    private lateinit var turnIntoButton: TextView
    private var turnIntoOpen: Boolean = false
    private var lastWebTouchX: Float = 0f
    private var lastWebTouchY: Float = 0f
    private var hasLastWebTouch: Boolean = false
    private var loadingPageId: String = ""
    private var isPageLoadPending: Boolean = false
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var openExternalLinksInApp: Boolean = false
    private var showElementInspectorToolbar: Boolean = false
   private var elementInspectorActive: Boolean = false
    private var highlightBlockId: String = ""
    private var highlightSnippet: String = ""

    /** 「先开浏览器、后台创建」流程中，创建失败后返回按钮应直接退出而非重试加载。 */
    private var createFailed: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openExternalLinksInApp =
            intent.getBooleanExtra(EXTRA_OPEN_EXTERNAL_LINKS_IN_APP, false)
       showElementInspectorToolbar =
           intent.getBooleanExtra(EXTRA_SHOW_ELEMENT_INSPECTOR, false)
        highlightBlockId = intent.getStringExtra(EXTRA_BLOCK_ID).orEmpty()
        highlightSnippet = intent.getStringExtra(EXTRA_SNIPPET).orEmpty()
       title = intent.getStringExtra(EXTRA_TITLE).takeUnless { it.isNullOrBlank() } ?: "Notion"
        setContentView(createContentView())
        attachWebView()
        val createError = intent.getStringExtra(EXTRA_CREATE_ERROR)
        when {
            !createError.isNullOrBlank() -> showCreateError(createError)
            intent.getBooleanExtra(EXTRA_PENDING_CREATE, false) -> loadPendingCreatePage()
            else -> loadInitialPage()
        }
        setupEditorToolbarVisibility()
    }

    override fun onDestroy() {
        writeBrowserLog("browser destroyed")
        MemoryDiagnostics.snapshot(
            this,
            "browser_destroy",
            extra = "webViewAlive=${BrowserWebViewHolder.hasLiveWebView()}",
        )
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        elementInspectorActive = false
        detachWebView()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val currentWebView = webView
        val canGoBack = currentWebView?.canGoBack() == true
        val backUrl = previousHistoryUrl(currentWebView, canGoBack)
        // 历史上一页是否仍是「当前这篇笔记」的 SPA 内部状态。
        // 场景：在笔记内把页面移入垃圾箱后，Notion SPA 会自动 pushState 跳到列表视图，
        // 历史栈变成 [笔记页] → [列表视图/笔记的其它内部状态]。此时 canGoBack=true，
        // 若直接 goBack() 会把用户带回那篇**已删除**的笔记页，需要再点一次才能退出。
        // 判据：backUrl 路径里的 pageId 与当前 loadingPageId 相同，视为「同一笔记的内部状态」。
        val backTargetsSamePage = backUrl != null && urlMatchesPage(backUrl, loadingPageId)
        val action = when {
            currentWebView == null -> "finish(webview=null)"
            isPageLoadPending -> "finish(pendingLoad)"
            canGoBack && backTargetsSamePage -> "finish(samePageHistory)"
            canGoBack -> "goBack"
            else -> "finish"
        }
        writeBrowserLog(
            "back pressed: action=$action canGoBack=$canGoBack samePage=$backTargetsSamePage " +
                "pending=$isPageLoadPending loadingPageId=$loadingPageId " +
                "currentUrl=${currentWebView?.url} backUrl=$backUrl",
        )
        // 新笔记尚未加载完时，历史里的上一页属于上一篇笔记，不能 goBack 过去。
        // 另：历史上一页仍是同一篇笔记的内部状态（如删除后的列表视图）时也不 goBack，
        // 否则会钻回已删/已离开的笔记页——此时应当直接退出浏览器。
        if (currentWebView != null && !isPageLoadPending && canGoBack && !backTargetsSamePage) {
            currentWebView.goBack()
            return
        }
        // 单 task 内嵌浏览器：返回即销毁页面，WebView 由 BrowserWebViewHolder 留用。
        finish()
    }

    private fun previousHistoryUrl(view: WebView?, canGoBack: Boolean): String? {
        if (view == null || !canGoBack) return null
        return try {
            val list = view.copyBackForwardList()
            val index = list.currentIndex
            if (index > 0) list.getItemAtIndex(index - 1)?.url else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 判断某个 URL 的路径里是否含有指定 pageId（忽略连字符、大小写）。
     * 与 {@link #urlMatchesLoadingPage} 同源逻辑，抽出来供 back 判定复用。
     */
    private fun urlMatchesPage(url: String, pageId: String): Boolean {
        if (pageId.isEmpty()) return false
        return try {
            Uri.parse(url).pathSegments.any { segment ->
                segment.replace("-", "").lowercase(Locale.US).contains(pageId)
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        BrowserWebViewHolder.cancelIdleRelease()
        // 仅在本次 intent 显式带上该开关时才更新，避免「后台创建/导航」的
        // 二次 intent 把已生效的设置重置为 false。
        if (intent.hasExtra(EXTRA_OPEN_EXTERNAL_LINKS_IN_APP)) {
            openExternalLinksInApp = intent.getBooleanExtra(EXTRA_OPEN_EXTERNAL_LINKS_IN_APP, false)
        }

        // 「先开浏览器、后台创建」失败：切换为错误提示态，等用户返回。
        val createError = intent.getStringExtra(EXTRA_CREATE_ERROR)
        if (!createError.isNullOrBlank()) {
            showCreateError(createError)
            return
        }

        val newPageId = intent.getStringExtra(EXTRA_PAGE_ID)?.orEmpty()?.trim()?.replace("-", "")
        if (newPageId.isNullOrEmpty()) return
        createFailed = false
        highlightBlockId = intent.getStringExtra(EXTRA_BLOCK_ID).orEmpty()
        highlightSnippet = intent.getStringExtra(EXTRA_SNIPPET).orEmpty()
        val newTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        if (newTitle.isNotBlank()) {
            titleView.text = newTitle
            title = newTitle
        }
        showElementInspectorToolbar = intent.getBooleanExtra(EXTRA_SHOW_ELEMENT_INSPECTOR, false)
        val currentWebView = webView
        if (currentWebView != null) {
            val url = "https://www.notion.so/$newPageId"
            writeBrowserLog("reuse webview: pageId=$newPageId title=$newTitle blockId=$highlightBlockId")
            showPageLoading(newPageId)
            currentWebView.stopLoading()
            // 此处不调用 clearHistory()：目标笔记尚未提交，清历史只会保留上一篇笔记。
            // 等目标笔记加载完成后再清（见 onBrowserPageFinished）。
            currentWebView.loadUrl(url)
        } else {
            writeBrowserLog("webview null, recreating: $newPageId")
            attachWebView()
            loadInitialPage()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        writeBrowserLog(
            "browser to background, idle release in ${BrowserWebViewHolder.IDLE_RELEASE_DELAY_MS / 1000}s",
        )
        BrowserWebViewHolder.startIdleRelease()
    }

    override fun onResume() {
        super.onResume()
        writeBrowserLog("browser resumed")
        BrowserWebViewHolder.cancelIdleRelease()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        BrowserWebViewHolder.cancelIdleRelease()
        if (requestCode == PICK_IMAGE_REQUEST_CODE) {
            val uri = data?.data ?: data?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            if (resultCode != RESULT_OK || uri == null) {
                writeBrowserLog(
                    "editor toolbar [image] pick cancelled: resultCode=" + resultCode +
                        " dataNull=" + (data == null),
                )
                return
            }
            writeBrowserLog("editor toolbar [image] picked uri=$uri")
            injectImageAsPaste(uri)
            return
        }
        if (requestCode == FILE_CHOOSER_REQUEST_CODE) {
            val isOk = resultCode == RESULT_OK
            val parsed = if (isOk) {
                WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            } else {
                null
            }
            val clipData = data?.clipData
            val clipCount = clipData?.itemCount ?: 0
            val clipUri0 = if (clipCount > 0) clipData?.getItemAt(0)?.uri else null
            // 部分机型/WebView 的 FileChooserParams.parseResult 只认 intent.getData()，
            // 当系统 PhotoPicker 以 ClipData 回传（getData() 为 null，多选场景常见）时会返回 null，
            // 导致 WebView 把有效选择当作“用户取消”。这里补 ClipData 兜底解析。
            val result = if (parsed != null && parsed.isNotEmpty()) {
                parsed
            } else {
                val manual = mutableListOf<Uri>()
                if (clipData != null) {
                    for (i in 0 until clipData.itemCount) {
                        clipData.getItemAt(i)?.uri?.let { manual.add(it) }
                    }
                }
                data?.data?.let { manual.add(it) }
                manual.toTypedArray().takeIf { it.isNotEmpty() }
            }
            writeBrowserLog(
                "file chooser result: resultCode=" + resultCode +
                    "(" + (if (isOk) "RESULT_OK" else "RESULT_CANCELED/other") + ")" +
                    " dataNull=" + (data == null) +
                    " dataUri=" + data?.data +
                    " clipCount=" + clipCount +
                    " clipUri0=" + clipUri0 +
                    " callbackNull=" + (fileChooserCallback == null) +
                    " parseResultCount=" + (parsed?.size ?: -1) +
                    " finalCount=" + (result?.size ?: -1) +
                    " finalUris=" + (result?.take(3)?.joinToString(",") ?: ""),
            )
            val callback = fileChooserCallback
            fileChooserCallback = null
            if (callback != null) {
                callback.onReceiveValue(result)
            } else {
                writeBrowserLog("file chooser result dropped: fileChooserCallback was null")
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun createContentView(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF7F8FA.toInt())
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            setBackgroundColor(0xFFFFFFFF.toInt())
        }

        toolbar.addView(
            createToolbarIconButton(
                R.drawable.ic_toolbar_back,
                "返回",
            ) { onBackPressed() },
            LinearLayout.LayoutParams(dp(48), dp(48)),
        )

        if (showElementInspectorToolbar) {
            toolbar.addView(
                Button(this).apply {
                    text = "控件"
                    textSize = 13f
                    isAllCaps = false
                    setOnClickListener { toggleElementInspector() }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
       }

        titleView = TextView(this).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF37352F.toInt())
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        toolbar.addView(
            titleView,
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f,
            ),
        )

        toolbar.addView(
            createToolbarIconButton(
                R.drawable.ic_toolbar_search,
                "搜索",
            ) { showInPageSearch() },
            LinearLayout.LayoutParams(dp(48), dp(48)),
        )

        toolbar.addView(
            createToolbarIconButton(
                R.drawable.ic_toolbar_refresh,
                "刷新",
            ) { webView?.reload() },
            LinearLayout.LayoutParams(dp(48), dp(48)),
        )

        root.addView(
            toolbar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48),
            ),
        )

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(
            progressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)),
        )

        val browserContainer = FrameLayout(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        browserContainer.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        browserLoadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
        }
        browserLoadingMessage = TextView(this).apply {
            text = "正在加载笔记…"
            textSize = 15f
            setTextColor(0xFF4B5563.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        browserLoadingRetryButton = Button(this).apply {
            text = "重试"
            visibility = View.GONE
            setOnClickListener { if (createFailed) finish() else retryPendingPage() }
        }
        val loadingContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(
                browserLoadingSpinner,
                LinearLayout.LayoutParams(dp(36), dp(36)),
            )
            addView(
                browserLoadingMessage,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                browserLoadingRetryButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        browserLoadingOverlay = FrameLayout(this).apply {
            setBackgroundColor(0xFFF7F8FA.toInt())
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            addView(
                loadingContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }
        browserContainer.addView(
            browserLoadingOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            browserContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        editorToolbar = createEditorToolbar()
        root.addView(
            editorToolbar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 「转换」面板固定停靠在底部（工具栏之下），打开时收起输入法，占据键盘原来的位置。
        turnIntoPanel = createTurnIntoPanel()
        root.addView(
            turnIntoPanel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)),
        )

        return root
    }

    /**
     * 贴键盘的原生编辑工具栏（方案 A）：仅在输入法弹出时显示，位于 WebView 下方、
     * 随 adjustResize 自动顶到键盘正上方。动作通过 evaluateJavascript 驱动网页编辑器。
     */
    private fun createEditorToolbar(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            visibility = View.GONE
        }

        // 第一排：常用动作（可横向滑动看更多，复刻官方工具栏左滑）。
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(4), 0, dp(4), 0)
        }
        bar.addView(
            createEditorButton("↶", "撤回") { exitTurnIntoThen(false) { sendCtrlKey(KeyEvent.KEYCODE_Z) } },
            editorButtonParams(),
        )
        bar.addView(
            createEditorButton("↷", "前进") { exitTurnIntoThen(false) { sendCtrlKey(KeyEvent.KEYCODE_Y) } },
            editorButtonParams(),
        )
        bar.addView(
            createEditorButton("图片", "上传图片") { exitTurnIntoThen(false) { runInsertImage() } },
            editorButtonParams(),
        )
        turnIntoButton = createEditorButton("转换", "转换成") {
            // 互斥：打开转换时收起 Aa 第二排
            editorFormatRow.visibility = View.GONE
            toggleTurnIntoPanel()
        }
        bar.addView(turnIntoButton, editorButtonParams())
        bar.addView(
            createEditorButton("颜色", "颜色") {
                // 颜色需要网页动作栏：先退出转换并恢复编辑态
                exitTurnIntoThen(true) { runWebAction("color", "color") }
            },
            editorButtonParams(),
        )
        // Aa：展开/收起第二排字体格式（复刻官方 Aa 面板）；与转换互斥。
        bar.addView(
            createEditorButton("Aa", "字体格式") {
                if (turnIntoOpen) {
                    closeTurnInto(reshowIme = false)
                    webView?.postDelayed({ replayBlockTap() }, 250L)
                    webView?.postDelayed({ toggleAaRow() }, 800L)
                } else {
                    toggleAaRow()
                }
            },
            editorButtonParams(),
        )
        bar.addView(
            createEditorButton("更多", "更多") {
                exitTurnIntoThen(true) { runWebAction("more", "more") }
            },
            editorButtonParams(),
        )
        bar.addView(
            createEditorButton("收起", "收起键盘") { hideIme() },
            editorButtonParams(),
        )
        container.addView(
            HorizontalScrollView(this).apply {
                isFillViewport = false
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(0xFFFFFFFF.toInt())
                addView(
                    bar,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)),
        )

        // 第二排：字体格式（键盘快捷键驱动 Notion 富文本，复刻官方 B/I/U/S/链接/代码）。
        val formatBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFF7F8FA.toInt())
            setPadding(dp(4), 0, dp(4), 0)
        }
        val bold = createEditorButton("B", "加粗") { sendCtrlKey(KeyEvent.KEYCODE_B) }
        bold.setTypeface(bold.typeface, Typeface.BOLD)
        formatBar.addView(bold, editorButtonParams())
        val italic = createEditorButton("I", "斜体") { sendCtrlKey(KeyEvent.KEYCODE_I) }
        italic.setTypeface(italic.typeface, Typeface.ITALIC)
        formatBar.addView(italic, editorButtonParams())
        val underline = createEditorButton("U", "下划线") { sendCtrlKey(KeyEvent.KEYCODE_U) }
        underline.paintFlags = underline.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
        formatBar.addView(underline, editorButtonParams())
        val strike = createEditorButton("S", "删除线") {
            sendCtrlKey(KeyEvent.KEYCODE_S, shift = true)
        }
        strike.paintFlags = strike.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
        formatBar.addView(strike, editorButtonParams())
        formatBar.addView(
            createEditorButton("链接", "链接") { sendCtrlKey(KeyEvent.KEYCODE_K) },
            editorButtonParams(),
        )
        formatBar.addView(
            createEditorButton("代码", "行内代码") { sendCtrlKey(KeyEvent.KEYCODE_E) },
            editorButtonParams(),
        )
        editorFormatRow = HorizontalScrollView(this).apply {
            isFillViewport = false
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(0xFFF7F8FA.toInt())
            visibility = View.GONE
            addView(
                formatBar,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        container.addView(
            editorFormatRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)),
        )

        return container
    }

    private fun editorButtonParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.MATCH_PARENT)

    /** 「转换」的原生九宫格：3 列网格，点某项后由 JS 打开 Notion 自带块类型菜单并命中该项。 */
    private fun createTurnIntoPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF7F8FA.toInt())
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        // 可竖向滑动：图标+文字一行两个，向上滑动看更多类型（复刻官方转换菜单）。
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(8))
        }
        val items = listOf(
            Triple("text", R.drawable.ic_nb_text, "文本"),
            Triple("h1", R.drawable.ic_nb_h1, "标题 1"),
            Triple("h2", R.drawable.ic_nb_h2, "标题 2"),
            Triple("h3", R.drawable.ic_nb_h3, "标题 3"),
            Triple("bullet", R.drawable.ic_nb_bullet, "项目符号"),
            Triple("number", R.drawable.ic_nb_number, "编号"),
            Triple("todo", R.drawable.ic_nb_todo, "待办"),
            Triple("toggle", R.drawable.ic_nb_toggle, "折叠"),
            Triple("quote", R.drawable.ic_nb_quote, "引用"),
            Triple("divider", R.drawable.ic_nb_divider, "分割线"),
            Triple("code", R.drawable.ic_nb_code, "代码"),
            Triple("page", R.drawable.ic_nb_page, "页面"),
            Triple("callout", R.drawable.ic_nb_callout, "标注"),
            Triple("equation", R.drawable.ic_nb_equation, "公式块"),
            Triple("synced", R.drawable.ic_nb_synced, "同步区块"),
            Triple("th1", R.drawable.ic_nb_th1, "折叠标题 1"),
            Triple("th2", R.drawable.ic_nb_th2, "折叠标题 2"),
            Triple("th3", R.drawable.ic_nb_th3, "折叠标题 3"),
            Triple("th4", R.drawable.ic_nb_th4, "折叠标题 4"),
            Triple("col2", R.drawable.ic_nb_col2, "2 列"),
            Triple("col3", R.drawable.ic_nb_col3, "3 列"),
            Triple("col4", R.drawable.ic_nb_col4, "4 列"),
            Triple("col5", R.drawable.ic_nb_col5, "5 列"),
        )
        items.chunked(2).forEach { rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowItems.forEach { item ->
                row.addView(
                    createTurnIntoCell(item.first, item.second, item.third),
                    LinearLayout.LayoutParams(0, dp(52), 1f),
                )
            }
            if (rowItems.size < 2) {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(52), 1f))
            }
            listContainer.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)),
            )
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(
                listContainer,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        panel.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        return panel
    }

    private fun createTurnIntoCell(key: String, iconRes: Int, label: String): LinearLayout {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(dp(12), 0, dp(6), 0)
            setOnClickListener {
                // 关面板 -> 回放一次真实触摸重新进入 Notion 编辑态（动作栏只认真实触摸）-> 驱动转换。
                // 普通正文块可用；公式块等无动作栏的类型会 open-fail（只提示，不改正文）。
                closeTurnInto(reshowIme = false)
                webView?.postDelayed({ replayBlockTap() }, 250L)
                webView?.postDelayed({ logBarState() }, 1100L)
                webView?.postDelayed({ runTurnInto(key, label) }, 1700L)
            }
        }
        cell.addView(
            ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
            },
            LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginEnd = dp(10)
            },
        )
        cell.addView(
            TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(0xFF37352F.toInt())
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        return cell
    }

    private fun toggleTurnIntoPanel() {
        if (turnIntoOpen) closeTurnInto(reshowIme = true) else openTurnInto()
    }

    /** 若转换面板开着，先退出并恢复编辑态（让网页动作栏回来）再执行 then；保证同一时刻只一个功能生效。 */
    private fun exitTurnIntoThen(needActionBar: Boolean, then: () -> Unit) {
        editorFormatRow.visibility = View.GONE
        if (!turnIntoOpen) {
            then()
            return
        }
        closeTurnInto(reshowIme = false)
        webView?.postDelayed({ replayBlockTap() }, 250L)
        val delay = if (needActionBar) 1750L else 800L
        webView?.postDelayed({ then() }, delay)
    }

    private fun toggleAaRow() {
        editorFormatRow.visibility =
            if (editorFormatRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    /** 打开：收起输入法，面板占据键盘位置，转换按钮变暗表示激活。 */
    private fun openTurnInto() {
        turnIntoOpen = true
        // 打开面板前先让网页记住当前编辑块（此时键盘/编辑态还在）。
        webView?.evaluateJavascript(
            "(function(){try{return (window.__nliteRememberEditable?" +
                "window.__nliteRememberEditable():'NOFUNC')}catch(e){return 'ERR:'+e}})()",
        ) { r -> writeBrowserLog("editor toolbar [turninto] remember -> $r") }
        turnIntoPanel.visibility = View.VISIBLE
        turnIntoButton.alpha = 0.35f
        editorToolbar.visibility = View.VISIBLE
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        writeBrowserLog("editor toolbar [turninto] panel opened")
    }

    /** 关闭：隐藏面板；reshowIme=true 时自动重新弹出键盘并恢复按钮态。 */
    private fun closeTurnInto(reshowIme: Boolean, imeDelayMs: Long = 120L) {
        if (!turnIntoOpen && turnIntoPanel.visibility != View.VISIBLE) return
        turnIntoOpen = false
        turnIntoPanel.visibility = View.GONE
        turnIntoButton.alpha = 1f
        if (reshowIme) {
            val view = webView
            view?.requestFocus()
            view?.postDelayed({
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(view, 0)
            }, imeDelayMs)
        }
        writeBrowserLog("editor toolbar [turninto] panel closed reshowIme=$reshowIme")
    }

    private fun runTurnInto(key: String, label: String) {
        val view = webView ?: return
        view.requestFocus()
        view.evaluateJavascript(
            "(function(){try{return (window.__nliteTurnInto?" +
                "window.__nliteTurnInto('" + key + "'):'NOFUNC')}catch(e){return 'ERR:'+e}})()",
        ) { r -> writeBrowserLog("editor toolbar [turninto:$key] fired -> $r") }
        view.postDelayed({
            view.evaluateJavascript("(window.__nliteLastTurnResult||'pending')") { r ->
                writeBrowserLog("editor toolbar [turninto:$key] result -> $r")
                if (r != null && r.contains("open-fail")) {
                    // 公式块等没有键盘动作栏的块类型：提示即可，绝不改正文。
                    Toast.makeText(
                        this,
                        "该块类型没有转换菜单（如公式块）",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                if (r != null && !r.contains("pending")) {
                    // 选中完成（或打开失败）后把键盘恢复到可编辑状态。
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(view, 0)
                }
            }
        }, 12000)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // 记录落在 WebView 内的真实触摸坐标：Notion 的动作栏只认「真实触摸进入的编辑态」，
        // 转换选类型时用这个坐标回放一次点击，重新进入编辑态（见 replayWebTap）。
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val wv = webView
            if (wv != null) {
                val loc = IntArray(2)
                wv.getLocationOnScreen(loc)
                val x = ev.rawX
                val y = ev.rawY
                if (x >= loc[0] && x <= loc[0] + wv.width && y >= loc[1] && y <= loc[1] + wv.height) {
                    lastWebTouchX = x - loc[0]
                    lastWebTouchY = y - loc[1]
                    hasLastWebTouch = true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun replayWebTap() {
        val wv = webView ?: return
        if (!hasLastWebTouch) {
            writeBrowserLog("editor toolbar [turninto] replayTap skipped (no touch)")
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, lastWebTouchX, lastWebTouchY, 0)
        val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, lastWebTouchX, lastWebTouchY, 0)
        wv.dispatchTouchEvent(down)
        wv.postDelayed({
            wv.dispatchTouchEvent(up)
            up.recycle()
            writeBrowserLog(
                "editor toolbar [turninto] replayTap at " + lastWebTouchX.toInt() + "," + lastWebTouchY.toInt(),
            )
        }, 40)
        down.recycle()
    }

    private fun replayBlockTap() {
        val view = webView ?: return
        view.evaluateJavascript(
            "(function(){try{return (window.__nliteBlockTapPoint?" +
                "window.__nliteBlockTapPoint():'NOFUNC')}catch(e){return 'ERR:'+e}})()",
        ) { r ->
            writeBrowserLog("editor toolbar [turninto] tapPoint -> $r")
            val m = Regex("PT:(\\d+)x(\\d+)x(\\d+)").find(r ?: "")
            if (m != null) {
                val cx = m.groupValues[1].toFloat()
                val cy = m.groupValues[2].toFloat()
                val iw = m.groupValues[3].toFloat()
                val scale = if (iw > 0f) view.width / iw else 1f
                dispatchTap(view, cx * scale, cy * scale, scale)
            } else {
                // 拿不到目标块位置时退回历史触摸坐标
                replayWebTap()
            }
        }
    }

    private fun dispatchTap(view: WebView, x: Float, y: Float, scale: Float) {
        val now = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, x, y, 0)
        view.dispatchTouchEvent(down)
        view.postDelayed({
            view.dispatchTouchEvent(up)
            up.recycle()
        }, 40)
        down.recycle()
        writeBrowserLog(
            "editor toolbar [turninto] tapAt " + x.toInt() + "," + y.toInt() +
                " scale=" + String.format(Locale.US, "%.2f", scale),
        )
    }

    private fun logBarState() {
        webView?.evaluateJavascript(
            "(function(){try{return (window.__nliteBarState?String(window.__nliteBarState()):'NOFUNC')" +
                "}catch(e){return 'ERR:'+e}})()",
        ) { r -> writeBrowserLog("editor toolbar [turninto] barState=$r") }
    }

    private fun refocusEditable() {
        webView?.evaluateJavascript(
            "(function(){try{return (window.__nliteRefocus?window.__nliteRefocus():'NOFUNC')" +
                "}catch(e){return 'ERR:'+e}})()",
        ) { r -> writeBrowserLog("editor toolbar [turninto] refocus -> $r") }
    }

    private fun showImeAndLog() {
        val view = webView ?: return
        view.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        view.postDelayed({
            val visible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets = window.decorView.rootWindowInsets
                insets != null && insets.isVisible(android.view.WindowInsets.Type.ime())
            } else {
                false
            }
            writeBrowserLog("editor toolbar [turninto] showIme imeVisible=$visible")
            view.evaluateJavascript(
                "(function(){try{return (window.__nliteBarState?String(window.__nliteBarState()):'NOFUNC')}catch(e){return 'ERR:'+e}})()",
            ) { r -> writeBrowserLog("editor toolbar [turninto] barState=$r") }
        }, 700L)
    }

    private fun sendCtrlKey(keyCode: Int, shift: Boolean = false) {
        val view = webView ?: return
        val now = android.os.SystemClock.uptimeMillis()
        var meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) {
            meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        }
        view.requestFocus()
        view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
        view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
        writeBrowserLog("editor toolbar keyevent: code=$keyCode shift=$shift")
    }

    private fun runInsertImage() {
        // 先让网页记住当前编辑位置：选图期间 Activity 会切走，WebView 失焦后
        // Notion 的 contenteditable 选区可能丢失，记下来选完图再聚焦派发粘贴。
        webView?.evaluateJavascript(
            "(function(){try{return (window.__nliteRememberEditable?" +
                "window.__nliteRememberEditable():'NOFUNC')}catch(e){return 'ERR:'+e}})()",
        ) { r -> writeBrowserLog("editor toolbar [image] remember -> $r") }

        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        try {
            startActivityForResult(intent, PICK_IMAGE_REQUEST_CODE)
        } catch (e: ActivityNotFoundException) {
            writeBrowserLog("editor toolbar [image] no image picker: $e")
            Toast.makeText(this, "没有可用的图片选择器", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 把选中的图片压缩成 JPEG，Base64 后交给网页：JS 侧构造真实 File 并派发 paste 事件，
     * 由 Notion 自己的粘贴上传链路处理（不依赖网页插入菜单的 DOM 结构）。
     */
    private fun injectImageAsPaste(uri: Uri) {
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("openInputStream returned null")

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val maxDim = 1600
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxDim ||
                    bounds.outHeight / (sample * 2) >= maxDim
                ) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    ?: throw IllegalStateException("decode returned null")

                val scale = minOf(
                    1f,
                    maxDim.toFloat() / maxOf(decoded.width, decoded.height).coerceAtLeast(1),
                )
                val scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * scale).toInt().coerceAtLeast(1),
                        (decoded.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    decoded
                }
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos)
                val outW = scaled.width
                val outH = scaled.height
                if (scaled !== decoded) decoded.recycle()
                scaled.recycle()
                val jpeg = bos.toByteArray()
                val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                writeBrowserLog(
                    "editor toolbar [image] encoded " + jpeg.size / 1024 + "KB" +
                        " base64=" + b64.length / 1024 + "KB " + outW + "x" + outH,
                )

                runOnUiThread {
                    val view = webView ?: return@runOnUiThread
                    view.requestFocus()
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(view, 0)
                    val js = "(function(){try{return (window.__nlitePasteImage?" +
                        "window.__nlitePasteImage('data:image/jpeg;base64," + b64 + "'):'NOFUNC')" +
                        "}catch(e){return 'ERR:'+e}})()"
                    view.evaluateJavascript(js) { r ->
                        writeBrowserLog("editor toolbar [image] paste -> $r")
                        runOnUiThread {
                            when {
                                r?.contains("NOFUNC") == true -> Toast.makeText(
                                    this,
                                    "页面未就绪，图片插入失败，请稍后重试",
                                    Toast.LENGTH_LONG,
                                ).show()
                                r?.contains("BAD_DATA") == true ||
                                    r?.contains("NO_TARGET") == true ||
                                    r?.startsWith("\"ERR") == true -> Toast.makeText(
                                    this,
                                    "图片插入失败：$r",
                                    Toast.LENGTH_LONG,
                                ).show()
                                else -> Toast.makeText(this, "图片上传中…", Toast.LENGTH_SHORT)
                                    .show()
                            }
                        }
                    }
                    // 结果轮询：JS 侧 __nlitePasteImage 会在最长 20s 内持续判定并更新
                    // __nliteLastPasteResult。原先只在 +4s 读一次，代理链路 stall 时
                    // 上传超过 5s 就被误判为失败，且无任何 UI 反馈。现在在
                    // 4s/10s/20s/30s 逐次读取（绝对时刻），拿到终态即停。
                    var pasteResultResolved = false
                    val resultCheckDelaysMs = longArrayOf(4_000L, 10_000L, 20_000L, 30_000L)
                    for ((index, delayMs) in resultCheckDelaysMs.withIndex()) {
                        val isLastCheck = index == resultCheckDelaysMs.size - 1
                        view.postDelayed({
                            if (pasteResultResolved) return@postDelayed
                            val target = webView ?: return@postDelayed
                            target.evaluateJavascript(
                                "(window.__nliteLastPasteResult||'pending')",
                            ) { r ->
                                writeBrowserLog("editor toolbar [image] result -> $r")
                                runOnUiThread {
                                    when {
                                        r?.contains("ok:imgs=") == true -> {
                                            pasteResultResolved = true
                                            Toast.makeText(this, "图片已插入", Toast.LENGTH_SHORT)
                                                .show()
                                        }
                                        r?.contains("no-change") == true -> {
                                            pasteResultResolved = true
                                            Toast.makeText(
                                                this,
                                                "图片可能未上传成功（网络较慢），请检查后重试",
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                        r?.contains("pending") == true && !isLastCheck -> Unit
                                        else -> if (isLastCheck && !pasteResultResolved) {
                                            pasteResultResolved = true
                                            Toast.makeText(
                                                this,
                                                "图片上传结果未知，请稍后查看页面确认",
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    }
                                }
                            }
                        }, delayMs)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { writeBrowserLog("editor toolbar [image] inject failed: $t") }
            }
        }.start()
    }

    private fun createEditorButton(
        label: String,
        description: String,
        onClick: (TextView) -> Unit,
    ): TextView {
        return TextView(this).apply {
            text = label
            contentDescription = description
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(0xFF37352F.toInt())
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setOnClickListener { onClick(this) }
        }
    }

    private fun runWebAction(action: String, label: String) {
        val view = webView ?: return
        view.evaluateJavascript(
            "(function(){try{return (window.__nliteClickAction?window.__nliteClickAction('" + action +
                "'):'NOFUNC')}catch(e){return 'ERR:'+e}})()",
        ) { result ->
            writeBrowserLog("editor toolbar [$label] -> $result")
        }
    }

    private fun hideIme() {
        if (turnIntoOpen) closeTurnInto(reshowIme = false)
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        webView?.clearFocus()
        editorFormatRow.visibility = View.GONE
        turnIntoPanel.visibility = View.GONE
        editorToolbar.visibility = View.GONE
    }

    private fun setupEditorToolbarVisibility() {
        val decor = window.decorView
        decor.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = Rect()
            decor.getWindowVisibleDisplayFrame(rect)
            val screenHeight = decor.rootView.height
            val heightDiff = screenHeight - rect.bottom
            val imeVisible = heightDiff > screenHeight * 0.15
            // 打开「转换」面板时输入法会主动收起，此时仍要保留工具栏（面板在工具栏下方）。
            val target = if (imeVisible || turnIntoOpen) View.VISIBLE else View.GONE
            if (editorToolbar.visibility != target) {
                editorToolbar.visibility = target
            }
        }
    }

    private fun createToolbarIconButton(
        drawableRes: Int,
        description: String,
        onClick: () -> Unit,
    ): ImageButton {
        return ImageButton(this).apply {
            contentDescription = description
            setImageResource(drawableRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val backgroundValue = TypedValue()
                theme.resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless,
                    backgroundValue,
                    true,
                )
                if (backgroundValue.resourceId != 0) {
                    setBackgroundResource(backgroundValue.resourceId)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setTooltipText(description)
            }
            setOnClickListener { onClick() }
        }
    }

    /**
     * 取消挂起的 file chooser 回调（渲染进程重建 / WebView 复用加载新页面时调用）。
     *
     * 原先只清空回调引用、结果静默丢弃，用户选完文件却毫无反馈，表现为
     * 「点击上传后实际没上传」。现在显式回调 null（WebView 侧按取消处理），
     * 并 Toast 告知用户，日志留痕便于排查。
     */
    private fun cancelPendingFileChooser(reason: String) {
        val callback = fileChooserCallback ?: return
        fileChooserCallback = null
        try {
            callback.onReceiveValue(null)
        } catch (t: Throwable) {
            writeBrowserLog("file chooser cancel callback error: $t")
        }
        writeBrowserLog("file chooser cancelled: $reason")
        Toast.makeText(this, "页面已重载，上传已取消，请重试", Toast.LENGTH_SHORT).show()
    }

    private fun attachWebView() {
        // WebView 重建/复用后，旧页面挂起的 file chooser 回调已失效，
        // 必须先取消，否则选完文件的结果会投递给陌生 WebView 而被静默丢弃。
        cancelPendingFileChooser("webview attached/reused")
        val view = BrowserWebViewHolder.obtain(this)
        webView = view
        content.removeAllViews()
        content.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    /** 渲染探针代际：每次文档提交 +1，旧探针看到代际不符即自行作废。 */
    private var revealProbeGeneration = 0

    /** 上一轮探针读到的页面高度；连续两轮一致（布局稳定）才允许撤遮罩。 */
    private var lastRenderedHeight = -1

    /** 正在等待大纲扫掠完成信号的探针代际；-1 表示无等待。新导航开启新一代探针时作废。 */
    private var outlineSweepWaitGeneration = -1

    /** 大纲扫掠等待的截止时刻（elapsedRealtime），超时强制撤遮罩。 */
    private var outlineSweepWaitDeadline = 0L

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var outlineSweepTimeoutRunnable: Runnable? = null

    private fun revealBrowserOverlay() {
        browserLoadingOverlay.visibility = View.GONE
        progressBar.visibility = View.GONE
    }

    /**
     * 作废大纲扫掠等待：清代际标记并撤销超时兜底回调。
     * 必须在每次新导航提交（showPageLoading / loadPendingCreatePage）与新探针
     * 开启时调用，否则旧页的迟到 done 信号或超时回调会提前撤掉新页遮罩
     * （露出上一页残影——与残影修复同源的事故面）。
     */
    private fun cancelOutlineSweepWait() {
        outlineSweepWaitGeneration = -1
        outlineSweepTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        outlineSweepTimeoutRunnable = null
    }

    /**
     * 内容渲染稳定后、撤遮罩之前，在遮罩后面把大纲全页扫掠跑完。
     *
     * 大纲收集必须程序化滚动整页逼 SPA 加载全部区块，若在露出后进行，
     * 用户会看到页面上下跳动（2026-12-31 用户反馈"首次点开笔记大纲，
     * 笔记还是会上下乱跳"）。改为遮罩下收集：加载遮罩多盖 2~3s，
     * 撤遮罩后页面静止且大纲已完整。
     *
     * 完成信号：JS 扫掠结束经 console 回传 `OUTLINE_SWEEP:done`，
     * 由 onOutlineSweepDone 撤遮罩；脚本未就绪立即放行；
     * [OUTLINE_SWEEP_MAX_WAIT_MS] 兜底超时强制撤遮罩（宁可短暂跳动，
     * 不把用户卡在加载页）。用户触摸终止扫掠时无信号 → 走超时放行。
     */
    private fun startOutlineSweepThenReveal(view: WebView, generation: Int) {
        outlineSweepWaitGeneration = generation
        scheduleOutlineSweepTimeout(generation)
        view.evaluateJavascript(
            "(function(){try{return window.__nlitePreloadSweep?" +
                "(window.__nlitePreloadSweep(),'sweep-started'):'no-sweep'}" +
                "catch(e){return 'no-sweep'}})()",
        ) { r ->
            // 代际匹配已隐含「无新导航提交」（提交点均 cancelOutlineSweepWait）；
            // 再校验 WebView 绑定与挂起态，覆盖换绑等边缘路径。
            if (webView !== view || isPageLoadPending || outlineSweepWaitGeneration != generation) {
                return@evaluateJavascript
            }
            writeBrowserLog("outline sweep kick gen=$generation result=${r ?: "null-callback"}")
            if (r?.contains("sweep-started") != true) {
                // 大纲脚本未就绪（无标题页/注入竞态）：不等待，立即撤遮罩
                cancelOutlineSweepWait()
                revealBrowserOverlay()
            }
        }
    }

    private fun scheduleOutlineSweepTimeout(generation: Int) {
        outlineSweepTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        outlineSweepWaitDeadline =
            android.os.SystemClock.elapsedRealtime() + OUTLINE_SWEEP_MAX_WAIT_MS
        val timeoutRunnable = Runnable {
            if (outlineSweepWaitGeneration == generation) {
                outlineSweepWaitGeneration = -1
                outlineSweepTimeoutRunnable = null
                writeBrowserLog("outline sweep wait timeout gen=$generation, reveal anyway")
                revealBrowserOverlay()
            }
        }
        outlineSweepTimeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, OUTLINE_SWEEP_MAX_WAIT_MS + 200)
    }

    /** BrowserWebViewHolder.onConsoleMessage 识别 OUTLINE_SWEEP:done 前缀后回调。 */
    fun onOutlineSweepDone(path: String) {
        if (outlineSweepWaitGeneration == -1) return
        // 信号必须来自当前正在加载的页面：防止跨页/跨 Activity 的迟到信号
        // 提前撤掉新页遮罩（与渲染探针的代际+pageId 双重校验同口径）。
        if (loadingPageId.isNotEmpty() &&
            !path.lowercase(Locale.US).replace("-", "").contains(loadingPageId)
        ) {
            writeBrowserLog("outline sweep done from stale page ignored: $path")
            return
        }
        cancelOutlineSweepWait()
        writeBrowserLog("outline sweep done, reveal: $path")
        revealBrowserOverlay()
    }

    /**
     * 轮询确认目标笔记已被 SPA 渲染且布局稳定，才撤掉加载遮罩。
     *
     * 判据：`location.pathname` 包含目标 pageId（与 urlMatchesLoadingPage 同口径）
     * **且**页面已出现内容节点（`.notion-page-content` 或 `[data-block-id]`）
     * **且** `scrollHeight` 连续两轮一致（SPA 先挂容器、块流式填充，长页从
     * "节点存在"到"高度稳定"可差 2~3s，期间内容反复跳动——2026-12-31 实测）。
     * 每 200ms 复查一次；超过 [RENDER_REVEAL_MAX_WAIT_MS] 仍未满足则强制放行
     * （如 SPA 改版导致判据失效时宁可短暂残影，也不能永久卡在遮罩上）。
     *
     * 并发：快速 A→B→C 连开时，每个 commit 都开启新一代探针；旧探针的迟到
     * 回调（JS 结果晚于新导航）会命中代际/pageId 双重不符而静默作废，
     * 绝不会替新导航撤遮罩（否则会按旧页的 8s 截止提前露出新页的残影）。
     */
    private fun revealOverlayWhenRendered(view: WebView) {
        if (loadingPageId.isEmpty()) {
            // 没有目标 pageId 可判定（异常路径）：保持旧行为，直接撤遮罩。
            revealBrowserOverlay()
            return
        }
        revealProbeGeneration += 1
        lastRenderedHeight = -1
        // 新一代探针开启：旧代的大纲扫掠等待立即作废，避免旧信号撤新页遮罩
        cancelOutlineSweepWait()
        val generation = revealProbeGeneration
        val pageId = loadingPageId
        val startedAt = android.os.SystemClock.elapsedRealtime()
        writeBrowserLog("render probe start: gen=$generation pageId=$pageId")

        fun superseded(): Boolean =
            webView !== view ||
                isPageLoadPending ||
                loadingPageId != pageId ||
                revealProbeGeneration != generation

        fun probe() {
            // 页面已切换/Activity 已换绑/有新导航：本探针作废，遮罩交给新的流程管理。
            if (superseded()) {
                writeBrowserLog("render probe aborted: gen=$generation superseded")
                return
            }
            // rendered 之外再回报 scrollHeight：Notion SPA 先挂容器、块流式填充，
            // 长页（如几十个小节+大表格）从"节点存在"到"高度稳定"可差 2~3s，
            // 期间高度反复变化——用户看到内容"跳来跳去"。等高度连续两次不变才撤遮罩。
            val js = "(function(){try{" +
                "var pid='" + pageId + "';" +
                "var ok=false;" +
                "if(pid){ok=location.pathname.toLowerCase().indexOf(pid)>=0;}" +
                "var hasContent=document.querySelector('.notion-page-content,[data-block-id]')!=null;" +
                "var h=document.documentElement?document.documentElement.scrollHeight:0;" +
                "return (ok&&hasContent)?'rendered:'+h:'waiting';" +
                "}catch(e){return 'err'}})()"
            view.evaluateJavascript(js) { r ->
                if (superseded()) return@evaluateJavascript
                val rendered = r?.contains("rendered") == true
                val timedOut =
                    android.os.SystemClock.elapsedRealtime() - startedAt >=
                        RENDER_REVEAL_MAX_WAIT_MS
                if (!rendered) {
                    if (timedOut) {
                        writeBrowserLog("render probe gen=$generation timeout, reveal anyway")
                        revealBrowserOverlay()
                    } else {
                        view.postDelayed({ probe() }, RENDER_REVEAL_POLL_INTERVAL_MS)
                    }
                    return@evaluateJavascript
                }
                // 内容已渲染：要求高度与上一轮一致（布局稳定）才进入撤遮罩流程。
                // 高度持续抖动（懒加载循环等）时同样受 8s 总兜底约束，不会挂死遮罩。
                val height = r?.removePrefix("\"rendered:")?.trimEnd('"', ' ')?.toIntOrNull() ?: 0
                if (height == lastRenderedHeight || timedOut) {
                    writeBrowserLog(
                        "render probe gen=$generation done: " +
                            (if (timedOut && height != lastRenderedHeight) {
                                "timeout while unstable, reveal anyway"
                            } else {
                                "content stable height=$height"
                            }),
                    )
                    startOutlineSweepThenReveal(view, generation)
                } else {
                    writeBrowserLog(
                        "render probe gen=$generation waiting stable: height=$height last=$lastRenderedHeight",
                    )
                    lastRenderedHeight = height
                    view.postDelayed({ probe() }, RENDER_REVEAL_POLL_INTERVAL_MS)
                }
            }
        }
        probe()
    }

    private fun detachWebView() {
        BrowserWebViewHolder.detach(this)
        webView = null
    }

    /** WebViewClient 已移至 BrowserWebViewHolder，页面事件经此回调路由到当前 Activity。 */
    internal fun onBrowserPageFinished(view: WebView, url: String) {
        if (view !== webView) return
        if (isPageLoadPending) {
            if (!urlMatchesLoadingPage(url)) {
                writeBrowserLog("ignore stale page finish while loading $loadingPageId: $url")
                return
            }
            isPageLoadPending = false
            // 目标笔记已提交，清掉复用 WebView 里上一篇笔记留下的历史，
            // 让当前笔记成为返回栈根节点；笔记内部后续跳转仍会正常产生历史。
            view.clearHistory()
            writeBrowserLog("target page committed, history cleared: $url")
            // 遮罩不能随文档提交立刻撤：onPageFinished 只代表 HTML 壳到了，
            // SPA 还没渲染出目标笔记，此刻 WebView 画布上仍是上一篇笔记的
            // 最后一帧（WebView 在新页面首次绘制前保留旧画面）。2026-12-31
            // 真机实证：提交仅 0.5~0.7s，残影再多挂 1~3s 才切换，即
            // 「先显示笔记 A、一闪而过才打开笔记 B」。改为轮询确认 SPA
            // 已渲染目标页（URL 含 pageId 且出现内容节点）再撤遮罩，
            // 兜底超时强制放行，见 revealOverlayWhenRendered。
            revealOverlayWhenRendered(view)
        }

        titleView.text = view.title?.takeIf { it.isNotBlank() } ?: title
        view.evaluateJavascript(HIDE_NOTION_FLOATERS_SCRIPT, null)
        view.evaluateJavascript(WEB_ACTION_BAR_SCRIPT, null)
        view.evaluateJavascript(INSTALL_OUTLINE_SCRIPT, null)
        view.evaluateJavascript(HIGHLIGHT_STYLE_SCRIPT, null)
        // 页面加载性能瀑布采集（5s/15s/30s 多次采样，结果经 console 回写原生日志）。
        // 脚本自带「清掉上一组未触发的采样定时器」逻辑，故 onPageFinished 多次回调不会叠加。
        view.evaluateJavascript(PERF_COLLECT_SCRIPT, null)
        BrowserWebViewHolder.injectImageClickScript(view)
        if (highlightBlockId.isNotEmpty()) {
            view.evaluateJavascript(buildHighlightBlockScript(), null)
        }
        if (outlineSweepWaitGeneration != -1) {
            // 遮罩等待期内发生了二次导航（如 SPA ?__dm_a=1 → /p/1289/{id}
            // 重定向）：旧 JS 上下文销毁，等待中的扫掠随之猝死且发不出
            // done 信号；脚本刚已重新注入，在新上下文里重启扫掠并顺延
            // 超时兜底，否则本次首开只能超时撤遮罩、跳变依旧。
            writeBrowserLog("outline sweep re-kick after re-navigation")
            scheduleOutlineSweepTimeout(outlineSweepWaitGeneration)
            view.evaluateJavascript("window.__nlitePreloadSweep && window.__nlitePreloadSweep();", null)
        }
        if (elementInspectorActive) {
            installElementInspector()
        }
    }

    internal fun onBrowserPageError(view: WebView, url: String, description: String) {
        if (view !== webView || !isPageLoadPending || !urlMatchesLoadingPage(url)) return
        writeBrowserLog("target page load failed: $loadingPageId url=$url error=$description")
        browserLoadingSpinner.visibility = View.GONE
        browserLoadingMessage.text = "笔记加载失败，请检查网络后重试"
        browserLoadingRetryButton.visibility = View.VISIBLE
        progressBar.visibility = View.GONE
    }

    internal fun onBrowserProgress(newProgress: Int) {
        progressBar.progress = newProgress
        progressBar.visibility = if (newProgress >= 100) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    internal fun onRendererAutoRecover() {
        elementInspectorActive = false
        Toast.makeText(this, "页面已自动恢复", Toast.LENGTH_SHORT).show()
        attachWebView()
        loadInitialPage()
    }

    private fun showInPageSearch() {
        webView?.evaluateJavascript(INSTALL_IN_PAGE_SEARCH_SCRIPT, null)
    }

    private fun buildHighlightBlockScript(): String {
        val blockId = highlightBlockId.replace("\\", "\\\\").replace("\"", "\\\"")
        val snippet = highlightSnippet.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
(function() {
  var blockId = "$blockId";
  var snippet = "$snippet";

  function highlightElement(el) {
    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
    el.classList.add('notion-search-highlight-pulse');
    setTimeout(function() {
      el.classList.remove('notion-search-highlight-pulse');
    }, 3000);
  }

  function expandToggles(block) {
    var toggle = block.closest('.notion-toggle-block');
    if (!toggle) return;
    var btn = toggle.querySelector('.notion-toggle');
    if (btn) {
      var children = toggle.querySelector('.notion-toggle-block__children');
      if (children && children.offsetParent === null) {
        btn.click();
      }
    }
  }

  var attempts = 0;
  function tryHighlight() {
    attempts++;
    if (blockId) {
      var block = document.querySelector('[data-block-id="' + blockId + '"]');
      if (block) {
        expandToggles(block);
        setTimeout(function() { highlightElement(block); }, 150);
        return;
      }
    }
    if (snippet && snippet.length > 2) {
      var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
        acceptNode: function(node) {
          var parent = node.parentElement;
          if (!parent) return NodeFilter.FILTER_REJECT;
          var tag = parent.tagName;
          if (tag === 'SCRIPT' || tag === 'STYLE') return NodeFilter.FILTER_REJECT;
          if (node.textContent.indexOf(snippet) < 0) return NodeFilter.FILTER_REJECT;
          return NodeFilter.FILTER_ACCEPT;
        }
      });
      while (walker.nextNode()) {
        highlightElement(walker.currentNode.parentElement);
        return;
      }
    }
    if (attempts < 12) {
      setTimeout(tryHighlight, 500);
    }
  }
  tryHighlight();
})();
        """.trimIndent()
    }

    internal fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams,
    ): Boolean {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = filePathCallback
        return try {
            val chooserIntent = fileChooserParams.createIntent()
            writeBrowserLog(
                "file chooser requested: acceptTypes=" +
                    (fileChooserParams.acceptTypes?.joinToString(",") ?: "") +
                    " mode=" + fileChooserParams.mode +
                    " action=" + chooserIntent.action +
                    " type=" + chooserIntent.type +
                    " extraMime=" +
                    (chooserIntent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.joinToString(",") ?: "") +
                    " allowMultiple=" + chooserIntent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false),
            )
            startActivityForResult(chooserIntent, FILE_CHOOSER_REQUEST_CODE)
            true
        } catch (e: ActivityNotFoundException) {
            writeBrowserLog("file chooser launch failed: ActivityNotFoundException ${e.message}")
            fileChooserCallback = null
            Toast.makeText(this, "没有可用的文件选择器", Toast.LENGTH_SHORT).show()
            false
        }
    }

    internal fun shouldOverrideNavigation(uri: Uri): Boolean {
        if (isNotionUri(uri)) return false
        if (openExternalLinksInApp && isWebUri(uri)) {
            writeBrowserLog("open external web link in app: $uri")
            return false
        }
        if (!isExternalUri(uri)) return true
        writeBrowserLog("open external link: $uri")
        openExternally(uri)
        return true
    }

    private fun isNotionUri(uri: Uri): Boolean {
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return matchesDomain(host, "notion.so") ||
            matchesDomain(host, "notion.com") ||
            matchesDomain(host, "notion.co") ||
            matchesDomain(host, "notion.site") ||
            matchesDomain(host, "notionusercontent.com")
    }

    private fun matchesDomain(host: String, domain: String): Boolean {
        return host == domain || host.endsWith(".$domain")
    }

    private fun isExternalUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        return isWebUri(uri) ||
            scheme == "mailto" ||
            scheme == "tel" ||
            scheme == "sms"
    }

    private fun isWebUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        return scheme == "http" || scheme == "https"
    }

    private fun openExternally(uri: Uri): Boolean {
        return try {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                },
            )
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "无法打开链接：$uri", Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun toggleElementInspector() {
        if (webView == null) return
        if (elementInspectorActive) {
            stopElementInspector()
            Toast.makeText(this, "已关闭控件诊断", Toast.LENGTH_SHORT).show()
            return
        }

        elementInspectorActive = true
        installElementInspector()
        Toast.makeText(this, "请点击要查看的网页控件", Toast.LENGTH_LONG).show()
    }

    private fun stopElementInspector() {
        elementInspectorActive = false
        webView?.evaluateJavascript(
            "window.__notionElementInspectorCleanup && " +
                "window.__notionElementInspectorCleanup();",
            null,
        )
    }

    private fun installElementInspector() {
        webView?.evaluateJavascript(
            ELEMENT_INSPECTOR_SCRIPT,
            null,
        )
    }

    private fun showInspectedElement(payload: String) {
        elementInspectorActive = false
        val textView = TextView(this).apply {
            text = payload
            textSize = 11f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextIsSelectable(true)
        }
        val scrollView = android.widget.ScrollView(this).apply {
            addView(textView)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("网页控件信息")
            .setView(scrollView)
            .setNegativeButton("关闭", null)
            .setNeutralButton("复制全部") { _, _ ->
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("网页控件信息", payload))
                Toast.makeText(this, "控件信息已复制", Toast.LENGTH_SHORT).show()
            }
            .create()
        dialog.show()
    }

    internal fun onInspectedElement(payload: String) {
        elementInspectorActive = false
        showInspectedElement(payload)
    }

    private fun showPageLoading(pageId: String) {
        val normalizedPageId = pageId.trim().replace("-", "").lowercase(Locale.US)
        if (normalizedPageId.isEmpty()) return

        // 新导航提交：上一页的大纲扫掠等待必须立即作废（含超时兜底回调），
        // 否则旧页迟到信号/超时会提前撤掉本页遮罩露出残影。
        cancelOutlineSweepWait()
        loadingPageId = normalizedPageId
        isPageLoadPending = true
        createFailed = false
        browserLoadingMessage.text = "正在加载笔记…"
        browserLoadingSpinner.visibility = View.VISIBLE
        browserLoadingRetryButton.text = "重试"
        browserLoadingRetryButton.visibility = View.GONE
        browserLoadingOverlay.visibility = View.VISIBLE
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
    }

    /**
     * 「先开浏览器、后台创建」的初始态：页面尚未创建，先显示加载浮层等待 pageId。
     *
     * 这里**不主动加载任何 URL**：后台预热 WebView 已在灌同源 SPA chunk，
     * 复用 WebView 保持原样即可（浮层不透明、全屏覆盖）。等 [onNewIntent]
     * 收到 pageId 后由 [showPageLoading] 切到正常加载态。
     */
    private fun loadPendingCreatePage() {
        cancelOutlineSweepWait()
        loadingPageId = ""
        isPageLoadPending = true
        createFailed = false
        browserLoadingMessage.text = "正在创建笔记…"
        browserLoadingSpinner.visibility = View.VISIBLE
        browserLoadingRetryButton.visibility = View.GONE
        browserLoadingOverlay.visibility = View.VISIBLE
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        writeBrowserLog("pending create: waiting for page id")
    }

    /** 后台创建失败：展示错误提示，返回按钮直接退出（[createFailed] 控制）。 */
    private fun showCreateError(message: String) {
        createFailed = true
        // 保持 pending：返回键直接退出浏览器，而不是钻回复用 WebView 的历史页。
        isPageLoadPending = true
        browserLoadingSpinner.visibility = View.GONE
        browserLoadingMessage.text = message.ifBlank { "创建失败，请返回重试" }
        browserLoadingRetryButton.text = "返回"
        browserLoadingRetryButton.visibility = View.VISIBLE
        progressBar.visibility = View.GONE
        browserLoadingOverlay.visibility = View.VISIBLE
        writeBrowserLog("pending create failed: $message")
    }

    private fun urlMatchesLoadingPage(url: String): Boolean {
        if (loadingPageId.isEmpty()) return false
        return urlMatchesPage(url, loadingPageId)
    }

    private fun retryPendingPage() {
        val pageId = loadingPageId
        val currentWebView = webView
        if (pageId.isEmpty() || currentWebView == null) return
        showPageLoading(pageId)
        currentWebView.stopLoading()
        currentWebView.loadUrl("https://www.notion.so/$pageId")
    }

    private fun loadInitialPage() {
        val pageId = intent.getStringExtra(EXTRA_PAGE_ID).orEmpty().trim().replace("-", "")
        if (pageId.isEmpty()) {
            showErrorView("缺少页面 ID")
            return
        }
        val url = "https://www.notion.so/$pageId"
        showPageLoading(pageId)
        MemoryDiagnostics.snapshot(this, "browser_open", extra = "pageId=$pageId")
        writeBrowserLog(
            "open page: $pageId url=$url " +
                "openExternalLinksInApp=$openExternalLinksInApp " +
                "title=${intent.getStringExtra(EXTRA_TITLE).orEmpty()}",
        )
        webView?.loadUrl(url)
    }

    internal fun onRendererGoneView(didCrash: Boolean) {
        showErrorView(
            if (didCrash) {
                "Notion WebView 渲染进程已崩溃，已拦截系统杀 App。"
            } else {
                "Notion WebView 渲染进程被系统回收，已拦截系统杀 App。"
            },
        )
    }

    private fun showErrorView(message: String) {
        isPageLoadPending = false
        browserLoadingOverlay.visibility = View.GONE
        progressBar.visibility = View.GONE
        content.removeAllViews()
        content.addView(
            TextView(this).apply {
                text = "$message\n\n可以点返回回到主 App，再重新打开页面。"
                textSize = 15f
                setTextColor(0xFF4B5563.toInt())
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun writeBrowserLog(message: String) {
        BrowserWebViewHolder.writeBrowserLog(message)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_PAGE_ID = "pageId"
        const val EXTRA_TITLE = "title"
        const val EXTRA_OPEN_EXTERNAL_LINKS_IN_APP = "openExternalLinksInApp"
       const val EXTRA_SHOW_ELEMENT_INSPECTOR = "showElementInspector"
        const val EXTRA_BLOCK_ID = "blockId"
        const val EXTRA_SNIPPET = "snippet"

        /** 只开浏览器、进入「正在创建笔记」加载态（此时还没有 pageId）。 */
        const val EXTRA_PENDING_CREATE = "pendingCreate"

        /** 后台创建失败时携带的错误文案，命中后切换为错误提示态。 */
        const val EXTRA_CREATE_ERROR = "createError"
        private const val FILE_CHOOSER_REQUEST_CODE = 9031

        /** 加载遮罩渲染确认的复查间隔与兜底超时（见 revealOverlayWhenRendered）。 */
        private const val RENDER_REVEAL_POLL_INTERVAL_MS = 200L
        private const val RENDER_REVEAL_MAX_WAIT_MS = 8_000L

        /**
         * 遮罩下大纲扫掠的最长等待；超时强制撤遮罩（宁可短暂跳动不挂死加载页）。
         * 真机实测（2026-12-31 邮箱长页）：探针在 SPA 壳阶段即判稳定，扫掠
         * 自身承担内容填充+分块加载，全程 ~6s，4s 窗口会错过 done 信号。
         */
        private const val OUTLINE_SWEEP_MAX_WAIT_MS = 8_000L

        /** 原生工具栏「图片」按钮打开系统相册选图；与 WebChromeClient 的文件选择器分开。 */
        private const val PICK_IMAGE_REQUEST_CODE = 9032

        /**
         * 隐藏 Notion 移动网页自带的「键盘动作栏」(容器背景 --c-keyActBarBac)，
         * 并提供 __nliteClickAction(name)：在隐藏但仍可点的网页动作栏里点击对应按钮，
         * 由原生工具栏代理「新增/转换成/提及/评论/图片」，避免功能丢失。
         */
        private const val WEB_ACTION_BAR_SCRIPT = """
(() => {
  try {
    var sid = 'notion-keyactionbar-hide-style';
    var st = document.getElementById(sid);
    if (!st) { st = document.createElement('style'); st.id = sid; document.head.appendChild(st); }
    st.textContent = '[style*="c-keyActBarBac"]{display:none !important;}';
  } catch (e) {}

  function findBar() {
    var bg = document.querySelector('[style*="c-keyActBarBac"]');
    if (!bg) return null;
    return bg.closest('[role="dialog"]') || bg;
  }
  function label(el) {
    return (el.getAttribute('aria-label') || el.getAttribute('title') || el.innerText || '').trim();
  }
  window.__nliteClickAction = function(name) {
    var bar = findBar();
    if (!bar) return 'NO_BAR';
    var btns = Array.prototype.slice.call(bar.querySelectorAll('[role="button"],button'));
    var info = btns.map(function(b, i){ return i + ':' + (label(b) || b.className || b.tagName); }).join(' | ');
    function clickBy(pred) {
      for (var i = 0; i < btns.length; i++) {
        if (pred(btns[i], i)) { btns[i].click(); return 'OK:' + i + ':' + label(btns[i]); }
      }
      return null;
    }
    var r = null;
    if (name === 'add') r = clickBy(function(b, i){ return i === 0; });
    else if (name === 'turninto') r = clickBy(function(b){ return /turn into|转换成|convert/i.test(label(b)); });
    else if (name === 'color') r = clickBy(function(b){ return /颜色|color/i.test(label(b)); });
    else if (name === 'more') r = clickBy(function(b){ return /更多|more/i.test(label(b)); });
    else if (name === 'mention') r = clickBy(function(b){ return /mention|提及|^@/.test(label(b)); });
    else if (name === 'comment') r = clickBy(function(b){ return /comment|评论|回复/i.test(label(b)); });
    else if (name === 'image') r = clickBy(function(b){ return /image|图片|photo|media|上传/i.test(label(b)); });
    if (!r) return 'NOT_FOUND btns=' + info;
    return r;
  };
  window.__nliteRememberEditable = function() {
    try {
      var el = document.activeElement;
      if (el && el !== document.body && el.isContentEditable) {
        window.__nliteLastEditable = el;
      } else {
        var eds = document.querySelectorAll('[contenteditable="true"]');
        for (var i = 0; i < eds.length; i++) {
          if (eds[i].offsetParent) { window.__nliteLastEditable = eds[i]; break; }
        }
      }
      var t = window.__nliteLastEditable;
      return t ? (t.tagName + ':' + (t.getAttribute('data-block-id') || 'no-block')) : 'NONE';
    } catch (e) { return 'ERR:' + e; }
  };
  // 重新把焦点/选区还给编辑块：Notion 的键盘动作栏(含转换)是随编辑态渲染的，
  // 收起键盘后它会消失；refocus 后有机会重建，返回是否已出现动作栏。
  window.__nliteRefocus = function() {
    try {
      var el = window.__nliteLastEditable;
      if (!el || !document.contains(el)) {
        var eds = document.querySelectorAll('[contenteditable="true"]');
        el = null;
        for (var i = 0; i < eds.length; i++) {
          if (eds[i].offsetParent) { el = eds[i]; break; }
        }
      }
      if (el) {
        window.__nliteLastEditable = el;
        try { el.focus(); } catch (e) {}
        try {
          var sel = window.getSelection();
          var r = document.createRange();
          r.selectNodeContents(el);
          r.collapse(false);
          sel.removeAllRanges();
          sel.addRange(r);
        } catch (e2) {}
      }
      var bar = document.querySelector('[style*="c-keyActBarBac"]');
      return (el ? el.tagName : 'NONE') + '|bar=' + (!!bar) +
        '|active=' + (document.activeElement ? document.activeElement.tagName : 'null');
    } catch (e) { return 'ERR:' + e; }
  };
  window.__nlitePasteImage = function(dataUrl) {
    try {
      var m = /^data:([^;]+);base64,([\s\S]*)$/.exec(dataUrl || '');
      if (!m) return 'BAD_DATA';
      var bin = atob(m[2]);
      var arr = new Uint8Array(bin.length);
      for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
      var type = m[1];
      var name = 'pasted-' + Date.now() + (type.indexOf('png') >= 0 ? '.png' : '.jpg');
      var file = new File([arr], name, { type: type });
      var target = window.__nliteLastEditable;
      if (!target || !document.contains(target)) target = document.activeElement;
      if (!target || target === document.body) {
        var eds = document.querySelectorAll('[contenteditable="true"]');
        for (var k = 0; k < eds.length; k++) {
          if (eds[k].offsetParent) { target = eds[k]; break; }
        }
      }
      if (!target) return 'NO_TARGET';
      try { target.focus(); } catch (e) {}
      var before = document.querySelectorAll('img').length;
      window.__nliteLastPasteResult = 'dispatched';
      function fire(kind) {
        var dt = new DataTransfer();
        dt.items.add(file);
        var ev;
        if (kind === 'paste') {
          ev = new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true });
        } else {
          var r = target.getBoundingClientRect();
          ev = new DragEvent('drop', {
            dataTransfer: dt, bubbles: true, cancelable: true,
            clientX: r.left + 20, clientY: r.top + 20
          });
        }
        return target.dispatchEvent(ev) ? 'notPrevented' : 'prevented';
      }
      var state = fire('paste');
      // 判定窗口从固定 2.5s+2.5s 延长到最长 20s：代理链路 stall 时上传经常
      // 超过 5s，旧逻辑会把实际成功的上传误判为 no-change。每秒轮询 img
      // 数量，出现新增即 ok；2.5s 后补发一次 drop 兜底；20s 仍无变化才
      // 判 no-change（原生侧会在 4s/10s/20s/30s 轮询读取该结果）。
      var pasteStartMs = Date.now();
      var dropTried = false;
      var pasteTimer = setInterval(function() {
        try {
          var after = document.querySelectorAll('img').length;
          if (after > before) {
            window.__nliteLastPasteResult = 'ok:imgs=' + before + '->' + after;
            clearInterval(pasteTimer);
            return;
          }
          var elapsed = Date.now() - pasteStartMs;
          if (!dropTried && elapsed > 2500) {
            dropTried = true;
            try { fire('drop'); } catch (e2) {}
          }
          if (elapsed > 20000) {
            window.__nliteLastPasteResult = 'no-change:' + (dropTried ? 'drop-tried' : 'paste-only');
            clearInterval(pasteTimer);
          }
        } catch (pe) {
          window.__nliteLastPasteResult = 'ERR:' + pe;
          clearInterval(pasteTimer);
        }
      }, 1000);
      return 'PASTE:' + state + ' imgs=' + before + ' target=' + target.tagName;
    } catch (e) { return 'ERR:' + e; }
  };
  var TURN_ALIASES = {
    text: ['文本', 'text', '正文'],
    h1: ['标题 1', '标题1', 'heading 1'],
    h2: ['标题 2', '标题2', 'heading 2'],
    h3: ['标题 3', '标题3', 'heading 3'],
    bullet: ['项目符号列表', '项目符号', '无序列表', 'bulleted list'],
    number: ['编号列表', '编号', '数字列表', 'numbered list'],
    todo: ['待办事项', '待办列表', '待办', 'to-do list', 'todo'],
    toggle: ['折叠列表', '折叠', 'toggle list'],
    quote: ['引用', 'quote'],
    divider: ['分割线', 'divider'],
    code: ['代码', 'code'],
    page: ['页面', 'page'],
    callout: ['标注', 'callout'],
    equation: ['公式块', '公式', 'equation'],
    synced: ['同步区块', '同步', 'synced block', 'synced'],
    th1: ['折叠标题 1', '折叠标题1', 'toggle heading 1'],
    th2: ['折叠标题 2', '折叠标题2', 'toggle heading 2'],
    th3: ['折叠标题 3', '折叠标题3', 'toggle heading 3'],
    th4: ['折叠标题 4', '折叠标题4', 'toggle heading 4'],
    col2: ['2 列', '2列', '两列', '2 columns'],
    col3: ['3 列', '3列', '三列', '3 columns'],
    col4: ['4 列', '4列', '四列', '4 columns'],
    col5: ['5 列', '5列', '五列', '5 columns']
  };
  function nnorm(s) { return (s || '').toLowerCase().replace(/\s+/g, ''); }
  function visibleMenuRoots() {
    var roots = Array.prototype.slice.call(
      document.querySelectorAll('[role="menu"],[role="dialog"],[role="listbox"],[data-radix-popper-content-wrapper]')
    );
    return roots.filter(function(r) {
      var b = r.getBoundingClientRect();
      return b.width > 0 && b.height > 0;
    });
  }
  window.__nliteBlockTapPoint = function() {
    try {
      var el = window.__nliteLastEditable;
      if (!el || !document.contains(el)) {
        var eds = document.querySelectorAll('[contenteditable="true"]');
        el = null;
        for (var i = 0; i < eds.length; i++) { if (eds[i].offsetParent) { el = eds[i]; break; } }
      }
      if (!el) return 'NO_TARGET';
      window.__nliteLastEditable = el;
      try { el.scrollIntoView({ block: 'center', inline: 'nearest' }); } catch (e) { try { el.scrollIntoView(); } catch (e2) {} }
      var r = el.getBoundingClientRect();
      var cssX = r.left + Math.min(r.width / 2, 120);
      var cssY = r.top + r.height / 2;
      var iw = window.innerWidth || document.documentElement.clientWidth || 0;
      return 'PT:' + Math.round(cssX) + 'x' + Math.round(cssY) + 'x' + Math.round(iw);
    } catch (e) { return 'ERR:' + e; }
  };
  window.__nliteBarState = function() {
    try { return !!document.querySelector('[style*="c-keyActBarBac"]'); } catch (e) { return 'ERR'; }
  };
  window.__nliteSlashTurnInto = function(key) {
    // 已停用：Notion 移动网页没有斜杠菜单，execCommand('/') 只会污染正文。
    return 'DISABLED';
    try {
      var aliases = (TURN_ALIASES[key] || [key]).map(nnorm);
      var el = window.__nliteLastEditable;
      if (!el || !document.contains(el)) {
        var eds = document.querySelectorAll('[contenteditable="true"]');
        el = null;
        for (var i = 0; i < eds.length; i++) {
          if (eds[i].offsetParent) { el = eds[i]; break; }
        }
      }
      if (!el) return 'NO_EDIT';
      window.__nliteLastEditable = el;
      try { el.focus(); } catch (e) {}
      var inserted = false;
      try { inserted = document.execCommand('insertText', false, '/'); } catch (e) { inserted = false; }
      if (!inserted) return 'EXEC_FAIL';
      var tries = 0;
      var timer = setInterval(function() {
        tries++;
        var roots = visibleMenuRoots();
        var scopeEls = [];
        if (roots.length) {
          for (var r = 0; r < roots.length; r++) {
            scopeEls = scopeEls.concat(Array.prototype.slice.call(roots[r].querySelectorAll('*')));
          }
        } else {
          scopeEls = Array.prototype.slice.call(
            document.querySelectorAll('[role="menuitem"],[role="option"],[role="button"]')
          );
        }
        var labels = [];
        var cand = [];
        for (var i2 = 0; i2 < scopeEls.length; i2++) {
          var e2 = scopeEls[i2];
          var b2 = e2.getBoundingClientRect();
          if (!b2.width || !b2.height) continue;
          var t2 = (e2.innerText || '').replace(/\s+/g, ' ').trim();
          if (!t2 || t2.length > 24) continue;
          if (labels.indexOf(t2) < 0) labels.push(t2);
          cand.push({ el: e2, n: nnorm(t2) });
        }
        var hit = null;
        for (var a = 0; a < aliases.length && !hit; a++) {
          for (var k = 0; k < cand.length; k++) { if (cand[k].n === aliases[a]) { hit = cand[k].el; break; } }
        }
        if (!hit) {
          for (var a2 = 0; a2 < aliases.length && !hit; a2++) {
            for (var k2 = 0; k2 < cand.length; k2++) { if (cand[k2].n.indexOf(aliases[a2]) >= 0) { hit = cand[k2].el; break; } }
          }
        }
        if (hit) {
          clearInterval(timer);
          var target2 = hit.closest('[role="menuitem"],[role="option"],[role="button"],button') || hit;
          try { target2.click(); } catch (e3) { try { hit.click(); } catch (e4) {} }
          window.__nliteLastTurnResult = 'slash-ok:' + (hit.innerText || '').trim();
        } else if (tries >= 12) {
          clearInterval(timer);
          try { document.execCommand('delete'); } catch (e5) {}
          window.__nliteLastTurnResult = 'slash-miss:' + labels.slice(0, 40).join('|');
        }
      }, 120);
      return 'SLASH_FIRED';
    } catch (e) { return 'SLASH_ERR:' + e; }
  };
  window.__nliteTurnInto = function(key) {
    window.__nliteLastTurnResult = 'pending';
    var aliases = (TURN_ALIASES[key] || [key]).map(nnorm);
    var tries = 0;
    var timer = null;
    function startPick() {
    timer = setInterval(function() {
      tries++;
      var roots = visibleMenuRoots();
      var scopeEls = [];
      if (roots.length) {
        for (var r = 0; r < roots.length; r++) {
          scopeEls = scopeEls.concat(Array.prototype.slice.call(roots[r].querySelectorAll('*')));
        }
      } else {
        scopeEls = Array.prototype.slice.call(
          document.querySelectorAll('[role="menuitem"],[role="option"],[role="button"]')
        );
      }
      var labels = [];
      var cand = [];
      for (var i = 0; i < scopeEls.length; i++) {
        var el = scopeEls[i];
        var b = el.getBoundingClientRect();
        if (!b.width || !b.height) continue;
        var t = (el.innerText || '').replace(/\s+/g, ' ').trim();
        if (!t || t.length > 24) continue;
        var childSame = false;
        for (var c = 0; c < el.children.length; c++) {
          if (((el.children[c].innerText || '').replace(/\s+/g, ' ').trim()) === t) {
            childSame = true;
            break;
          }
        }
        if (childSame) continue;
        if (labels.indexOf(t) < 0) labels.push(t);
        cand.push({ el: el, n: nnorm(t) });
      }
      var hit = null;
      // 先精确匹配，避免「标题 1」误命中「折叠标题 1」这类包含关系。
      for (var a = 0; a < aliases.length && !hit; a++) {
        for (var k = 0; k < cand.length; k++) {
          if (cand[k].n === aliases[a]) { hit = cand[k].el; break; }
        }
      }
      if (!hit) {
        for (var a2 = 0; a2 < aliases.length && !hit; a2++) {
          for (var k2 = 0; k2 < cand.length; k2++) {
            if (cand[k2].n.indexOf(aliases[a2]) >= 0) { hit = cand[k2].el; break; }
          }
        }
      }
      if (hit) {
        clearInterval(timer);
        var target = hit.closest('[role="menuitem"],[role="option"],[role="button"],button') || hit;
        try { target.click(); } catch (e) { try { hit.click(); } catch (e2) {} }
        window.__nliteLastTurnResult = 'clicked:' + (hit.innerText || '').trim();
      } else if (tries >= 12) {
        clearInterval(timer);
        window.__nliteLastTurnResult = 'miss:' + labels.slice(0, 40).join('|');
      }
    }, 120);
    }
    // 键盘刚恢复时 Notion 动作栏可能还没渲染，重试点击「转换」直到出现（最多约 6s）。
    var openAttempts = 0;
    (function tryOpen() {
      var opened = (window.__nliteClickAction ? window.__nliteClickAction('turninto') : 'NOBAR');
      if (String(opened).indexOf('OK') === 0) { startPick(); return; }
      openAttempts++;
      if (openAttempts >= 40) {
        // 动作栏没出现：此处不再回退斜杠菜单（移动网页无斜杠菜单，且会污染正文）。
        window.__nliteLastTurnResult = 'open-fail:' + opened;
        return;
      }
      setTimeout(tryOpen, 150);
    })();
    return 'FIRED';
  };
  return 'READY';
})();
"""

        private const val HIDE_NOTION_FLOATERS_SCRIPT = """
(() => {
  const styleId = 'notion-floaters-hide-style';
  let style = document.getElementById(styleId);
  if (!style) {
    style = document.createElement('style');
    style.id = styleId;
    document.head.appendChild(style);
  }
  style.textContent = [
    '.notion-assistant-corner-origin-container,',
    '.notion-ai-button,',
    'img[alt="Notion AI face"],',
    '.notion-help-button,',
    '.notion-upgrade-button,',
    '.notion-default-ai-container,',
    '.notion-template-button,',
    '.notion-ai-card,',
    '.notion-ai-banner {',
    '  display: none !important;',
    '  visibility: hidden !important;',
    '}',
    '.notion-topbar {',
    '  padding: 0 4px !important;',
    '  min-height: 36px !important;',
    '}',
    '.notion-page-content {',
    '  max-width: 100% !important;',
    '  padding-left: 8px !important;',
    '  padding-right: 8px !important;',
    '}',
    '.notion-page-view-title-row {',
    '  padding-left: 8px !important;',
    '  padding-right: 8px !important;',
    '}'
  ].join('\n');
})();
"""

        private const val INSTALL_OUTLINE_SCRIPT = """
(() => {
  const PANEL_ID = 'notion-native-outline';
  const BUTTON_ID = 'notion-outline-toggle';

  // 重复注入护栏：SPA 二次导航后 onPageFinished 会再次触发本脚本。
  // 注册表（已收集标题/扫掠进度）必须保留——整段重置会让遮罩下辛苦
  // 收齐的大纲清零，用户点开大纲又得重新扫掠一遍（可见跳动）。
  // 只需补装可能随 DOM 重建丢失的按钮并重挂观察器，旧闭包仍持有旧状态。
  if (window.__nliteOutlineState) {
    const btn = document.getElementById(BUTTON_ID);
    if (!btn && document.body) {
      const button = document.createElement('button');
      button.id = BUTTON_ID;
      button.type = 'button';
      button.textContent = '大纲';
      button.style.cssText = 'position:fixed;right:16px;bottom:20px;width:72px;height:40px;border:1px solid #d1d5db;border-radius:10px;background:#fff;color:#111827;font-size:13px;font-family:sans-serif;box-shadow:0 2px 8px rgba(0,0,0,.16);z-index:2147483647;display:none';
      button.addEventListener('click', event => {
        event.stopPropagation();
        if (window.__notionToggleOutline) window.__notionToggleOutline();
      });
      document.body.appendChild(button);
    }
    if (window.__notionOutlineObserver && document.body) {
      window.__notionOutlineObserver.disconnect();
      window.__notionOutlineObserver.observe(document.body, {childList: true, subtree: true});
    }
    return;
  }

  const EDGE = 12;
  const BUTTON_H = 40;

  const normText = s => (s || '').replace(/\s+/g, ' ').trim();

  const headingNodes = () => {
    const root = document.querySelector('.notion-page-content');
    if (!root) return [];
    return Array.from(root.querySelectorAll('h1, h2, h3'))
    .filter(node => normText(node.innerText || node.textContent))
    .filter(node => !node.closest('.notion-page-view-title-row'));
  };

  // 大纲注册表：Notion SPA 对长页随滚动渐进加载区块，打开瞬间的 DOM 只含
  // 已加载部分；要把大纲收集齐全必须在页面里做一次滚动扫掠，强制加载全部区块。
  // entry: { key, level, text, docTop, occ }
  //   key = level SEP text SEP occ 的唯一键；occ = 同 (level, text) 中的出现序号
  //   docTop = 标题在滚动容器内容坐标系里的 top（与 jump 使用同一坐标系）
  const SEP = '\u0001';
  const state = { path: '', entries: [], byKey: {}, swept: false, sweeping: false, sweepToken: 0, jumpToken: 0, savedTop: null };
  window.__nliteOutlineState = state;

  // 探测滚动容器：优先 window/documentElement，其次滚动范围最大的内层容器。
  // 每次使用前重新解析，避免 SPA 重渲染后闭包持有 detached 节点。
  const getScroller = () => {
    const docH = document.documentElement ? document.documentElement.scrollHeight : 0;
    const winH = window.innerHeight || 0;
    if (docH - winH > 100) {
      return {
        windowMode: true,
        top: () => (window.scrollY || 0),
        setTop: y => window.scrollTo(0, y),
        height: () => Math.max(winH, 300),
        max: () => docH,
        docTopOf: node => Math.round(node.getBoundingClientRect().top + (window.scrollY || 0))
      };
    }
    let best = null, bestD = 0;
    const all = document.querySelectorAll('div, main, section');
    for (const el of all) {
      const d = el.scrollHeight - el.clientHeight;
      if (d > bestD && el.clientHeight > 200) { bestD = d; best = el; }
    }
    if (best) {
      return {
        windowMode: false,
        top: () => best.scrollTop,
        setTop: y => { best.scrollTop = y; },
        height: () => Math.max(best.clientHeight, 300),
        max: () => best.scrollHeight,
        docTopOf: node => {
          const r = node.getBoundingClientRect();
          const s = best.getBoundingClientRect();
          return Math.round(r.top - s.top + best.scrollTop);
        }
      };
    }
    return null;
  };

  const keyOf = (level, text, occ) => level + SEP + text + SEP + occ;

  // 把当前 DOM 里的标题合并进注册表：
  //  - 节点带 data-nlite-outline-key 标记且注册表仍认它 → 只刷新 docTop；
  //  - 否则按 (level, text) 组内位置对齐注册表前缀（docTop 刷新 + 补标记）；
  //  - 超出前缀的节点按序追加为新条目。
  const scanDom = () => {
    const sc = getScroller();
    if (!sc) return;
    const nodes = headingNodes();
    const groups = {};
    for (const node of nodes) {
      const text = normText(node.innerText || node.textContent);
      const level = Number(node.tagName.substring(1));
      const gk = level + SEP + text;
      if (!groups[gk]) groups[gk] = [];
      groups[gk].push(node);
    }
    for (const gk in groups) {
      const sepAt = gk.indexOf(SEP);
      const level = Number(gk.substring(0, sepAt));
      const text = gk.substring(sepAt + SEP.length);
      const list = groups[gk];
      const regEntries = [];
      for (const e of state.entries) { if (e.level === level && e.text === text) regEntries.push(e); }
      for (let i = 0; i < list.length; i++) {
        const node = list[i];
        const docTop = sc.docTopOf(node);
        const tag = node.dataset ? node.dataset.nliteOutlineKey : null;
        if (tag && state.byKey[tag]) {
          state.byKey[tag].docTop = docTop;
          continue;
        }
        if (i < regEntries.length) {
          const entry = regEntries[i];
          entry.docTop = docTop;
          if (node.dataset) node.dataset.nliteOutlineKey = entry.key;
        } else {
          const occ = regEntries.length;
          const key = keyOf(level, text, occ);
          const entry = { key: key, level: level, text: text, docTop: docTop, occ: occ };
          state.entries.push(entry);
          state.byKey[key] = entry;
          if (node.dataset) node.dataset.nliteOutlineKey = key;
          regEntries.push(entry);
        }
      }
    }
  };

  const tagMatches = (node, level, text) => {
    if (!node || node.nodeType !== 1) return false;
    const t = node.tagName;
    if (t !== 'H1' && t !== 'H2' && t !== 'H3') return false;
    if (Number(t.substring(1)) !== level) return false;
    if (normText(node.innerText || node.textContent) !== text) return false;
    return true;
  };

  const findOccurrence = (level, text, occ) => {
    const key = keyOf(level, text, occ);
    try {
      const tagged = document.querySelector('[data-nlite-outline-key="' + CSS.escape(key) + '"]');
      if (tagged && tagMatches(tagged, level, text)) return tagged;
    } catch (e) {}
    let n = 0;
    for (const node of headingNodes()) {
      const t = normText(node.innerText || node.textContent);
      const l = Number(node.tagName.substring(1));
      if (l === level && t === text) {
        if (n === occ) return node;
        n++;
      }
    }
    return null;
  };

  const cancelSweep = restore => {
    const chip = document.getElementById('notion-outline-sweep-chip');
    if (chip) chip.remove();
    if (state.sweepTouchListener) {
      document.removeEventListener('touchstart', state.sweepTouchListener);
      state.sweepTouchListener = null;
    }
    if (!state.sweeping) return;
    state.sweeping = false;
    state.sweepToken++;
    if (restore && state.savedTop != null) {
      const sc = getScroller();
      if (sc) sc.setTop(state.savedTop);
    }
  };

  const resetForPage = path => {
    // 路由切换取消进行中的扫掠时补发信号：原生遮罩可能正在等收集完成，
     // 不发信号会让新导航白等超时兜底（信号会被原生按页面归属校验过滤）
    if (state.sweeping) {
      cancelSweep(false);
      console.log('OUTLINE_SWEEP:done:' + location.pathname);
    }
    state.path = path;
    state.entries = [];
    state.byKey = {};
    state.swept = false;
  };

  let jumpTimer = null;
  const jumpToEntry = entry => {
    // 跳转优先于后台扫掠，避免两者滚动互相打架（不恢复扫掠前的位置）
    cancelSweep(false);
    if (jumpTimer) { clearTimeout(jumpTimer); jumpTimer = null; }
    const jt = ++state.jumpToken;
    const reveal = () => {
      const target = findOccurrence(entry.level, entry.text, entry.occ);
      if (!target) return false;
      try { target.scrollIntoView({ behavior: 'smooth', block: 'start' }); } catch (e) { try { target.scrollIntoView(); } catch (e2) {} }
      setTimeout(() => {
        if (state.jumpToken !== jt) return;
        try { target.scrollIntoView({ behavior: 'smooth', block: 'start' }); } catch (e) {}
      }, 600);
      return true;
    };
    if (reveal()) return;
    // 目标区块尚未加载：先按登记时的内容偏移量跳过去触发懒加载，再轮询等它渲染
    const go = () => {
      scanDom();
      if (entry.docTop && isFinite(entry.docTop)) {
        const sc = getScroller();
        if (sc) sc.setTop(Math.max(0, entry.docTop - 80));
        else window.scrollTo(0, Math.max(0, entry.docTop - 80));
      }
    };
    go();
    let waited = 0;
    const poll = () => {
      if (state.jumpToken !== jt) return;
      waited += 150;
      if (reveal()) return;
      if (waited < 3000) { jumpTimer = setTimeout(poll, 150); return; }
      go();
    };
    jumpTimer = setTimeout(poll, 150);
  };

  const ensureSweepChip = () => {
    let chip = document.getElementById('notion-outline-sweep-chip');
    if (!chip) {
      chip = document.createElement('div');
      chip.id = 'notion-outline-sweep-chip';
      chip.style.cssText = 'position:fixed;top:14px;right:16px;z-index:2147483647;background:rgba(17,24,39,.85);color:#fff;font-size:12px;font-family:sans-serif;padding:6px 12px;border-radius:999px;pointer-events:none';
      chip.textContent = '正在收集大纲…';
      if (document.body) document.body.appendChild(chip);
    }
    return chip;
  };

  // 滚动扫掠：大步幅（3 视口/步）快速滚到底部逼 SPA 加载全部区块，沿途
  // scanDom 增量登记；高度与 scrollTop 连续两轮不动视为到底，结束后瞬间
  // 恢复原滚动位置。步幅小跳变多（用户感知"页面一直跳"），步幅大则整个
  // 收集在 2~3s 内完成，只闪几下。
  const sweep = onProgress => {
    if (state.swept || state.sweeping) return;
    const sc0 = getScroller();
    if (!sc0) { state.swept = true; return; }
    state.sweeping = true;
    ensureSweepChip();
    const token = ++state.sweepToken;
    state.savedTop = sc0.top();
    const startedAt = Date.now();
    let stable = 0;
    let steps = 0;
    const finish = restore => {
      if (token !== state.sweepToken) return;
      cancelSweep(restore);
      state.swept = true;
      scanDom();
      if (onProgress) onProgress(state.entries.length, true);
    };
    // 用户触摸页面（面板/按钮以外）即终止扫掠并交还控制权（不恢复位置）
    state.sweepTouchListener = ev => {
      const t = ev.target;
      if (t && t.closest && (t.closest('#' + PANEL_ID) || t.closest('#' + BUTTON_ID))) return;
      cancelSweep(false);
    };
    document.addEventListener('touchstart', state.sweepTouchListener, { passive: true });
    const step = () => {
      if (token !== state.sweepToken) return;
      scanDom();
      if (onProgress) onProgress(state.entries.length, false);
      if (steps >= 60 || Date.now() - startedAt > 15000) { finish(true); return; }
      const sc = getScroller();
      if (!sc) { finish(false); return; }
      const prevTop = sc.top();
      const prevH = sc.max();
      sc.setTop(prevTop + sc.height() * 3);
      setTimeout(() => {
        if (token !== state.sweepToken) return;
        steps++;
        if (sc.top() <= prevTop + 4 && sc.max() <= prevH + 4) stable++; else stable = 0;
        if (stable >= 2) finish(true); else setTimeout(step, 220);
      }, 130);
    };
    step();
  };

  const closeOutline = () => {
    cancelSweep(true);
    const panel = document.getElementById(PANEL_ID);
    if (panel) panel.remove();
    document.removeEventListener('click', onDocumentClick, true);
  };

  const onDocumentClick = event => {
    const panel = document.getElementById(PANEL_ID);
    if (!panel) return;
    const target = event.target;
    if (target && panel.contains(target)) return;
    if (target && target.closest && target.closest('#' + BUTTON_ID)) return;
    closeOutline();
  };

  // sweep 期间只增量追加条目 + 刷新状态行，避免每 350ms 全量重建导致列表跳顶
  const updatePanelProgress = (count, done) => {
    const panel = document.getElementById(PANEL_ID);
    if (!panel) return;
    const list = panel.querySelector('[data-outline-list]');
    const status = panel.querySelector('[data-outline-status]');
    if (!list) return;
    for (let i = list.childElementCount; i < state.entries.length; i++) {
      const entry = state.entries[i];
      const item = document.createElement('button');
      item.type = 'button';
      item.textContent = entry.text;
      item.style.cssText = 'display:block;width:100%;border:0;background:transparent;text-align:left;padding:10px 10px 10px ' + (10 + (entry.level - 1) * 20) + 'px;font-size:15px;color:#111827';
      item.addEventListener('click', () => {
        closeOutline();
        jumpToEntry(entry);
      });
      list.appendChild(item);
    }
    if (status) {
      if (state.sweeping) {
        status.textContent = '正在收集全部标题… 已发现 ' + state.entries.length + ' 条';
        status.style.display = 'block';
      } else if (!state.swept) {
        status.textContent = '大纲未收集完整，重新打开可继续收集';
        status.style.display = 'block';
      } else {
        status.style.display = 'none';
      }
    }
  };

  const renderPanel = () => {
    const panel = document.getElementById(PANEL_ID);
    if (!panel) return;
    const list = panel.querySelector('[data-outline-list]');
    if (!list) return;
    list.textContent = '';
    state.entries.forEach(entry => {
      const item = document.createElement('button');
      item.type = 'button';
      item.textContent = entry.text;
      item.style.cssText = 'display:block;width:100%;border:0;background:transparent;text-align:left;padding:10px 10px 10px ' + (10 + (entry.level - 1) * 20) + 'px;font-size:15px;color:#111827';
      item.addEventListener('click', () => {
        closeOutline();
        jumpToEntry(entry);
      });
      list.appendChild(item);
    });
    updatePanelProgress(state.entries.length, false);
  };

  const openOutline = () => {
    scanDom();
    if (!state.entries.length && !headingNodes().length && state.swept) return;
    closeOutline();
    const panel = document.createElement('div');
    panel.id = PANEL_ID;
    panel.style.cssText = 'position:fixed;left:' + EDGE + 'px;right:' + EDGE + 'px;bottom:' + (EDGE * 2 + BUTTON_H) + 'px;max-height:60vh;overflow:hidden;z-index:2147483646;background:#fff;color:#111827;border-radius:16px;box-shadow:0 8px 32px rgba(0,0,0,.28);padding:12px;font-family:sans-serif;display:flex;flex-direction:column';

    const title = document.createElement('div');
    title.textContent = '页面大纲';
    title.style.cssText = 'font-size:18px;font-weight:700;padding:8px 10px 12px';
    panel.appendChild(title);

    const items = document.createElement('div');
    items.setAttribute('data-outline-items', '1');
    items.style.cssText = 'overflow-y:auto;min-height:0;flex:1';
    panel.appendChild(items);

    const status = document.createElement('div');
    status.setAttribute('data-outline-status', '1');
    status.style.cssText = 'display:none;font-size:13px;color:#6b7280;padding:8px 10px 4px';
    panel.appendChild(status);

    // 面板内容挂在可滚动子容器上，避免整个面板参与滚动测量
    const listHost = document.createElement('div');
    listHost.setAttribute('data-outline-list', '1');
    items.appendChild(listHost);

    if (!document.body) return;
    document.body.appendChild(panel);
    renderPanel();
    setTimeout(() => document.addEventListener('click', onDocumentClick, true), 0);
    sweep(updatePanelProgress);
  };

  const toggleOutline = () => {
    if (document.getElementById(PANEL_ID)) {
      closeOutline();
    } else {
      openOutline();
    }
  };

  const ensureButton = () => {
    let button = document.getElementById(BUTTON_ID);
    if (button) return button;
    button = document.createElement('button');
    button.id = BUTTON_ID;
    button.type = 'button';
    button.textContent = '大纲';
    button.style.cssText = 'position:fixed;right:16px;bottom:20px;width:72px;height:' + BUTTON_H + 'px;border:1px solid #d1d5db;border-radius:10px;background:#fff;color:#111827;font-size:13px;font-family:sans-serif;box-shadow:0 2px 8px rgba(0,0,0,.16);z-index:2147483647;display:none';
    button.addEventListener('click', event => {
      event.stopPropagation();
      toggleOutline();
    });
    if (document.body) document.body.appendChild(button);
    return button;
  };

  const syncButton = () => {
    const button = ensureButton();
    if (!button) return;
    const visible = headingNodes().length > 0 || state.entries.length > 0;
    button.style.display = visible ? 'block' : 'none';
    // 无标题时收掉残留面板；但扫掠进行中绝不能 cancelSweep——
    // SPA 壳阶段（内容未填充）headingNodes 为空会走到这里，若在此
    // 取消扫掠，原生遮罩等不到 done 信号只能走超时兜底，收集等于白做
    if (!visible && !state.sweeping && !state.entries.length) closeOutline();
  };

  let lastSignature = '';
  let lastPath = '';
  let scheduled = false;
  const updateVisibility = () => {
    scheduled = false;
    if (!document.body) return;
    const path = location.pathname;
    const signature = path + ':' + headingNodes().length;
    if (signature !== lastSignature) {
      const pageChanged = lastPath !== '' && lastPath !== path;
      lastSignature = signature;
      lastPath = path;
      if (pageChanged) {
        closeOutline();
        resetForPage(path);
      }
    }
    syncButton();
  };
  const scheduleUpdate = () => {
    if (scheduled) return;
    scheduled = true;
    setTimeout(updateVisibility, 300);
  };

  window.__notionToggleOutline = toggleOutline;
  window.__notionCloseOutline = closeOutline;
  // 预载入口：渲染探针确认内容稳定后由原生在遮罩下调用，收集完成经
  // console 回传 OUTLINE_SWEEP:done 信号（附带 pathname 供原生校验页面
  // 归属），原生收到后才撤遮罩——用户全程看不到扫掠滚动。
  // done 信号必须保证发出（含 sweep 早退/异常路径），否则原生只能等
  // 超时兜底，遮罩无谓多挂几秒。
  window.__nlitePreloadSweep = () => {
    let signaled = false;
    const signal = () => {
      if (signaled) return;
      signaled = true;
      console.log('OUTLINE_SWEEP:done:' + location.pathname);
    };
    try {
      if (state.swept) { signal(); return; }
      sweep((count, done) => { if (done) signal(); });
      // sweep 早退（无滚动容器/已在扫掠）时不会有 done 回调，直接放行
      if (!state.sweeping) signal();
    } catch (e) {
      signal();
    }
  };

  resetForPage(location.pathname);
  ensureButton();
  updateVisibility();
  if (window.__notionOutlineObserver) window.__notionOutlineObserver.disconnect();
  window.__notionOutlineObserver = new MutationObserver(scheduleUpdate);
  if (document.body) {
    window.__notionOutlineObserver.observe(document.body, {childList:true, subtree:true});
  }
})();
"""

        private const val ELEMENT_INSPECTOR_SCRIPT = """
(() => {
  if (window.__notionElementInspectorCleanup) {
    window.__notionElementInspectorCleanup();
  }

  const isElement = value => value && value.nodeType === 1;
  const describe = (element, includeHtml = true) => {
    if (!isElement(element)) return null;
    const attributes = {};
    for (const attribute of Array.from(element.attributes || [])) {
      attributes[attribute.name] = attribute.value;
    }
    const rect = element.getBoundingClientRect();
    const style = window.getComputedStyle(element);
    return {
      tag: element.tagName.toLowerCase(),
      id: element.id || '',
      className: typeof element.className === 'string'
        ? element.className
        : String(element.className || ''),
      role: element.getAttribute('role') || '',
      ariaLabel: element.getAttribute('aria-label') || '',
      title: element.getAttribute('title') || '',
      text: (element.innerText || element.textContent || '')
        .replace(/\s+/g, ' ')
        .trim()
        .substring(0, 1000),
      attributes,
      position: style.position,
      display: style.display,
      rect: {
        left: Math.round(rect.left),
        top: Math.round(rect.top),
        width: Math.round(rect.width),
        height: Math.round(rect.height)
      },
      outerHTML: includeHtml
        ? (element.outerHTML || '').substring(0, 12000)
        : ''
    };
  };
  const findInteractive = element => {
    let current = isElement(element) ? element : null;
    for (let depth = 0; current && depth < 10; depth++) {
      if (current.matches(
        'button, a, [role="button"], [aria-label], [data-testid], [title]'
      )) {
        return current;
      }
      current = current.parentElement;
    }
    return isElement(element) ? element : document.body;
  };
  const ancestorDescriptions = element => {
    const result = [];
    let current = element;
    for (let depth = 0; current && depth < 8; depth++) {
      result.push(describe(current, false));
      current = current.parentElement;
    }
    return result;
  };
  const handler = event => {
    const eventTarget = isElement(event.target)
      ? event.target
      : event.target?.parentElement;
    const interactiveTarget = findInteractive(eventTarget);
    event.preventDefault();
    event.stopPropagation();
    event.stopImmediatePropagation();
    const payload = {
      eventTarget: describe(eventTarget),
      interactiveTarget: describe(interactiveTarget),
      ancestors: ancestorDescriptions(interactiveTarget),
      url: window.location.href
    };
    if (window.NotionElementInspector) {
      window.NotionElementInspector.postMessage(JSON.stringify(payload, null, 2));
    }
    window.__notionElementInspectorCleanup();
  };
  window.__notionElementInspectorCleanup = () => {
    document.removeEventListener('click', handler, true);
    window.__notionElementInspectorCleanup = null;
  };
 document.addEventListener('click', handler, true);
})();
"""
        private const val HIGHLIGHT_STYLE_SCRIPT = """
(function() {
  if (document.getElementById('notion-search-highlight-style')) return;
  var style = document.createElement('style');
  style.id = 'notion-search-highlight-style';
  style.textContent = [
    '@keyframes notion-highlight-pulse {',
    '  0% { background-color: rgba(255, 213, 79, 0.8); }',
    '  30% { background-color: rgba(255, 213, 79, 0.45); }',
    '  100% { background-color: transparent; }',
    '}',
    '.notion-search-highlight-pulse {',
    '  animation: notion-highlight-pulse 3s ease-out forwards;',
    '  border-radius: 4px;',
    '}',
    '.notion-search-overlay {',
    '  position: fixed;',
    '  background: rgba(255, 213, 79, 0.5);',
    '  border: 2px solid rgba(255, 193, 7, 0.8);',
    '  border-radius: 3px;',
    '  pointer-events: none;',
    '  z-index: 99999;',
    '  transition: opacity 0.4s ease-out;',
    '}'
  ].join('\n');
  document.head.appendChild(style);
})();
"""

        private const val INSTALL_IN_PAGE_SEARCH_SCRIPT = """
(function() {
  var existing = document.getElementById('notion-in-page-search-panel');
  if (existing) { existing.remove(); return; }

  var panel = document.createElement('div');
  panel.id = 'notion-in-page-search-panel';
  panel.style.cssText = 'position:fixed;left:0;right:0;bottom:0;max-height:60vh;z-index:2147483647;background:#fff;color:#111827;border-radius:16px 16px 0 0;box-shadow:0 -4px 24px rgba(0,0,0,.18);display:flex;flex-direction:column;font-family:sans-serif;';

  var header = document.createElement('div');
  header.style.cssText = 'padding:12px 16px;border-bottom:1px solid #e5e7eb;display:flex;align-items:center;gap:8px;';

  var input = document.createElement('input');
  input.type = 'text';
  input.placeholder = '在当前页面搜索';
  input.style.cssText = 'flex:1;border:1px solid #d1d5db;border-radius:8px;padding:8px 12px;font-size:15px;outline:none;';

  var closeBtn = document.createElement('button');
  closeBtn.textContent = 'X';
  closeBtn.style.cssText = 'border:0;background:transparent;font-size:18px;color:#6b7280;padding:4px 8px;cursor:pointer;';
  closeBtn.onclick = function() { panel.remove(); };

  header.appendChild(input);
  header.appendChild(closeBtn);
  panel.appendChild(header);

  var resultsList = document.createElement('div');
  resultsList.style.cssText = 'flex:1;overflow:auto;padding:4px 0;max-height:40vh;';
  panel.appendChild(resultsList);

  var countLabel = document.createElement('div');
  countLabel.style.cssText = 'padding:8px 16px;border-top:1px solid #e5e7eb;font-size:13px;color:#6b7280;';
  panel.appendChild(countLabel);

  document.body.appendChild(panel);
  input.focus();

  var ranges = [];

  function clearResults() {
    ranges = [];
    resultsList.innerHTML = '';
    countLabel.textContent = '';
  }

  function performSearch(query) {
    clearResults();
    if (!query || query.length < 1) return;
    var lowerQuery = query.toLowerCase();
    var maxResults = 100;

    var searchRoot = document.querySelector('.notion-page-content') || document.body;
    var walker = document.createTreeWalker(searchRoot, NodeFilter.SHOW_TEXT, {
      acceptNode: function(node) {
        var parent = node.parentElement;
        if (!parent) return NodeFilter.FILTER_REJECT;
        var tag = parent.tagName;
        if (tag === 'SCRIPT' || tag === 'STYLE') return NodeFilter.FILTER_REJECT;
        var text = node.textContent;
        if (!text || text.trim().length < 1) return NodeFilter.FILTER_REJECT;
        if (text.toLowerCase().indexOf(lowerQuery) < 0) return NodeFilter.FILTER_REJECT;
        return NodeFilter.FILTER_ACCEPT;
      }
    });

    var lastContext = '';
    while (walker.nextNode() && ranges.length < maxResults) {
      var text = walker.currentNode.textContent;
      var lowerText = text.toLowerCase();
      var pos = 0;
      while ((pos = lowerText.indexOf(lowerQuery, pos)) >= 0) {
        if (ranges.length >= maxResults) break;
        var contextStart = Math.max(0, pos - 40);
        var contextEnd = Math.min(text.length, pos + query.length + 40);
        var prefix = contextStart > 0 ? '\u2026' : '';
        var suffix = contextEnd < text.length ? '\u2026' : '';
        var context = prefix + text.substring(contextStart, contextEnd) + suffix;

        if (context === lastContext) { pos += query.length; continue; }
        lastContext = context;

        var range = document.createRange();
        range.setStart(walker.currentNode, pos);
        range.setEnd(walker.currentNode, pos + query.length);
        ranges.push(range);

        var item = document.createElement('div');
        item.style.cssText = 'padding:10px 16px;cursor:pointer;border-bottom:1px solid #f3f4f6;font-size:14px;line-height:1.4;word-break:break-all;';
        item.textContent = context;
        item.onmouseover = function() { this.style.backgroundColor = '#f9fafb'; };
        item.onmouseout = function() { this.style.backgroundColor = ''; };

    let rangeIndex = ranges.length - 1;
    item.onclick = function() { scrollToMatch(rangeIndex); };

        resultsList.appendChild(item);
        pos += query.length;
      }
    }
    countLabel.textContent = ranges.length + ' 个结果';
  }

  function scrollToMatch(index) {
    var range = ranges[index];
    if (!range) return;
    var el = range.startContainer;
    if (el.nodeType === Node.TEXT_NODE) {
      el = el.parentElement;
    }
    if (el) {
      el.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }

    var overlays = document.querySelectorAll('.notion-search-overlay');
    for (var i = 0; i < overlays.length; i++) { overlays[i].remove(); }

    setTimeout(function() {
      var newRect = range.getBoundingClientRect();
      var overlay = document.createElement('div');
      overlay.className = 'notion-search-overlay';
      overlay.style.cssText =
        'position:fixed;' +
        'left:' + newRect.left + 'px;' +
        'top:' + newRect.top + 'px;' +
        'width:' + newRect.width + 'px;' +
        'height:' + Math.max(newRect.height, 4) + 'px;' +
        'background:rgba(255,213,79,0.5);' +
        'border:2px solid rgba(255,193,7,0.8);' +
        'border-radius:3px;' +
        'pointer-events:none;' +
        'z-index:99999;' +
        'transition:opacity 0.4s ease-out;';
      document.body.appendChild(overlay);
      setTimeout(function() {
        overlay.style.opacity = '0';
        setTimeout(function() { overlay.remove(); }, 500);
      }, 2000);
    }, 400);
  }

  var debounceTimer;
  input.oninput = function() {
    clearTimeout(debounceTimer);
    debounceTimer = setTimeout(function() {
      performSearch(input.value);
    }, 400);
  };

  input.onkeydown = function(e) {
    if (e.key === 'Enter') {
      clearTimeout(debounceTimer);
      performSearch(input.value);
    }
    if (e.key === 'Escape') {
      panel.remove();
    }
  };
})();
"""

        /**
         * 页面加载性能瀑布采集（增强版）。
         *
         * 在 `onPageFinished` 后按 **5s / 15s / 30s** 多次采样 Performance Resource Timing，
         * 汇总每个域名的请求数 / 总字节 / 总耗时，并把最慢的 10 个资源打印到 console，
         * 由 onConsoleMessage 识别 `NOTION_PERF:` 前缀后写入原生日志。
         *
         * 相比旧版（只采 5s 一次）新增：
         * - `phase`：采样阶段（t5s / t15s / t30s），用于区分「首屏」与「懒加载补齐」；
         * - `pending`：已插入 DOM 但尚未完成的 script/stylesheet 数（不含懒加载 img）——
         *   `getEntriesByType('resource')` **不含在飞请求**，此字段用于判断是否仍在加载，
         *   也为「预热释放判据」的假静默问题取证；
         * - `sync`：`syncRecordValue`（Notion 协同数据拉取）的条目数与耗时 P50/P95；
         * - `blocks`：`[data-block-id]` 数量，近似「已渲染 block 数」。
         *
         * 同一 URL 的重复回调（onPageFinished 会多次触发）直接跳过，避免 t5s/t15s/t30s 被反复顺延；
         * 仅在导航到新 URL 时清掉上一组未触发的定时器再重排。
         * 零副作用：只读 performance API / DOM，不修改页面。
         */
        private const val PERF_COLLECT_SCRIPT = """
(() => {
  // onPageFinished 对同一 URL 会重复回调（SPA 尤其频繁）。只有导航到新 URL 才重排采样，
  // 否则 t5s/t15s/t30s 会被反复顺延，导致永远采不到 t30s。
  const navKey = location.href;
  if (window.__notionPerfNavKey === navKey) return;
  window.__notionPerfNavKey = navKey;
  try {
    if (window.__notionPerfTimers) {
      window.__notionPerfTimers.forEach(clearTimeout);
    }
  } catch (e) {}
  window.__notionPerfTimers = [];

  // 每导航一份状态：记录峰值（Notion 页内路由会重置 performance 资源缓冲，瞬时值会变小，
  // 峰值才是本页真实成本）和首次 loadComplete 时间。
  window.__notionPerfState = { navKey: navKey, rcPeak: 0, kbPeak: 0, loadFirst: 0, start: Date.now() };

  // 页面不可见时清掉未触发的采样，避免后台空跑。
  try {
    document.addEventListener('visibilitychange', function () {
      if (document.hidden && window.__notionPerfTimers) {
        window.__notionPerfTimers.forEach(clearTimeout);
        window.__notionPerfTimers = [];
      }
    });
  } catch (e) {}

  const emit = (payload) => {
    try { console.log('NOTION_PERF:' + JSON.stringify(payload)); } catch (e) {}
  };

  const percentile = (sortedAsc, p) => {
    if (!sortedAsc.length) return 0;
    const idx = Math.min(
      sortedAsc.length - 1,
      Math.max(0, Math.ceil((p / 100) * sortedAsc.length) - 1)
    );
    return Math.round(sortedAsc[idx]);
  };

  const run = (phase) => {
    try {
      const entries = performance.getEntriesByType('resource') || [];
      const nav = performance.getEntriesByType('navigation')[0] || {};

      const byDomain = {};
      let totalBytes = 0;
      let totalDuration = 0;

      entries.forEach((e) => {
        let host = '';
        try { host = new URL(e.name).hostname; } catch (err) { return; }
        if (!byDomain[host]) {
          byDomain[host] = { count: 0, bytes: 0, duration: 0 };
        }
        const size = e.transferSize || e.encodedBodySize || 0;
        byDomain[host].count += 1;
        byDomain[host].bytes += size;
        byDomain[host].duration += e.duration || 0;
        totalBytes += size;
        totalDuration += e.duration || 0;
      });

      const domainList = Object.keys(byDomain)
        .map((host) => ({ host, ...byDomain[host] }))
        .sort((a, b) => b.bytes - a.bytes)
        .slice(0, 15);

      const slowest = entries
        .filter((e) => e.duration > 0)
        .sort((a, b) => b.duration - a.duration)
        .slice(0, 10)
        .map((e) => {
          let host = '';
          try { host = new URL(e.name).hostname; } catch (err) { host = '?'; }
          const short = e.name.split('?')[0].split('/').pop() || e.name;
          return {
            host: host,
            file: short.slice(0, 60),
            ms: Math.round(e.duration),
            kb: Math.round((e.transferSize || e.encodedBodySize || 0) / 1024)
          };
        });

      // 在飞请求：resource timing 只含已完成项，这里用 DOM 元素近似「还没加载完」。
      // 只统计会阻塞 SPA 的 script/stylesheet —— img 多为懒加载，未进视口会长期
      // !complete 造成误报；口径与预热释放判据保持一致。
      let pending = 0;
      try {
        document.querySelectorAll('script[src], link[rel="stylesheet"][href]')
          .forEach((el) => {
            const src = el.src || el.href || '';
            if (src && performance.getEntriesByName(src).length === 0) pending += 1;
          });
      } catch (e) {}

      // Notion 协同数据拉取（syncRecordValue）分布
      let syncCount = 0;
      const syncDurations = [];
      entries.forEach((e) => {
        if (e.name && e.name.indexOf('syncRecordValue') >= 0) {
          syncCount += 1;
          if (e.duration > 0) syncDurations.push(e.duration);
        }
      });
      syncDurations.sort((a, b) => a - b);

      // 已渲染 block 近似值
      let blocks = 0;
      try { blocks = document.querySelectorAll('[data-block-id]').length; } catch (e) {}

      // 峰值统计（跨采样累积；应对 SPA 路由重置 resource buffer）
      const loadCompleteMs = Math.round(nav.loadEventEnd || 0);
      const kbNow = Math.round(totalBytes / 1024);
      const st = window.__notionPerfState ||
        (window.__notionPerfState = { rcPeak: 0, kbPeak: 0, loadFirst: 0, start: Date.now() });
      if (entries.length > st.rcPeak) st.rcPeak = entries.length;
      if (kbNow > st.kbPeak) st.kbPeak = kbNow;
      if (!st.loadFirst && loadCompleteMs > 0) st.loadFirst = loadCompleteMs;

      emit({
        phase: phase,
        url: (location.href || '').slice(0, 200),
        pageId: ((location.href || '').match(/([0-9a-f]{32})/) || [])[1] || '',
        elMs: Math.round(performance.now()),
        nav: {
          domContentLoaded: Math.round(nav.domContentLoadedEventEnd || 0),
          loadComplete: loadCompleteMs,
          ttfb: Math.round(nav.responseStart || 0)
        },
        resourceCount: entries.length,
        rcPeak: st.rcPeak,
        kbPeak: st.kbPeak,
        loadFirstMs: st.loadFirst,
        pending: pending,
        totalKB: kbNow,
        totalMs: Math.round(totalDuration),
        sync: { count: syncCount, p50: percentile(syncDurations, 50), p95: percentile(syncDurations, 95) },
        blocks: blocks,
        domains: domainList.map((d) => ({
          host: d.host,
          n: d.count,
          kb: Math.round(d.bytes / 1024),
          ms: Math.round(d.duration)
        })),
        slowest: slowest
      });
    } catch (err) {
      emit({ phase: phase, error: String(err) });
    }
  };

  // 多次采样：懒加载 chunk 在 onPageFinished 之后才陆续进来，分阶段观察；
  // 延长到 120s 以覆盖慢链路下的 loadComplete（实测常见 >30s）。
  [5000, 15000, 30000, 60000, 90000, 120000].forEach((delay) => {
    window.__notionPerfTimers.push(
      setTimeout(() => run('t' + Math.round(delay / 1000) + 's'), delay)
    );
  });
})();
"""
    }
}
