package jp.rin.auratabpanel

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.res.ColorStateList
import android.net.http.SslError
import android.provider.MediaStore
import android.text.InputType
import android.view.KeyEvent
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.widget.ProgressBar
import android.content.ClipData
import android.Manifest
import android.content.Intent
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Message
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import androidx.core.widget.doOnTextChanged
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.content.Context
import android.view.DragEvent
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

class MainActivity : Activity() {

    private class BrowserTab(
        var def: TabDef, val webView: WebView, val header: LinearLayout,
        val icon: ImageView, val label: TextView, val close: TextView
    ) {
        // False until the tab is selected for the first time and its page is
        // actually loaded (lazy loading: unopened tabs cost no page memory).
        var loaded = false
        // True while this tab is paused by the per-site background policy.
        var bgPaused = false
        // Scheduled pause (grace period) while this tab is in the background.
        var pendingPause: Runnable? = null
        // True for popup (window.open) tabs: never stored in a preset, never undoable.
        var temporary = false
        // Page to open on first load instead of def.url, after the Activity was recreated.
        var restoreUrl: String? = null
        // Dragged in from another window and not part of this window's preset.
        var guest = false
        // Latest page address, kept here so it survives the WebView's renderer dying.
        var lastUrl: String? = null
        // Loading progress (100 = idle) and the failure shown over the page, if any.
        var progress = 100
        var error: String? = null
        var errorUrl: String? = null
    }

    // What this window was showing when the system destroyed its Activity.
    // urls holds (tabKey, last page URL or "") for every preset tab, in tab order.
    private class RestoreState(
        val presetName: String, val selectedKey: String?, val selectedIndex: Int,
        val urls: List<Pair<String, String>>,
        val guests: List<TabDef>, val movedOut: Set<String>
    )

    // The tab being dragged. All windows live in one process, so only a marker
    // travels in the ClipData: no address can leak to another app.
    private class TabDrag(val source: MainActivity, val tab: BrowserTab)

    // Local state carried through a site-row drag (settings preset list).
    private class DragSite(val preset: Preset, val def: TabDef)

    private lateinit var store: PresetStore
    private val downloader by lazy { FileDownloader(this) }
    private val sitePermissions by lazy { SitePermissions(this) }
    private lateinit var progressBar: ProgressBar
    private lateinit var errorView: LinearLayout
    private lateinit var errorText: TextView
    // Photo/video being captured for a page's file input.
    private var captureUri: Uri? = null
    // When each tab's page last took the renderer down, to stop reload loops.
    private val crashTimes = mutableMapOf<String, Long>()
    private lateinit var presets: MutableList<Preset>
    private var currentPreset: Preset? = null
    // True when this window was launched as a secondary window for a specific
    // preset. Secondary windows must not overwrite the shared lastPresetName,
    // or the windows would fight over the startup preset.
    private var isSecondaryWindow = false

    private val tabs = mutableListOf<BrowserTab>()
    private var selected: BrowserTab? = null

    private lateinit var tabStrip: LinearLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var settingsPanel: ScrollView
    private lateinit var presetList: LinearLayout
    private lateinit var swDesktopUa: Switch
    private lateinit var swDarkPages: Switch
    private lateinit var swNavBar: Switch
    private lateinit var navBar: LinearLayout
    private lateinit var btnNavBack: ImageButton
    private lateinit var btnNavForward: ImageButton
    private lateinit var btnNavReload: ImageButton
    private lateinit var btnNavHome: ImageButton
    private lateinit var btnNavShare: ImageButton
    private lateinit var navUrl: TextView
    private lateinit var btnPreset: Button
    private lateinit var btnNavFind: ImageButton
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView

    // File chooser (page <input type=file>) callback awaiting the picker result.
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private lateinit var defaultUa: String
    private var suppressUaCallback = false
    private var suppressDarkCallback = false
    private var suppressNavCallback = false
    private var suppressClockCallback = false
    private lateinit var swNavClock: Switch
    private lateinit var navClock: TextView
    private val clockHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val clockFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.JAPAN).apply {
        timeZone = java.util.TimeZone.getTimeZone("Asia/Tokyo")
    }
    private val clockTick = object : Runnable {
        override fun run() {
            navClock.text = clockFormat.format(java.util.Date())
            // Fire again just after the next minute boundary.
            val now = System.currentTimeMillis()
            clockHandler.postDelayed(this, 60_000L - (now % 60_000L) + 50L)
        }
    }

    private val faviconCache = mutableMapOf<String, Bitmap>()
    private val faviconLoading = mutableSetOf<String>()

    private val bgHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // Undo for the most recent tab close: a slim bar at the bottom of the
    // page area for a few seconds. Only the latest close can be undone.
    private var undoBar: LinearLayout? = null
    private var undoLabel: TextView? = null
    private var undoDef: TabDef? = null
    private var undoIndex: Int = 0
    private var undoWasSelected: Boolean = false
    private var undoHideRunnable: Runnable? = null

    // HTML5 fullscreen (e.g. YouTube) state: the page's custom view is overlaid
    // on the whole panel while fullscreen is active.
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val chromeClient = object : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            Log.i(TAG, "onShowCustomView")
            if (customView != null) {
                callback.onCustomViewHidden()
                return
            }
            customView = view
            customViewCallback = callback
            val content = findViewById<ViewGroup>(android.R.id.content)
            content.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            view.bringToFront()
        }

        override fun onHideCustomView() {
            Log.i(TAG, "onHideCustomView")
            exitFullscreen()
        }

        // ---- File attach ----
        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams
        ): Boolean {
            Log.i(TAG, "onShowFileChooser mode=${fileChooserParams.mode} accept=${fileChooserParams.acceptTypes.joinToString()}")
            // A new request supersedes the previous one; finish it so the page input does not hang.
            fileCallback?.onReceiveValue(null)
            fileCallback = filePathCallback
            discardCapture()
            if (wantsCapture(fileChooserParams)) {
                sitePermissions.withOs(listOf(Manifest.permission.CAMERA)) {
                    // Without the camera, fall back to picking an existing file.
                    if (fileCallback === filePathCallback && !startCapture(fileChooserParams)) {
                        startPicker(fileChooserParams)
                    }
                }
                return true
            }
            return startPicker(fileChooserParams)
        }

        private fun startPicker(fileChooserParams: FileChooserParams): Boolean {
            val filePathCallback = fileCallback ?: return false
            val intent = fileChooserIntent(fileChooserParams)
            return try {
                startActivityForResult(intent, REQ_FILE_CHOOSER)
                true
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "No activity for file chooser: ${e.message}")
                fileCallback = null
                filePathCallback.onReceiveValue(null)
                false
            } catch (e: Exception) {
                Log.w(TAG, "File chooser launch failed: ${e.message}")
                fileCallback = null
                filePathCallback.onReceiveValue(null)
                false
            }
        }

        // ---- Camera and microphone ----
        override fun onPermissionRequest(request: PermissionRequest) {
            Log.i(TAG, "onPermissionRequest origin=${request.origin} resources=${request.resources.joinToString()}")
            val wanted = request.resources.mapNotNull { res ->
                when (res) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Triple(res, "カメラ", Manifest.permission.CAMERA)
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Triple(res, "マイク", Manifest.permission.RECORD_AUDIO)
                    else -> null
                }
            }
            if (wanted.isEmpty()) {
                request.deny()
                return
            }
            sitePermissions.askSite(request.origin, wanted.map { it.second }) { allowed ->
                if (!allowed) {
                    runCatching { request.deny() }
                    return@askSite
                }
                sitePermissions.withOs(wanted.map { it.third }) {
                    val ok = wanted.filter { sitePermissions.granted(it.third) }.map { it.first }
                    // The page may have withdrawn the request while a dialog was up.
                    runCatching {
                        if (ok.isEmpty()) request.deny() else request.grant(ok.toTypedArray())
                    }
                }
            }
        }

        // ---- Location ----
        override fun onGeolocationPermissionsShowPrompt(
            origin: String, callback: GeolocationPermissions.Callback
        ) {
            sitePermissions.askSite(Uri.parse(origin), listOf("現在地")) { allowed ->
                if (!allowed) {
                    callback.invoke(origin, false, false)
                    return@askSite
                }
                val perms = listOf(
                    Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
                )
                sitePermissions.withOs(perms) {
                    callback.invoke(origin, perms.any { sitePermissions.granted(it) }, false)
                }
            }
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            val tab = tabs.firstOrNull { it.webView === view } ?: return
            tab.progress = newProgress
            if (tab === selected) updateOverlays()
        }

        // ---- Popup windows (temporary tab) ----
        override fun onCreateWindow(
            view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
        ): Boolean {
            Log.i(TAG, "onCreateWindow dialog=$isDialog gesture=$isUserGesture")
            val transport = resultMsg.obj as? WebView.WebViewTransport
            if (transport == null) {
                Log.w(TAG, "onCreateWindow: no WebViewTransport")
                return false
            }
            // createTab attaches settings/clients before the transport is handed over.
            val tab = createTab(TabDef("新しいウィンドウ", "about:blank", pauseBg = false), temporary = true)
            tab.loaded = true // the popup's content is supplied by the opener, not by def.url
            selectTab(tab)
            transport.webView = tab.webView
            resultMsg.sendToTarget()
            Log.i(TAG, "Popup opened as temporary tab (tabs=${tabs.size})")
            return true
        }

        override fun onCloseWindow(window: WebView) {
            val tab = tabs.firstOrNull { it.webView === window }
            Log.i(TAG, "onCloseWindow found=${tab != null}")
            if (tab == null) return
            // Do not destroy the WebView from inside its own callback.
            bgHandler.post { if (tabs.contains(tab)) closeTab(tab, showUndo = false) }
        }
    }

    // createIntent() does not cope with several accept types or with extensions
    // such as ".csv", which can leave the wanted files greyed out. Filter only
    // when every entry maps to a MIME type; otherwise show all files.
    private fun fileChooserIntent(params: WebChromeClient.FileChooserParams): Intent {
        val accepts = params.acceptTypes.flatMap { it.split(',') }
            .map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val mimes = accepts.map {
            if (it.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1))
            else it.takeIf { m -> m.contains('/') }
        }
        val types = if (mimes.any { it == null }) emptyList() else mimes.filterNotNull().distinct()
        Log.i(TAG, "File chooser types=${types.joinToString()}")
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (types.size == 1) types[0] else "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
    }

    // Photo pickers may return the selection only in clipData (even a single
    // item), which parseResult does not necessarily read. Check it first.
    private fun pickedUris(resultCode: Int, data: Intent?): Array<Uri>? {
        val clip = data?.clipData
        if (clip != null) {
            val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            if (uris.isNotEmpty()) return uris.toTypedArray()
        }
        return WebChromeClient.FileChooserParams.parseResult(resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE_CHOOSER) {
            val cb = fileCallback
            fileCallback = null
            val captured = captureUri
            captureUri = null
            val result = when {
                captured != null && resultCode == RESULT_OK -> arrayOf(captured)
                captured != null -> null.also { contentResolver.delete(captured, null, null) }
                resultCode == RESULT_OK -> pickedUris(resultCode, data)
                else -> null
            }
            Log.i(
                TAG,
                "File chooser result code=$resultCode files=${result?.size ?: 0} " +
                    "hasData=${data?.data != null} clip=${data?.clipData?.itemCount ?: 0}"
            )
            cb?.onReceiveValue(result)
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == SitePermissions.REQUEST) sitePermissions.onOsResult()
    }

    // ---------- Camera capture for <input capture> ----------

    private fun wantsCapture(params: WebChromeClient.FileChooserParams): Boolean =
        params.isCaptureEnabled && android.os.Build.VERSION.SDK_INT >= 29 &&
            params.acceptTypes.any { it.startsWith("image/") || it.startsWith("video/") }

    private fun startCapture(params: WebChromeClient.FileChooserParams): Boolean {
        if (!sitePermissions.granted(Manifest.permission.CAMERA)) return false
        val video = params.acceptTypes.none { it.startsWith("image/") }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "AuraDeck_${System.currentTimeMillis()}")
            put(MediaStore.MediaColumns.MIME_TYPE, if (video) "video/mp4" else "image/jpeg")
        }
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return try {
            val uri = contentResolver.insert(collection, values) ?: return false
            captureUri = uri
            val action = if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE
            startActivityForResult(
                Intent(action).putExtra(MediaStore.EXTRA_OUTPUT, uri).apply {
                    clipData = ClipData.newRawUri("", uri)
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                REQ_FILE_CHOOSER
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Camera capture unavailable: ${e.message}")
            discardCapture()
            false
        }
    }

    private fun discardCapture() {
        captureUri?.let { runCatching { contentResolver.delete(it, null, null) } }
        captureUri = null
    }

    private fun exitFullscreen() {
        val v = customView ?: return
        (v.parent as? ViewGroup)?.removeView(v)
        customView = null
        val cb = customViewCallback
        customViewCallback = null
        if (cb != null) {
            try {
                cb.onCustomViewHidden()
            } catch (e: Exception) {
                Log.w(TAG, "onCustomViewHidden failed: ${e.message}")
            }
        }
    }

    // Quick horizontal flick on the page (pinch and swipe on XR):
    // left = back, right = forward. Deliberately strict so scrolling,
    // carousels and text selection are not mistaken for it.
    private var flickX = 0f
    private var flickY = 0f
    private var flickTracking = false
    private lateinit var flickTrail: FlickTrailView

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flickX = ev.x
                flickY = ev.y
                // Any pointer type counts: XR hand input may not arrive as a finger.
                flickTracking = isOnPage(ev)
                if (flickTracking) flickTrail.start(ev.x, ev.y, ev.eventTime)
            }
            MotionEvent.ACTION_MOVE -> if (flickTracking) traceFlick(ev)
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                flickTracking = false
                flickTrail.clear()
            }
            MotionEvent.ACTION_UP -> if (flickTracking) {
                flickTracking = false
                if (handleFlick(ev.x - flickX, ev.y - flickY, ev.eventTime - ev.downTime)) {
                    // Cancel instead of release, so the page does not also click or fling.
                    ev.action = MotionEvent.ACTION_CANCEL
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // The trail shows only while the movement can still count as a flick
    // (sideways and in time), so ordinary scrolling draws nothing.
    private fun traceFlick(ev: MotionEvent) {
        if (ev.eventTime - ev.downTime > store.flickMaxMs) return
        val dx = abs(ev.x - flickX)
        val gesture = dx > FLICK_TRAIL_DP * resources.displayMetrics.density &&
            abs(ev.y - flickY) <= dx * FLICK_MAX_SLOPE
        flickTrail.add(ev.x, ev.y, ev.eventTime, gesture)
    }

    private fun isOnPage(ev: MotionEvent): Boolean {
        if (customView != null || settingsPanel.visibility == View.VISIBLE) return false
        val pos = IntArray(2)
        webContainer.getLocationInWindow(pos)
        return ev.x >= pos[0] && ev.x < pos[0] + webContainer.width &&
            ev.y >= pos[1] && ev.y < pos[1] + webContainer.height
    }

    private fun minFlickDistance(): Float = maxOf(
        // A share of the page width (setting), so a large XR window needs a longer
        // stroke; the floor keeps a small drag from counting.
        FLICK_MIN_DP * resources.displayMetrics.density,
        webContainer.width * store.flickPercent / 100f
    )

    private fun showLicenses() {
        val text = assets.open("third_party_notices.txt").bufferedReader().use { it.readText() }
        AlertDialog.Builder(this)
            .setTitle("ライセンス")
            .setMessage(text)
            .setPositiveButton("閉じる", null)
            .show()
    }

    // Sliders: distance 10..50% in steps of 5, time 0.2..1.0s in steps of 0.1.
    private fun setupFlickSettings() {
        val distanceLabel = findViewById<TextView>(R.id.txtFlickDistance)
        val timeLabel = findViewById<TextView>(R.id.txtFlickTime)
        val distance = findViewById<SeekBar>(R.id.seekFlickDistance)
        val time = findViewById<SeekBar>(R.id.seekFlickTime)
        fun showValues() {
            distanceLabel.text = "必要な長さ：窓の幅の ${store.flickPercent}%（右ほど長く払う）"
            timeLabel.text = "制限時間：${store.flickMaxMs / 1000f}秒（右ほどゆっくりでも反応）"
        }
        distance.progress = (store.flickPercent - 10) / 5
        time.progress = (store.flickMaxMs - 200) / 100
        showValues()
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (bar === distance) store.flickPercent = 10 + value * 5
                else store.flickMaxMs = 200 + value * 100
                showValues()
            }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        }
        distance.setOnSeekBarChangeListener(listener)
        time.setOnSeekBarChangeListener(listener)
    }

    private fun handleFlick(dx: Float, dy: Float, ms: Long): Boolean {
        val distance = abs(dx)
        if (distance < minFlickDistance()) return false
        if (ms > store.flickMaxMs || abs(dy) > distance * FLICK_MAX_SLOPE) return false
        val web = selected?.webView ?: return false
        if (dx < 0 && web.canGoBack()) web.goBack()
        else if (dx > 0 && web.canGoForward()) web.goForward()
        else return false
        Log.i(TAG, "Flick ${if (dx < 0) "back" else "forward"}: dx=$dx dy=$dy ms=$ms")
        return true
    }

    // Back acts like a browser's "back" button and never closes the window.
    @SuppressLint("MissingSuperCall")
    override fun onBackPressed() {
        if (customView != null) {
            exitFullscreen()
            return
        }
        if (settingsPanel.visibility == View.VISIBLE) {
            toggleSettings(false)
            return
        }
        if (findBar.visibility == View.VISIBLE) {
            closeFindBar()
            return
        }
        // Page history next: external links followed inside a tab (e.g. an
        // article link in X) must have a way back to where the user was.
        val tab = selected
        if (tab != null && tab.webView.canGoBack()) {
            tab.webView.goBack()
            return
        }
        // A popup with nowhere to go back to: close just that tab.
        if (tab != null && tab.temporary) {
            closeTab(tab)
            return
        }
        Toast.makeText(this, "これ以上戻れるページはありません", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Insets: apply systemBars padding to the root (same approach as SoraSpike).
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        tabStrip = findViewById(R.id.tabStrip)
        webContainer = findViewById(R.id.webContainer)
        settingsPanel = findViewById(R.id.settingsPanel)
        presetList = findViewById(R.id.presetList)
        swDesktopUa = findViewById(R.id.swDesktopUa)
        swDarkPages = findViewById(R.id.swDarkPages)
        swNavBar = findViewById(R.id.swNavBar)
        swNavClock = findViewById(R.id.swNavClock)
        navClock = findViewById(R.id.navClock)
        navBar = findViewById(R.id.navBar)
        btnNavBack = findViewById(R.id.btnNavBack)
        btnNavForward = findViewById(R.id.btnNavForward)
        btnNavReload = findViewById(R.id.btnNavReload)
        btnNavHome = findViewById(R.id.btnNavHome)
        btnNavShare = findViewById(R.id.btnNavShare)
        navUrl = findViewById(R.id.navUrl)
        btnPreset = findViewById(R.id.btnPreset)
        btnNavFind = findViewById(R.id.btnNavFind)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)

        buildOverlays()
        store = PresetStore(this)
        setupFlickSettings()
        findViewById<Button>(R.id.btnLicenses).setOnClickListener { showLicenses() }
        flickTrail = FlickTrailView(this)
        addContentView(
            flickTrail,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        defaultUa = WebSettings.getDefaultUserAgent(this)
        Log.i(TAG, "Default UA: $defaultUa")

        CookieManager.getInstance().setAcceptCookie(true)

        findViewById<TextView>(R.id.txtVersion).text =
            "バージョン ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

        // Small "+" right after the last tab (Chrome style): add a site to the current preset.
        findViewById<TextView>(R.id.btnAddSite).setOnClickListener { showAddTabDialog() }
        // Preset switch for THIS window.
        btnPreset.apply {
            setOnClickListener { showPresetPicker("このパネルのプリセット", presets.indexOfFirst { it === currentPreset }) { openPreset(it) } }
            addPressScale(this)
        }
        // Big "+": open another window; the preset is chosen in a radio dialog.
        findViewById<Button>(R.id.btnNewWindow).apply {
            setOnClickListener {
                showPresetPicker("別窓で開くプリセット", 0) { launchSeparateWindow(it) }
            }
            addPressScale(this)
        }
        findViewById<Button>(R.id.btnSettings).apply {
            // The gear toggles: it also closes the settings panel while it is open.
            setOnClickListener { toggleSettings(settingsPanel.visibility != View.VISIBLE) }
            addPressScale(this)
        }
        findViewById<ImageButton>(R.id.btnBackSettings).apply {
            setOnClickListener { toggleSettings(false) }
            addPressScale(this)
        }

        swDesktopUa.isChecked = store.desktopUa
        swDesktopUa.setOnCheckedChangeListener { _, checked ->
            if (suppressUaCallback) return@setOnCheckedChangeListener
            store.desktopUa = checked
            Log.i(TAG, "UA switched: ${if (checked) "desktop" else "default"}; applying to ${tabs.size} tabs")
            tabs.forEach {
                it.webView.settings.userAgentString = currentUa()
                applyViewportMode(it.webView.settings)
                it.webView.reload()
            }
        }

        swDarkPages.isChecked = store.darkPages
        swDarkPages.setOnCheckedChangeListener { _, checked ->
            if (suppressDarkCallback) return@setOnCheckedChangeListener
            store.darkPages = checked
            Log.i(TAG, "Dark pages: $checked; rebuilding ${tabs.size} tabs")
            // The WebView theme is fixed at creation time, so toggling page
            // dark mode rebuilds the open tabs (pages reload once).
            val preset = currentPreset
            if (preset != null && tabs.isNotEmpty()) {
                tabs.toList().forEach { removeTab(it) }
                selected = null
                openPreset(preset)
            } else {
                tabs.forEach { applyDarkMode(it.webView.settings) }
            }
        }

        // Navigation bar (browser-style, directly under the tab bar).
        navBar.visibility = if (store.navBar) View.VISIBLE else View.GONE
        btnNavBack.apply {
            setOnClickListener {
                selected?.webView?.let { if (it.canGoBack()) { it.goBack(); scheduleNavUpdate() } }
            }
            addPressScale(this)
        }
        btnNavForward.apply {
            setOnClickListener {
                selected?.webView?.let { if (it.canGoForward()) { it.goForward(); scheduleNavUpdate() } }
            }
            addPressScale(this)
        }
        btnNavReload.apply {
            setOnClickListener { selected?.webView?.reload() }
            setOnLongClickListener {
                val tab = selected ?: return@setOnLongClickListener false
                val url = tab.webView.url ?: tab.def.url
                // Hard reload: ask the server for a fresh copy.
                tab.webView.loadUrl(
                    url,
                    mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
                )
                Toast.makeText(this@MainActivity, "キャッシュを使わず再読み込みしました", Toast.LENGTH_SHORT).show()
                true
            }
            addPressScale(this)
        }
        btnNavHome.apply {
            setOnClickListener {
                val tab = selected ?: return@setOnClickListener
                tab.restoreUrl = null
                tab.webView.loadUrl(tab.def.url)
                tab.loaded = true
            }
            addPressScale(this)
        }
        // Tap the URL to copy it.
        navUrl.setOnClickListener {
            val url = selected?.webView?.url ?: selected?.def?.url ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("URL", url))
            Toast.makeText(this, "URLをコピーしました", Toast.LENGTH_SHORT).show()
        }
        btnNavShare.apply {
            setOnClickListener { showSharePageDialog() }
            addPressScale(this)
        }
        swNavBar.setOnCheckedChangeListener { _, checked ->
            if (suppressNavCallback) return@setOnCheckedChangeListener
            store.navBar = checked
            navBar.visibility = if (checked) View.VISIBLE else View.GONE
            // The find bar hangs off the nav bar: hide it together.
            if (!checked) closeFindBar()
            // Clock follows the nav bar; its own saved setting is left untouched.
            updateNavClockSwitchEnabled(checked)
            applyNavClock()
            Log.i(TAG, "Nav bar: $checked")
        }
        swNavClock.setOnCheckedChangeListener { _, checked ->
            if (suppressClockCallback) return@setOnCheckedChangeListener
            store.navClock = checked
            applyNavClock()
            Log.i(TAG, "Nav clock: $checked")
        }
        applyNavClock()

        findViewById<TextView>(R.id.btnNavText).apply {
            setOnClickListener { showTextSizeDialog() }
            addPressScale(this)
        }

        // Find in page.
        btnNavFind.apply {
            setOnClickListener { openFindBar() }
            addPressScale(this)
        }
        findInput.doOnTextChanged { _, _, _, _ -> runFind() }
        findInput.setOnEditorActionListener { _, actionId, event ->
            val enter = actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                    event.action == android.view.KeyEvent.ACTION_DOWN)
            if (enter) findStep(true)
            enter
        }
        findViewById<TextView>(R.id.btnFindNext).apply {
            setOnClickListener { findStep(true) }
            addPressScale(this)
        }
        findViewById<TextView>(R.id.btnFindPrev).apply {
            setOnClickListener { findStep(false) }
            addPressScale(this)
        }
        findViewById<TextView>(R.id.btnFindClose).apply {
            setOnClickListener { closeFindBar() }
            addPressScale(this)
        }

        findViewById<Button>(R.id.btnClearCache).setOnClickListener { clearCacheOnly() }
        findViewById<Button>(R.id.btnClearSiteData).setOnClickListener { confirmClearSiteData() }
        findViewById<Button>(R.id.btnClearAllData).setOnClickListener { confirmClearAllData() }

        presets = store.loadPresets()
        val requested = intent?.getStringExtra(EXTRA_PRESET)
        isSecondaryWindow = requested != null
        // A recreated window goes back to what it was showing, even if the preset
        // was switched after launch. If that preset is gone, start as usual.
        val restore = readRestoreState(savedInstanceState)
        val restored = restore?.let { r -> presets.firstOrNull { it.name == r.presetName } }
        val start = restored
            ?: presets.firstOrNull { it.name == requested }
            ?: presets.firstOrNull { it.name == store.lastPresetName }
            ?: presets.first()
        if (isSecondaryWindow) Log.i(TAG, "Secondary window for preset '${start.name}'")
        openPreset(start, if (restored != null) restore else null)
        // A tab may be dropped on the tab bar or the address bar.
        listOf(R.id.topBar, R.id.navBar).forEach {
            findViewById<View>(it).setOnDragListener(tabDropListener)
        }
    }

    // ---------- State across Activity recreation ----------

    // Kept in the instance state, not in PresetStore: it is per window.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val preset = currentPreset ?: return
        // Popup tabs are temporary and are not restored.
        val saved = tabs.filter { !it.temporary }
        outState.putString(STATE_PRESET, preset.name)
        outState.putInt(STATE_SELECTED_INDEX, saved.indexOfFirst { it === selected })
        outState.putString(STATE_SELECTED_KEY, selected?.takeIf { !it.temporary }?.let { tabKey(it.def) })
        outState.putStringArrayList(STATE_TAB_KEYS, ArrayList(saved.map { tabKey(it.def) }))
        outState.putStringArrayList(STATE_TAB_URLS, ArrayList(saved.map { lastPageUrl(it) ?: "" }))
        val guests = saved.filter { it.guest }.map { it.def }
        outState.putStringArrayList(STATE_GUEST_TITLES, ArrayList(guests.map { it.title }))
        outState.putStringArrayList(STATE_GUEST_URLS, ArrayList(guests.map { it.url }))
        outState.putBooleanArray(STATE_GUEST_PAUSE, guests.map { it.pauseBg }.toBooleanArray())
        outState.putStringArrayList(STATE_MOVED_OUT, ArrayList(movedOutKeys))
        Log.i(TAG, "State saved: preset='${preset.name}' tabs=${saved.size}")
    }

    // Only http(s) pages can be reopened later (blob: and the like die with the WebView).
    private fun lastPageUrl(tab: BrowserTab): String? {
        val url = (if (tab.loaded) tab.webView.url else null) ?: tab.restoreUrl ?: return null
        return url.takeIf { URLUtil.isNetworkUrl(it) }
    }

    private fun readRestoreState(state: Bundle?): RestoreState? {
        val name = state?.getString(STATE_PRESET) ?: return null
        val keys = state.getStringArrayList(STATE_TAB_KEYS).orEmpty()
        val urls = state.getStringArrayList(STATE_TAB_URLS).orEmpty()
        val titles = state.getStringArrayList(STATE_GUEST_TITLES).orEmpty()
        val guestUrls = state.getStringArrayList(STATE_GUEST_URLS).orEmpty()
        val pause = state.getBooleanArray(STATE_GUEST_PAUSE)
        val guests = titles.zip(guestUrls).mapIndexed { i, (title, url) ->
            TabDef(title, url, pauseBg = pause?.getOrNull(i) ?: false)
        }
        return RestoreState(
            name, state.getString(STATE_SELECTED_KEY),
            state.getInt(STATE_SELECTED_INDEX, -1), keys.zip(urls),
            guests, state.getStringArrayList(STATE_MOVED_OUT).orEmpty().toSet()
        )
    }

    // Matches saved entries to the freshly built tabs by title+URL, so edits made
    // to the preset in the meantime never crash. Returns the tab to select.
    private fun applyRestoreState(state: RestoreState): BrowserTab? {
        val remaining = state.urls.toMutableList()
        tabs.forEach { t ->
            val i = remaining.indexOfFirst { it.first == tabKey(t.def) }
            if (i < 0) return@forEach
            val url = remaining.removeAt(i).second
            if (url.isNotEmpty()) {
                t.restoreUrl = url
                updateFavicon(t, url, null)
            }
        }
        val target = tabs.getOrNull(state.selectedIndex)?.takeIf { tabKey(it.def) == state.selectedKey }
            ?: tabs.firstOrNull { tabKey(it.def) == state.selectedKey }
        Log.i(TAG, "State restored: preset='${state.presetName}' found selected=${target != null}")
        return target
    }

    // ---------- Find in page ----------

    private fun openFindBar() {
        if (selected == null) return
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
        Log.i(TAG, "Find bar opened")
        runFind()
    }

    private fun closeFindBar() {
        if (findBar.visibility != View.VISIBLE) return
        tabs.forEach { it.webView.clearMatches() }
        findInput.setText("")
        findCount.text = ""
        findBar.visibility = View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(findInput.windowToken, 0)
        Log.i(TAG, "Find bar closed")
    }

    private fun runFind() {
        val wv = selected?.webView ?: return
        val q = findInput.text.toString()
        if (q.isEmpty()) {
            wv.clearMatches()
            findCount.text = ""
            return
        }
        Log.i(TAG, "findAllAsync '${q.length} chars'")
        wv.findAllAsync(q)
    }

    private fun findStep(forward: Boolean) {
        if (findInput.text.isEmpty()) return
        selected?.webView?.findNext(forward)
    }

    private fun onFindResult(active: Int, total: Int, done: Boolean) {
        if (findInput.text.isEmpty()) {
            findCount.text = ""
            return
        }
        findCount.text = if (total == 0) "0件" else "${active + 1}/${total}件"
        if (done) Log.i(TAG, "Find result: ${if (total == 0) 0 else active + 1}/$total")
    }

    // ---------- Button press feedback (Uruha v3.5 section 7.1: scale 0.96 / 150ms ease-out) ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun addPressScale(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (view.isEnabled) {
                    view.pivotX = view.width / 2f
                    view.pivotY = view.height / 2f
                    view.animate().scaleX(0.96f).scaleY(0.96f)
                        .setDuration(150).setInterpolator(DecelerateInterpolator()).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(150).setInterpolator(DecelerateInterpolator()).start()
            }
            false
        }
    }

    // ---------- UA ----------

    private fun desktopUaString(): String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    private fun currentUa(): String = if (store.desktopUa) desktopUaString() else defaultUa

    private fun applyViewportMode(s: WebSettings) {
        val desktop = store.desktopUa
        s.useWideViewPort = desktop
        s.loadWithOverviewMode = desktop
    }

    // Darken web content: pages with a dark theme switch to it, others are
    // algorithmically darkened. forceDark covers API 29-32; on 33+ the
    // algorithmic-darkening flag is its successor, so set both.
    @Suppress("DEPRECATION")
    private fun applyDarkMode(s: WebSettings) {
        val dark = store.darkPages
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            s.setAlgorithmicDarkeningAllowed(dark)
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            s.forceDark = if (dark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
        }
    }

    // ---------- Presets / tabs ----------

    private fun openPreset(preset: Preset, restore: RestoreState? = null) {
        Log.i(TAG, "Opening preset '${preset.name}' with ${preset.tabs.size} tabs")
        sessionClosedKeys.clear()
        closeAllTabs()
        currentPreset = preset
        btnPreset.text = preset.name
        if (!isSecondaryWindow) store.lastPresetName = preset.name
        movedOutKeys.clear()
        restore?.let {
            movedOutKeys.addAll(it.movedOut)
            sessionClosedKeys.addAll(it.movedOut)
        }
        preset.tabs.filter { tabKey(it) !in movedOutKeys }.forEach { createTab(it) }
        restore?.guests?.forEach { createTab(it).guest = true }
        val target = restore?.let { applyRestoreState(it) }
        (target ?: tabs.firstOrNull())?.let { selectTab(it) }
        target?.let { revealTab(it) }
        refreshPresetList()
    }

    private fun closeAllTabs() {
        hideUndoBar()
        tabs.toList().forEach { removeTab(it) }
        selected = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTab(def: TabDef, insertAt: Int = -1, temporary: Boolean = false): BrowserTab {
        Log.i(TAG, "Create tab '${def.title}' -> ${def.url}")
        // WebView decides dark rendering from the theme of the context it is
        // created with: a light app theme keeps every page light no matter
        // what the settings say. So when page dark mode is on, create the
        // WebView inside a dark theme wrapper (the rest of the app UI keeps
        // the light theme). Sites honoring prefers-color-scheme then pick
        // their own dark theme; the rest get algorithmic darkening.
        val webContext: Context = if (store.darkPages) {
            ContextThemeWrapper(this, android.R.style.Theme_Material_NoActionBar)
        } else {
            this
        }
        val wv = WebView(webContext)
        wv.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        wv.visibility = View.GONE
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.userAgentString = currentUa()
        s.setGeolocationEnabled(true)
        if (store.textZoom != 100) s.textZoom = store.textZoom
        applyViewportMode(s)
        applyDarkMode(s)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

        wv.webChromeClient = chromeClient
        wv.setFindListener { active, total, done ->
            if (selected?.webView === wv) onFindResult(active, total, done)
        }
        downloader.attach(wv)
        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            downloader.download(wv, url, userAgent, contentDisposition, mimetype) {
                closeEmptyPopup(wv)
            }
        }
        // Long press on an image or link offers to save it, as a browser does.
        wv.setOnLongClickListener { showLongPressMenu(wv) }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                Log.i(TAG, "Nav check: url=${request.url} mainFrame=${request.isForMainFrame} gesture=${request.hasGesture()} redirect=${request.isRedirect}")
                val scheme = request.url.scheme
                // Keep http(s) inside the WebView; hand every other scheme to the system.
                if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "blob") return false
                // intent: links carrying an http(s) browser_fallback_url are completed in the web version.
                if (scheme == "intent") {
                    val fallback = intentFallbackUrl(request.url)
                    if (fallback != null) {
                        Log.i(TAG, "Intent link: opening browser_fallback_url in WebView: $fallback")
                        view.loadUrl(fallback)
                        return true
                    }
                }
                openExternalLink(request.url)
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                Log.d(TAG, "[${def.title}] onPageStarted $url")
                downloader.installHook(view)
                tabs.firstOrNull { it.webView === view }?.let { t ->
                    t.error = null
                    if (url != null) t.lastUrl = url
                }
                if (selected?.webView === view) {
                    updateNavBar()
                    updateOverlays()
                }
                if (url != null) {
                    tabs.firstOrNull { it.webView === view }?.let { t ->
                        updateFavicon(t, url, favicon)
                    }
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                Log.d(TAG, "[${def.title}] onPageFinished $url")
                downloader.installHook(view)
                CookieManager.getInstance().flush()
                if (selected?.webView === view) updateNavBar()
                tabs.firstOrNull { it.webView === view }?.let { t ->
                    if (t.temporary) {
                        // Popup tab: the header follows the page title.
                        view.title?.takeIf { it.isNotBlank() }?.let { t.label.text = tabLabelText(it) }
                    }
                    if (url != null) updateFavicon(t, url, null)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (url != null) tabs.firstOrNull { it.webView === view }?.lastUrl = url
                if (selected?.webView === view) updateNavBar()
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Never proceed past a bad certificate; say why the page is missing.
                handler.cancel()
                val tab = tabs.firstOrNull { it.webView === view } ?: return
                if (error.url == view.url || error.url == tab.lastUrl) {
                    showPageError(tab, error.url, "このサイトとの安全な接続を確認できませんでした（証明書のエラー）")
                }
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView, handler: HttpAuthHandler, host: String, realm: String?
            ) {
                showHttpAuthDialog(view, handler, host, realm)
            }

            // Without this the whole app is killed when a renderer dies (low memory etc).
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "Renderer gone, crashed=${detail.didCrash()}")
                bgHandler.post { recoverTab(view) }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && error.description?.contains("ERR_ABORTED") != true) {
                    tabs.firstOrNull { it.webView === view }?.let {
                        showPageError(it, request.url.toString(), errorMessage(error.errorCode))
                    }
                }
                Log.e(
                    TAG,
                    "[${def.title}] onReceivedError url=${request.url} main=${request.isForMainFrame} " +
                        "code=${error.errorCode} desc=${error.description}"
                )
            }

            override fun onReceivedHttpError(
                view: WebView, request: WebResourceRequest, errorResponse: android.webkit.WebResourceResponse
            ) {
                Log.w(
                    TAG,
                    "[${def.title}] HTTP ${errorResponse.statusCode} url=${request.url} main=${request.isForMainFrame}"
                )
            }
        }

        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(10)
            }
            visibility = View.GONE
        }
        val label = TextView(this).apply {
            text = tabLabelText(def.title)
            setTextColor(Color.parseColor("#BDBDBD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            minWidth = dp(48)
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val close = TextView(this).apply {
            text = "×"
            setTextColor(Color.parseColor("#9E9E9E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            layoutParams = LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(icon)
            addView(label)
            addView(close)
        }
        val tab = BrowserTab(def, wv, header, icon, label, close)
        tab.temporary = temporary
        label.setOnClickListener { selectTab(tab) }
        icon.setOnClickListener { selectTab(tab) }
        close.setOnClickListener { closeTab(tab) }
        label.setOnLongClickListener { startTabDrag(tab) }
        icon.setOnLongClickListener { startTabDrag(tab) }

        if (insertAt >= 0) {
            tabStrip.addView(header, minOf(insertAt, tabStrip.childCount))
            tabs.add(minOf(insertAt, tabs.size), tab)
        } else {
            tabStrip.addView(header)
            tabs.add(tab)
        }
        webContainer.addView(wv)
        loadFavicon(tab)
        // Lazy loading: the page itself is loaded on first selection
        // (see selectTab), so opening a preset only pays for the first tab.
        return tab
    }

    private fun selectTab(tab: BrowserTab) {
        // Tapping a tab while the settings panel is open shows that site:
        // close the settings first so the page is actually visible.
        if (settingsPanel.visibility == View.VISIBLE) toggleSettings(false)
        if (!tab.loaded) {
            tab.loaded = true
            val url = tab.restoreUrl ?: tab.def.url
            Log.i(TAG, "First load of tab '${tab.def.title}' -> $url")
            tab.webView.loadUrl(url)
        }
        val prevSelected = selected
        selected = tab
        // Find-in-page follows the visible tab: clear the old highlights and re-run on the new one.
        if (prevSelected !== tab && findBar.visibility == View.VISIBLE) {
            prevSelected?.webView?.clearMatches()
            findCount.text = ""
            runFind()
        }
        tabs.forEach {
            val on = it === tab
            it.webView.visibility = if (on) View.VISIBLE else View.GONE
            // Selected tab only: slightly lighter gray than the bar (#2B2B2B) with white text.
            // Unselected tabs blend into the bar, with muted light text so they stay readable.
            if (on) it.header.setBackgroundResource(R.drawable.bg_tab_selected)
            else it.header.setBackgroundColor(Color.TRANSPARENT)
            it.label.setTextColor(if (on) Color.WHITE else Color.parseColor("#BDBDBD"))
            it.close.setTextColor(if (on) Color.WHITE else Color.parseColor("#9E9E9E"))
            it.label.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        Log.i(TAG, "Selected tab '${tab.def.title}'")
        applyBackgroundPolicy()
        updateNavBar()
        updateOverlays()
    }

    // ---------- Loading bar / load errors / renderer recovery ----------

    private fun buildOverlays() {
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Color.parseColor("#64B5F6"))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.TOP)
            visibility = View.GONE
        }
        errorText = TextView(this).apply {
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), dp(16))
        }
        val retry = Button(this).apply {
            text = "再読み込み"
            setOnClickListener { retryLoad() }
        }
        val close = Button(this).apply {
            text = "閉じる"
            setOnClickListener {
                selected?.error = null
                updateOverlays()
            }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(retry)
            addView(close)
        }
        errorView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            isClickable = true // keep touches away from the failed page underneath
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            addView(errorText)
            addView(buttons)
        }
        webContainer.addView(errorView)
        webContainer.addView(progressBar)
    }

    // Shows the selected tab's state; WebViews added later must stay underneath.
    private fun updateOverlays() {
        val tab = selected?.takeIf { tabs.contains(it) }
        val error = tab?.error
        errorText.text = error?.let { "$it\n\n${tab.errorUrl.orEmpty().take(200)}" }.orEmpty()
        errorView.visibility = if (error != null) View.VISIBLE else View.GONE
        if (error != null) errorView.bringToFront()
        val progress = tab?.progress ?: 100
        progressBar.progress = progress
        progressBar.visibility = if (progress < 100) View.VISIBLE else View.GONE
        progressBar.bringToFront()
        undoBar?.bringToFront()
    }

    private fun showPageError(tab: BrowserTab, url: String, message: String) {
        tab.error = message
        tab.errorUrl = url
        if (tab === selected) updateOverlays()
    }

    private fun errorMessage(code: Int): String = when (code) {
        WebViewClient.ERROR_HOST_LOOKUP ->
            "サイトが見つかりません。アドレスか、ネットワーク接続を確認してください"
        WebViewClient.ERROR_CONNECT, WebViewClient.ERROR_IO ->
            "サイトに接続できません。ネットワーク接続を確認してください"
        WebViewClient.ERROR_TIMEOUT -> "サイトの応答がありません（時間切れ）"
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "安全な接続を始められませんでした"
        else -> "ページを読み込めませんでした（コード $code）"
    }

    private fun retryLoad() {
        val tab = selected ?: return
        val url = tab.errorUrl ?: tab.def.url
        tab.error = null
        tab.loaded = true
        updateOverlays()
        tab.webView.loadUrl(url)
    }

    // Replaces a WebView whose renderer process is gone. Only the visible tab is
    // reloaded now; the others load again when selected.
    private fun recoverTab(dead: WebView) {
        val tab = tabs.firstOrNull { it.webView === dead } ?: return
        if (tab.temporary) {
            closeTab(tab, showUndo = false)
            return
        }
        val index = tabs.indexOf(tab)
        val wasSelected = selected === tab
        val url = (tab.lastUrl ?: tab.restoreUrl)?.takeIf { URLUtil.isNetworkUrl(it) }
        var repeated = false
        if (wasSelected) {
            val now = android.os.SystemClock.elapsedRealtime()
            val last = crashTimes.put(tabKey(tab.def), now)
            repeated = last != null && now - last < 30_000L
        }
        removeTab(tab)
        if (wasSelected) selected = null
        val fresh = createTab(tab.def, insertAt = index)
        fresh.guest = tab.guest
        fresh.restoreUrl = url
        if (!wasSelected) return
        if (repeated) {
            // Do not reload automatically a page that keeps killing the renderer.
            fresh.loaded = true
            fresh.error = "ページの表示が繰り返し停止しました"
            fresh.errorUrl = url ?: fresh.def.url
        } else {
            Toast.makeText(this, "表示が停止したため、読み込み直しました", Toast.LENGTH_SHORT).show()
        }
        selectTab(fresh)
    }

    // ---------- Sign-in dialog (HTTP authentication) ----------

    private fun showHttpAuthDialog(view: WebView, handler: HttpAuthHandler, host: String, realm: String?) {
        val user = EditText(this).apply {
            hint = "ユーザー名"
            setSingleLine()
        }
        val password = EditText(this).apply {
            hint = "パスワード"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(user)
            addView(password)
        }
        val insecure = if (view.url?.startsWith("http://") == true) "\n（暗号化されていない接続です）" else ""
        AlertDialog.Builder(this)
            .setTitle("ログインが必要です")
            .setMessage("$host ${realm.orEmpty()}$insecure")
            .setView(box)
            .setPositiveButton("ログイン") { _, _ ->
                handler.proceed(user.text.toString(), password.text.toString())
            }
            .setNegativeButton("キャンセル") { _, _ -> handler.cancel() }
            .setOnCancelListener { handler.cancel() }
            .show()
    }

    // ---------- Text size ----------

    private fun showTextSizeDialog() {
        val sizes = intArrayOf(75, 90, 100, 110, 125, 150, 175, 200)
        val names = sizes.map { if (it == 100) "100%（標準）" else "$it%" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("文字の大きさ")
            .setSingleChoiceItems(names, sizes.indexOf(store.textZoom)) { dialog, which ->
                store.textZoom = sizes[which]
                tabs.forEach { it.webView.settings.textZoom = sizes[which] }
                dialog.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------- Moving tabs between windows ----------

    // Neither window's preset is changed: the tab only moves on screen.
    private fun startTabDrag(tab: BrowserTab): Boolean {
        if (tab.temporary) {
            // A sign-in popup is tied to the page that opened it.
            Toast.makeText(this, "一時的なタブは移動できません", Toast.LENGTH_SHORT).show()
            return true
        }
        tabDrag = TabDrag(this, tab)
        val data = ClipData(TAB_MIME, arrayOf(TAB_MIME), ClipData.Item(""))
        val started = tab.header.startDragAndDrop(
            data, View.DragShadowBuilder(tab.header), null, View.DRAG_FLAG_GLOBAL
        )
        if (!started) tabDrag = null
        return true
    }

    private val tabDropListener = View.OnDragListener { view, event ->
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> event.clipDescription?.hasMimeType(TAB_MIME) == true
            DragEvent.ACTION_DRAG_ENTERED -> {
                if (tabDrag?.source !== this) view.alpha = 0.6f
                true
            }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                view.alpha = 1f
                true
            }
            DragEvent.ACTION_DROP -> {
                view.alpha = 1f
                val drag = tabDrag
                tabDrag = null
                if (drag != null && drag.source !== this) receiveTab(drag)
                true
            }
            else -> true
        }
    }

    // A WebView is bound to its window, so the page is opened again here with
    // the same address (logins are shared; history and typed text are not).
    private fun receiveTab(drag: TabDrag) {
        val source = drag.source
        val old = drag.tab
        if (source.isDestroyed || !source.tabs.contains(old)) return
        val def = old.def
        val url = source.lastPageUrl(old)
        val key = tabKey(def)
        val inPreset = currentPreset?.tabs?.any { tabKey(it) == key } == true &&
            tabs.none { tabKey(it.def) == key }
        // A tab coming home uses this window's definition again, so edits apply.
        val own = if (inPreset) currentPreset?.tabs?.firstOrNull { tabKey(it) == key } else null
        val tab = createTab(own ?: def)
        tab.guest = !inPreset
        tab.restoreUrl = url
        url?.let { updateFavicon(tab, it, null) }
        movedOutKeys.remove(key)
        sessionClosedKeys.remove(key)
        selectTab(tab)
        revealTab(tab)
        source.releaseTab(old)
        Log.i(TAG, "Tab '${def.title}' moved between windows, guest=${tab.guest}")
    }

    private fun releaseTab(tab: BrowserTab) {
        if (!tab.guest) movedOutKeys.add(tabKey(tab.def))
        closeTab(tab, showUndo = false)
        hideUndoBar()
    }

    // ---------- Keyboard shortcuts ----------

    // Handled before the page sees them: F5, Ctrl+F, Ctrl+PageUp/PageDown.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val action: (() -> Unit)? = when {
            event.keyCode == KeyEvent.KEYCODE_F5 && event.hasNoModifiers() ->
                { -> selected?.webView?.reload() ?: Unit }
            !event.isCtrlPressed || event.isAltPressed || event.isShiftPressed -> null
            event.keyCode == KeyEvent.KEYCODE_F -> { -> openFindBar() }
            event.keyCode == KeyEvent.KEYCODE_PAGE_UP -> { -> stepTab(-1) }
            event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN -> { -> stepTab(1) }
            else -> null
        }
        if (action == null || customView != null) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) action()
        return true
    }

    private fun stepTab(step: Int) {
        if (tabs.isEmpty()) return
        val next = tabs[(tabs.indexOf(selected) + step + tabs.size) % tabs.size]
        selectTab(next)
        revealTab(next)
    }

    // A tab may sit outside the visible part of the tab strip.
    private fun revealTab(tab: BrowserTab) {
        val h = tab.header
        h.post { h.requestRectangleOnScreen(Rect(0, 0, h.width, h.height), true) }
    }

    // ---------- Downloads / external links ----------

    // A popup opened only to start a download stays blank: close it.
    private fun closeEmptyPopup(wv: WebView) {
        val tab = tabs.firstOrNull { it.webView === wv } ?: return
        val blank = wv.url.let { it == null || it == "about:blank" }
        if (tab.temporary && blank && wv.copyBackForwardList().size == 0) closeTab(tab, showUndo = false)
    }

    // Returns false for anything else so that text selection keeps working.
    private fun showLongPressMenu(wv: WebView): Boolean {
        val hit = wv.hitTestResult
        val target = hit.extra ?: return false
        val image = hit.type == WebView.HitTestResult.IMAGE_TYPE ||
            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        if (!image && hit.type != WebView.HitTestResult.SRC_ANCHOR_TYPE) return false
        val save = if (image) "画像をダウンロード" else "リンク先をダウンロード"
        AlertDialog.Builder(this)
            .setItems(arrayOf(save, "アドレスをコピー")) { _, which ->
                if (which == 0) {
                    downloader.download(wv, target, null, null, null)
                } else {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("URL", target))
                }
            }
            .show()
        return true
    }

    /** Returns the http(s) S.browser_fallback_url of an intent: URI, or null if absent/invalid/not http(s). */
    private fun intentFallbackUrl(uri: Uri): String? {
        return try {
            val intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            val url = intent.getStringExtra("browser_fallback_url")?.trim()
            val s = url?.let { Uri.parse(it).scheme?.lowercase() }
            if (url == null) {
                Log.i(TAG, "Intent fallback: none")
            } else if (s != "http" && s != "https") {
                Log.i(TAG, "Intent fallback: non-http scheme=$s")
            }
            if (url != null && (s == "http" || s == "https")) url else null
        } catch (e: Exception) {
            Log.w(TAG, "Intent fallback parse failed: ${e.javaClass.name}: ${e.message}")
            null
        }
    }

    private fun openExternalLink(uri: Uri) {
        Log.i(TAG, "External link: url=$uri scheme=${uri.scheme}")
        try {
            val intent = if (uri.scheme == "intent") {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.component = null
            intent.selector = null
            startActivity(intent)
            Log.i(TAG, "External link opened")
        } catch (e: Exception) {
            Log.w(TAG, "External link failed: ${e.javaClass.name}: ${e.message}")
            Toast.makeText(this, "このリンクは開けませんでした", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Navigation bar ----------

    private fun updateNavBar() {
        val tab = selected
        val canBack = tab?.webView?.canGoBack() == true
        val canFwd = tab?.webView?.canGoForward() == true
        btnNavBack.isEnabled = canBack
        btnNavBack.alpha = if (canBack) 1f else 0.35f
        btnNavForward.isEnabled = canFwd
        btnNavForward.alpha = if (canFwd) 1f else 0.35f
        btnNavReload.isEnabled = tab != null
        btnNavReload.alpha = if (tab != null) 1f else 0.35f
        btnNavHome.isEnabled = tab != null
        btnNavHome.alpha = if (tab != null) 1f else 0.35f
        navUrl.text = tab?.webView?.url ?: tab?.def?.url ?: ""
    }

    // History state settles a moment after goBack/goForward; refresh shortly after.
    private fun scheduleNavUpdate() {
        bgHandler.postDelayed({ updateNavBar() }, 300)
    }

    // ---------- Site data ----------

    private fun clearCacheOnly() {
        tabs.forEach { it.webView.clearCache(true) }
        Log.i(TAG, "Cache cleared")
        Toast.makeText(this, "キャッシュを消去しました", Toast.LENGTH_SHORT).show()
    }

    private fun confirmClearSiteData() {
        val tab = selected
        val url = tab?.webView?.url ?: tab?.def?.url
        val host = url?.let {
            try { java.net.URI(it).host } catch (e: Exception) { null }
        }
        if (tab == null || url == null || host == null) {
            Toast.makeText(this, "表示中のサイトがありません", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("サイトデータの消去")
            .setMessage("$host の Cookie とサイトデータを消去します。このサイトからはログアウトします。")
            .setPositiveButton("消去") { _, _ -> clearSiteData(tab, url, host) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun clearSiteData(tab: BrowserTab, url: String, host: String) {
        val cm = CookieManager.getInstance()
        // Expire every cookie visible at this URL (best effort per-domain:
        // cookies are addressed by name only through the URL that sees them).
        val raw = cm.getCookie(url)
        if (raw != null) {
            raw.split(";").forEach { part ->
                val name = part.trim().substringBefore("=")
                if (name.isNotEmpty()) {
                    cm.setCookie(url, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT")
                }
            }
        }
        val origin = try {
            val u = java.net.URI(url)
            "${u.scheme}://${u.host}"
        } catch (e: Exception) {
            url
        }
        android.webkit.WebStorage.getInstance().deleteOrigin(origin)
        sitePermissions.forget(Uri.parse(url))
        cm.flush()
        Log.i(TAG, "Site data cleared for $host")
        Toast.makeText(this, "$host のデータを消去しました", Toast.LENGTH_SHORT).show()
        tab.webView.reload()
    }

    private fun confirmClearAllData() {
        AlertDialog.Builder(this)
            .setTitle("すべてのサイトデータを消去")
            .setMessage("すべてのサイトの Cookie とサイトデータを消去します。開いているすべてのタブでログアウトします。")
            .setPositiveButton("消去") { _, _ ->
                val cm = CookieManager.getInstance()
                cm.removeAllCookies {
                    cm.flush()
                }
                android.webkit.WebStorage.getInstance().deleteAllData()
                sitePermissions.forgetAll()
                tabs.forEach { it.webView.clearCache(true) }
                Log.i(TAG, "All site data cleared")
                Toast.makeText(this, "すべてのサイトデータを消去しました", Toast.LENGTH_SHORT).show()
                tabs.forEach { if (it.loaded) it.webView.reload() }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // Per-site background policy: tabs whose site is set to "pause in background"
    // are paused a few minutes after they leave the front (grace period), and
    // resumed as soon as they come back. "Keep playing" sites are never paused.
    // Uses the per-WebView onPause/onResume (not pauseTimers, which is global
    // to the whole process and would stop the media tabs too).
    private fun applyBackgroundPolicy() {
        tabs.forEach { t ->
            val shouldPause = t !== selected && t.def.pauseBg
            if (shouldPause) {
                if (!t.bgPaused && t.pendingPause == null) {
                    val r = Runnable {
                        t.pendingPause = null
                        if (selected !== t && t.def.pauseBg && tabs.contains(t)) {
                            t.webView.onPause()
                            t.bgPaused = true
                            Log.i(TAG, "Background-paused tab '${t.def.title}'")
                        }
                    }
                    t.pendingPause = r
                    bgHandler.postDelayed(r, PAUSE_GRACE_MS)
                }
            } else {
                t.pendingPause?.let {
                    bgHandler.removeCallbacks(it)
                    t.pendingPause = null
                }
                if (t.bgPaused) {
                    t.webView.onResume()
                    t.bgPaused = false
                    Log.i(TAG, "Resumed tab '${t.def.title}'")
                }
            }
        }
    }

    private fun closeTab(tab: BrowserTab, showUndo: Boolean = true) {
        val idx = tabs.indexOf(tab)
        val wasSelected = selected === tab
        // Remember deliberate closes so the external-add sync does not
        // resurrect this tab when the window regains focus.
        // Temporary (popup) tabs are not in any preset: nothing to remember or undo.
        if (!tab.temporary) sessionClosedKeys.add(tabKey(tab.def))
        val closedUrl = lastPageUrl(tab)
        removeTab(tab)
        Log.i(TAG, "Closed tab '${tab.def.title}'")
        if (wasSelected) {
            selected = null
            val next = tabs.getOrNull(minOf(idx, tabs.size - 1))
            if (next != null) selectTab(next) else applyBackgroundPolicy()
        }
        if (showUndo && !tab.temporary) {
            undoGuest = tab.guest
            undoUrl = closedUrl
            showUndoBar(tab.def, idx, wasSelected)
        }
        updateNavBar()
    }

    // Slim, short-lived undo bar (kept deliberately unobtrusive): overlays
    // the bottom of the page area for UNDO_SHOW_MS, then fades away.
    private fun showUndoBar(def: TabDef, index: Int, wasSelected: Boolean) {
        undoDef = def
        undoIndex = index
        undoWasSelected = wasSelected
        val bar = undoBar ?: buildUndoBar().also { undoBar = it }
        if (bar.parent == null) webContainer.addView(bar)
        bar.bringToFront()
        undoLabel?.text = "「${tabLabelText(def.title)}」を閉じました"
        bar.visibility = View.VISIBLE
        undoHideRunnable?.let { bgHandler.removeCallbacks(it) }
        val r = Runnable { hideUndoBar() }
        undoHideRunnable = r
        bgHandler.postDelayed(r, UNDO_SHOW_MS)
    }

    private fun buildUndoBar(): LinearLayout {
        val label = TextView(this).apply {
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        undoLabel = label
        val undoBtn = TextView(this).apply {
            text = "元に戻す"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(4), dp(6))
            setOnClickListener { undoClose() }
            addPressScale(this)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_btn_bar)
            setPadding(dp(14), dp(4), dp(10), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40), Gravity.BOTTOM
            ).apply { setMargins(dp(10), 0, dp(10), dp(10)) }
            visibility = View.GONE
            addView(label)
            addView(undoBtn)
        }
    }

    private fun hideUndoBar() {
        undoHideRunnable?.let { bgHandler.removeCallbacks(it) }
        undoHideRunnable = null
        undoBar?.visibility = View.GONE
        undoDef = null
    }

    private fun undoClose() {
        val def = undoDef ?: return
        val idx = undoIndex
        val wasSelected = undoWasSelected
        hideUndoBar()
        // The tab is back by the user's own action, so it no longer counts
        // as deliberately closed for the external-add sync.
        sessionClosedKeys.remove(tabKey(def))
        val tab = createTab(def, insertAt = minOf(idx, tabs.size))
        if (undoGuest) {
            tab.guest = true
            tab.restoreUrl = undoUrl
        }
        Log.i(TAG, "Undo close: restored tab '${def.title}' at $idx")
        if (wasSelected) selectTab(tab)
    }

    private fun removeTab(tab: BrowserTab) {
        if (customView != null) exitFullscreen()
        tab.pendingPause?.let {
            bgHandler.removeCallbacks(it)
            tab.pendingPause = null
        }
        tabs.remove(tab)
        if (selected === tab) progressBar.visibility = View.GONE
        tabStrip.removeView(tab.header)
        webContainer.removeView(tab.webView)
        tab.webView.stopLoading()
        tab.webView.destroy()
        updateOverlays()
    }

    // ---------- Favicons ----------

    private fun loadFavicon(tab: BrowserTab) {
        updateFavicon(tab, tab.def.url, null)
    }

    // The tab icon always follows the page the tab is currently showing:
    // navigating to another site replaces it, navigating back restores it.
    // (Previously the icon was only set at tab creation or when a page
    // happened to hand over a favicon, so it went stale after navigation.)
    private fun updateFavicon(tab: BrowserTab, url: String, provided: Bitmap?) {
        val host = try {
            java.net.URI(url).host
        } catch (e: Exception) {
            null
        } ?: return
        if (provided != null) {
            synchronized(faviconCache) { faviconCache[host] = provided }
            tab.icon.setImageBitmap(provided)
            tab.icon.visibility = View.VISIBLE
            return
        }
        synchronized(faviconCache) {
            val cached = faviconCache[host]
            if (cached != null) {
                tab.icon.setImageBitmap(cached)
                tab.icon.visibility = View.VISIBLE
                return
            }
            if (!faviconLoading.add(host)) {
                // A fetch for this host is already running elsewhere; drop
                // the stale icon from the previous site until it lands.
                tab.icon.visibility = View.GONE
                return
            }
        }
        // No icon known for this host yet: never keep the previous site's.
        tab.icon.visibility = View.GONE
        Thread {
            val bmp = fetchFavicon(host)
            runOnUiThread {
                synchronized(faviconCache) {
                    faviconLoading.remove(host)
                    if (bmp != null) faviconCache[host] = bmp
                }
                if (bmp != null && tabs.contains(tab)) {
                    // Apply only if the tab is still on this host.
                    val curHost = try {
                        java.net.URI(tab.webView.url ?: tab.def.url).host
                    } catch (e: Exception) {
                        null
                    }
                    if (curHost == host) {
                        tab.icon.setImageBitmap(bmp)
                        tab.icon.visibility = View.VISIBLE
                    }
                }
            }
        }.start()
    }

    private fun fetchFavicon(host: String): Bitmap? {
        val candidates = listOf(
            "https://www.google.com/s2/favicons?domain=$host&sz=64",
            "https://$host/favicon.ico"
        )
        for (u in candidates) {
            try {
                val conn = URL(u).openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                conn.inputStream.use { input ->
                    val bmp = BitmapFactory.decodeStream(input)
                    if (bmp != null) return bmp
                }
            } catch (e: Exception) {
                Log.d(TAG, "Favicon fetch failed for $u: ${e.message}")
            }
        }
        return null
    }

    // ---------- Multi-window / preset data sync ----------

    // Presets are one shared stored list, but every window holds its own in-memory
    // copy. Reload before showing settings and before mutating, so one window's
    // save cannot roll back another window's edits or resurrect a deleted preset.
    private fun reloadPresets() {
        val curName = currentPreset?.name
        presets = store.loadPresets()
        val fresh = presets.firstOrNull { it.name == curName }
        if (fresh != null) currentPreset = fresh
        // If the current preset was deleted in another window, currentPreset keeps
        // pointing at the detached object; definition saves from this window are
        // skipped (see currentPresetDetached) so the deletion is not undone.
    }

    // Show the clock only while the nav bar is shown and the clock setting is on;
    // otherwise GONE and the update loop is stopped.
    private fun applyNavClock() {
        clockHandler.removeCallbacks(clockTick)
        if (store.navBar && store.navClock) {
            navClock.visibility = View.VISIBLE
            clockTick.run()
            Log.i(TAG, "Nav clock shown")
        } else {
            navClock.visibility = View.GONE
            Log.i(TAG, "Nav clock hidden")
        }
    }

    // Gray out the clock switch while the nav bar is off (saved value untouched).
    private fun updateNavClockSwitchEnabled(navBarOn: Boolean) {
        swNavClock.isEnabled = navBarOn
        swNavClock.setTextColor(if (navBarOn) Color.BLACK else Color.parseColor("#9E9E9E"))
    }

    private fun currentPresetDetached(): Boolean =
        currentPreset != null && presets.none { it === currentPreset }

    private fun tabKey(def: TabDef): String = "${def.title}\n${def.url}"

    // Sites added from outside this window (share sheet, another window) are
    // only in the stored definitions; the open tabs do not know about them.
    // When the window comes back from being stopped, reload the definitions
    // and append tabs for sites that are new here. Tabs the user closed by
    // hand in this window stay closed (sessionClosedKeys).
    private var wasStopped = false
    private val sessionClosedKeys = mutableSetOf<String>()
    // Preset tabs dragged to another window (kept away if this one is recreated).
    private val movedOutKeys = mutableSetOf<String>()
    private var undoGuest = false
    private var undoUrl: String? = null

    override fun onStop() {
        wasStopped = true
        clockHandler.removeCallbacks(clockTick)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        applyNavClock()
        if (wasStopped) {
            wasStopped = false
            syncExternalAdditions()
        }
    }

    private fun syncExternalAdditions() {
        if (currentPreset == null) return
        reloadPresets()
        val fresh = currentPreset ?: return
        if (currentPresetDetached()) return
        // Rebind live tabs to the fresh definition objects.
        tabs.forEach { t ->
            fresh.tabs.firstOrNull { tabKey(it) == tabKey(t.def) }?.let { t.def = it }
        }
        fresh.tabs.forEach { def ->
            val isOpen = tabs.any { tabKey(it.def) == tabKey(def) }
            if (!isOpen && tabKey(def) !in sessionClosedKeys) {
                createTab(def)
                Log.i(TAG, "Tab appeared from external add: '${def.title}'")
            }
        }
    }

    private fun persistPresets() {
        store.savePresets(presets)
    }

    private fun launchSeparateWindow(preset: Preset) {
        Log.i(TAG, "Launch separate window for preset '${preset.name}'")
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra(EXTRA_PRESET, preset.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        })
    }

    // Radio-button preset chooser used by both the preset-switch button and the
    // new-window button.
    private fun showPresetPicker(
        title: String,
        checkedIdx: Int,
        okLabel: String = "開く",
        onPick: (Preset) -> Unit
    ) {
        if (presets.isEmpty()) return
        val names = presets.map { it.name }.toTypedArray()
        var sel = checkedIdx.coerceIn(0, presets.size - 1)
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(names, sel) { _, which -> sel = which }
            .setPositiveButton(okLabel) { _, _ -> onPick(presets[sel]) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------- Share the current page ----------

    private fun showSharePageDialog() {
        val tab = selected ?: return
        val pageUrl = tab.webView.url ?: tab.def.url
        val pageTitle = tab.webView.title?.takeIf { it.isNotBlank() } ?: tab.def.title
        AlertDialog.Builder(this)
            .setTitle("このページを共有")
            .setItems(arrayOf("プリセットに追加", "他のアプリで共有")) { _, which ->
                when (which) {
                    0 -> {
                        reloadPresets()
                        showAddTargetPicker(pageTitle, pageUrl)
                    }
                    1 -> sharePageExternally(pageTitle, pageUrl)
                }
            }
            .show()
    }

    // Target chooser for "add to preset": existing presets plus a trailing
    // "＋ 新しいプリセット" entry that leads to the create-and-add dialog.
    private fun showAddTargetPicker(pageTitle: String, pageUrl: String) {
        if (presets.isEmpty()) {
            showNewPresetWithPageDialog(pageTitle, pageUrl)
            return
        }
        val newIdx = presets.size
        val names = (presets.map { it.name } + "＋ 新しいプリセット").toTypedArray()
        var sel = presets.indexOfFirst { it === currentPreset }.coerceIn(0, presets.size - 1)
        AlertDialog.Builder(this)
            .setTitle("追加先のプリセット")
            .setSingleChoiceItems(names, sel) { _, which -> sel = which }
            .setPositiveButton("次へ") { _, _ ->
                if (sel == newIdx) showNewPresetWithPageDialog(pageTitle, pageUrl)
                else showSavePageDialog(presets[sel], pageTitle, pageUrl)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // Create a new preset containing just this page. Stays open on validation
    // errors (Toast), like showNameDialog. Does not switch this window's preset
    // nor open the tab; only the stored definitions change.
    private fun showNewPresetWithPageDialog(pageTitle: String, pageUrl: String) {
        val nameEt = EditText(this).apply {
            hint = "プリセット名"
            setSingleLine()
        }
        val titleEt = EditText(this).apply {
            setText(pageTitle)
            setSingleLine()
        }
        val urlTv = TextView(this).apply {
            text = pageUrl
            setTextColor(Color.parseColor("#555555"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, 0)
        }
        val cbKeep = CheckBox(this).apply {
            text = "バックグラウンドでも動作継続する"
            setTextColor(Color.BLACK)
            isChecked = false
            setPadding(0, dp(10), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(nameEt)
            addView(titleEt)
            addView(urlTv)
            addView(cbKeep)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("新しいプリセットに追加")
            .setView(box)
            .setPositiveButton("追加", null)
            .setNegativeButton("キャンセル", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameEt.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, "プリセット名を入力してください", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                // Refresh first so other windows' edits are not rolled back.
                reloadPresets()
                if (presets.any { it.name == name }) {
                    Toast.makeText(this, "同名のプリセットが既にあります", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val title = titleEt.text.toString().ifBlank { pageTitle }
                val def = TabDef(title, pageUrl, pauseBg = !cbKeep.isChecked)
                presets.add(Preset(name, mutableListOf(def)))
                persistPresets()
                Log.i(TAG, "Created preset '$name' with page: $pageUrl")
                Toast.makeText(this, "「$name」に追加しました", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showSavePageDialog(target: Preset, pageTitle: String, pageUrl: String) {
        val titleEt = EditText(this).apply {
            setText(pageTitle)
            setSingleLine()
            setSelection(pageTitle.length)
        }
        val urlTv = TextView(this).apply {
            text = pageUrl
            setTextColor(Color.parseColor("#555555"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, 0)
        }
        val cbKeep = CheckBox(this).apply {
            text = "バックグラウンドでも動作継続する"
            setTextColor(Color.BLACK)
            isChecked = false
            setPadding(0, dp(10), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(titleEt)
            addView(urlTv)
            addView(cbKeep)
        }
        AlertDialog.Builder(this)
            .setTitle("「${target.name}」に追加")
            .setView(box)
            .setPositiveButton("追加") { _, _ ->
                if (target.tabs.any { it.url == pageUrl }) {
                    Toast.makeText(this, "そのページは既に入っています", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val title = titleEt.text.toString().ifBlank { pageTitle }
                val def = TabDef(title, pageUrl, pauseBg = !cbKeep.isChecked)
                target.tabs.add(def)
                persistPresets()
                Log.i(TAG, "Saved current page to preset '${target.name}': $pageUrl")
                Toast.makeText(this, "「${target.name}」に追加しました", Toast.LENGTH_SHORT).show()
                if (target === currentPreset && !currentPresetDetached()) {
                    selectTab(createTab(def))
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun sharePageExternally(pageTitle: String, pageUrl: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, pageTitle)
            putExtra(Intent.EXTRA_TEXT, pageUrl)
        }
        startActivity(Intent.createChooser(intent, "このページを共有"))
    }

    // ---------- Add site to current preset (small "+" after the last tab) ----------

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return if (t.contains("://")) t else "https://$t"
    }

    private fun showAddTabDialog() {
        reloadPresets()
        val preset = currentPreset
        if (preset == null || currentPresetDetached()) {
            Toast.makeText(this, "プリセットを開いてからタブを追加してください", Toast.LENGTH_SHORT).show()
            return
        }
        val titleEt = EditText(this).apply { hint = "タイトル"; setSingleLine() }
        val urlEt = EditText(this).apply { hint = "https://..."; setSingleLine() }
        // Prefill from the clipboard when it holds something URL-like, so the
        // common "copy in another app, add here" flow needs no paste action.
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clipText = cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (!clipText.isNullOrBlank() &&
                (clipText.contains("://") || clipText.matches(Regex("^[\\w.-]+\\.[a-zA-Z]{2,}(/\\S*)?$")))
            ) {
                urlEt.setText(clipText)
                urlEt.setSelection(clipText.length)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Clipboard prefill failed", e)
        }
        val cbKeep = CheckBox(this).apply {
            text = "バックグラウンドでも動作継続する"
            setTextColor(Color.BLACK)
            isChecked = false
            setPadding(0, dp(10), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(titleEt)
            addView(urlEt)
            addView(cbKeep)
        }
        AlertDialog.Builder(this)
            .setTitle("タブを追加（${preset.name}）")
            .setView(box)
            .setPositiveButton("追加") { _, _ ->
                val url = urlEt.text.toString()
                if (url.isBlank()) {
                    Toast.makeText(this, "URL を入力してください", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val full = normalizeUrl(url)
                val title = titleEt.text.toString().ifBlank { full.substringAfter("://").substringBefore('/') }
                val def = TabDef(title, full, pauseBg = !cbKeep.isChecked)
                preset.tabs.add(def)
                persistPresets()
                selectTab(createTab(def))
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------- Settings ----------

    private fun toggleSettings(show: Boolean) {
        settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            reloadPresets()
            setupFlickSettings()  // another window may have changed the values
            suppressUaCallback = true
            swDesktopUa.isChecked = store.desktopUa
            suppressUaCallback = false
            suppressDarkCallback = true
            swDarkPages.isChecked = store.darkPages
            suppressDarkCallback = false
            suppressNavCallback = true
            swNavBar.isChecked = store.navBar
            suppressNavCallback = false
            suppressClockCallback = true
            swNavClock.isChecked = store.navClock
            suppressClockCallback = false
            updateNavClockSwitchEnabled(store.navBar)
            refreshPresetList()
        }
    }

    private fun iconButton(resId: Int, desc: String, onClick: () -> Unit): ImageButton {
        return ImageButton(this).apply {
            setImageResource(resId)
            contentDescription = desc
            setBackgroundResource(R.drawable.bg_btn_settings)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(6) }
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setOnClickListener { onClick() }
            addPressScale(this)
        }
    }

    private fun refreshPresetList() {
        presetList.removeAllViews()
        presets.forEach { p ->
            val isCurrent = p === currentPreset
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // Gray band with white text, so each preset reads as a block.
                // The gray is kept dark enough for white text to stay legible.
                setBackgroundColor(Color.parseColor("#757575"))
                setPadding(dp(10), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(14), 0, dp(4)) }
                val nameTv = TextView(this@MainActivity).apply {
                    text = p.name + if (isCurrent) "（使用中）" else ""
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                addView(nameTv)
                addView(iconButton(R.drawable.ic_edit, "名前を変更") { showRenamePresetDialog(p) })
                addView(iconButton(R.drawable.ic_delete, "プリセットを削除") { confirmDeletePreset(p) })
            }
            // Dropping a site on a preset header appends it to that preset.
            headerRow.setOnDragListener(siteDropListener(p) { null })
            presetList.addView(headerRow)

            if (p.tabs.isEmpty()) {
                val empty = TextView(this).apply {
                    text = "　（サイトなし）"
                    setTextColor(Color.GRAY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(16), dp(4), 0, dp(4))
                }
                empty.setOnDragListener(siteDropListener(p) { null })
                presetList.addView(empty)
            }
            if (p.tabs.isNotEmpty()) {
                // Column caption for the per-site checkbox column, right edge
                // aligned over the checkbox (spacer = edit + remove buttons).
                val caption = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(2), 0, 0)
                    val cap = TextView(this@MainActivity).apply {
                        text = "バックグラウンド時\n動作継続"
                        setTextColor(Color.GRAY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        gravity = Gravity.END
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        )
                    }
                    addView(cap)
                    addView(View(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(100), 1)
                    })
                }
                presetList.addView(caption)
            }
            p.tabs.forEach { def ->
                presetList.addView(siteRow(p, def))
                // Thin divider under each site row: the title sits far from
                // the right-side checkbox/buttons, so the line ties the row
                // together visually.
                presetList.addView(View(this).apply {
                    setBackgroundColor(Color.parseColor("#E0E0E0"))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                    ).apply { setMargins(dp(16), 0, dp(8), 0) }
                })
            }
        }
        // "+" at the very bottom of the preset list: create a new (empty) preset.
        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(6))
            val iv = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_add)
                contentDescription = "プリセットを追加"
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            }
            addView(iv)
            setOnClickListener { showNewPresetDialog() }
            addPressScale(this)
        }
        presetList.addView(addRow)
    }

    private fun siteRow(preset: Preset, def: TabDef): LinearLayout {
        // The current TabDef for this row; replaced (not mutated) when the
        // background behavior is toggled, so keep one reference up to date.
        var curDef = def
        val row = LinearLayout(this).apply rowApply@{
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), 0, dp(6))
            tag = curDef
            val grip = TextView(this@MainActivity).apply {
                text = "☰"
                setTextColor(Color.GRAY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, 0, dp(10), 0)
            }
            val title = TextView(this@MainActivity).apply {
                text = def.title
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            // Single checkbox for the background behavior (column caption
            // above the rows explains it): checked = keeps running in the
            // background, unchecked = pauses after the grace period.
            val cbKeep = CheckBox(this@MainActivity).apply {
                isChecked = !curDef.pauseBg
                setOnCheckedChangeListener { _, checked ->
                    val newPause = !checked
                    if (newPause == curDef.pauseBg) return@setOnCheckedChangeListener
                    val idx = preset.tabs.indexOfFirst { it === curDef }
                    if (idx < 0) return@setOnCheckedChangeListener
                    val updated = TabDef(curDef.title, curDef.url, newPause)
                    preset.tabs[idx] = updated
                    tabs.firstOrNull { it.def === curDef }?.let { it.def = updated }
                    curDef = updated
                    this@rowApply.tag = updated
                    persistPresets()
                    Log.i(TAG, "Site '${updated.title}' background pause -> $newPause")
                    applyBackgroundPolicy()
                }
            }
            addView(grip)
            addView(title)
            addView(cbKeep)
            // Half-a-button gap so the checkbox column keeps its distance
            // from the edit button (the caption row has the matching offset).
            addView(View(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), 1)
            })
            addView(iconButton(R.drawable.ic_edit, "サイトを編集") {
                showEditSiteDialog(preset, curDef) { updated ->
                    curDef = updated
                    this@rowApply.tag = updated
                    title.text = updated.title
                }
            })
            addView(iconButton(R.drawable.ic_close, "サイトを外す") { removeSite(preset, curDef) })
        }
        row.setOnLongClickListener {
            val data = ClipData.newPlainText("site", curDef.title)
            row.startDragAndDrop(data, View.DragShadowBuilder(row), DragSite(preset, curDef), 0)
            true
        }
        row.setOnDragListener(siteDropListener(preset) { row.tag as? TabDef })
        return row
    }

    // Drop target: dropping on a site row inserts before that site; dropping on a
    // preset header (targetDef == null) appends to the end of that preset.
    // The target def is resolved at drop time because toggling a row's radio
    // replaces its TabDef object.
    private fun siteDropListener(targetPreset: Preset, targetDefProvider: () -> TabDef?): View.OnDragListener {
        return View.OnDragListener { v, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED -> {
                    v.setBackgroundColor(Color.parseColor("#E3F2FD"))
                    true
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                    v.setBackgroundColor(Color.TRANSPARENT)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    v.setBackgroundColor(Color.TRANSPARENT)
                    val drag = event.localState as? DragSite ?: return@OnDragListener false
                    val targetDef = targetDefProvider()
                    if (drag.def === targetDef) return@OnDragListener true
                    val srcList = drag.preset.tabs
                    val srcIdx = srcList.indexOfFirst { it === drag.def }
                    if (srcIdx < 0) return@OnDragListener false
                    srcList.removeAt(srcIdx)
                    val dstList = targetPreset.tabs
                    var dstIdx = if (targetDef == null) dstList.size
                    else dstList.indexOfFirst { it === targetDef }
                    if (dstIdx < 0) dstIdx = dstList.size
                    dstList.add(dstIdx, drag.def)
                    persistPresets()
                    Log.i(TAG, "Moved site '${drag.def.title}' -> preset '${targetPreset.name}' at $dstIdx")
                    refreshPresetList()
                    true
                }
                else -> false
            }
        }
    }

    private fun tabLabelText(title: String): String =
        if (title.length > TAB_TITLE_MAX) title.substring(0, TAB_TITLE_MAX) + "…" else title

    // Edit a registered site's name and URL from the settings list. The change
    // follows into the live tab: its header label updates, and if the URL
    // changed and the tab was already loaded, it navigates to the new URL
    // (an unloaded tab simply loads the new URL on first selection).
    private fun showEditSiteDialog(preset: Preset, def: TabDef, onUpdated: (TabDef) -> Unit) {
        val titleEt = EditText(this).apply {
            setText(def.title)
            hint = "名前"
            setSingleLine()
        }
        val urlEt = EditText(this).apply {
            setText(def.url)
            hint = "https://..."
            setSingleLine()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(titleEt)
            addView(urlEt)
        }
        AlertDialog.Builder(this)
            .setTitle("サイトを編集")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val urlRaw = urlEt.text.toString()
                if (urlRaw.isBlank()) {
                    Toast.makeText(this, "URL を入力してください", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val idx = preset.tabs.indexOfFirst { it === def }
                if (idx < 0) return@setPositiveButton
                val updated = TabDef(
                    titleEt.text.toString().ifBlank { def.title },
                    normalizeUrl(urlRaw),
                    def.pauseBg
                )
                preset.tabs[idx] = updated
                persistPresets()
                tabs.firstOrNull { it.def === def }?.let { t ->
                    val urlChanged = t.def.url != updated.url
                    t.def = updated
                    t.label.text = tabLabelText(updated.title)
                    if (urlChanged) {
                        t.restoreUrl = null
                        loadFavicon(t)
                        if (t.loaded) t.webView.loadUrl(updated.url)
                    }
                }
                Log.i(TAG, "Site edited: '${updated.title}' -> ${updated.url}")
                onUpdated(updated)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun removeSite(preset: Preset, def: TabDef) {
        val idx = preset.tabs.indexOfFirst { it === def }
        if (idx < 0) return
        preset.tabs.removeAt(idx)
        persistPresets()
        Log.i(TAG, "Removed site '${def.title}' from preset '${preset.name}'")
        refreshPresetList()
    }

    // Name-input dialog that stays open on validation error (returns an error
    // message) and dismisses only on success (returns null).
    private fun showNameDialog(
        title: String, initial: String, submitLabel: String,
        onSubmit: (String) -> String?
    ) {
        val et = EditText(this).apply {
            hint = "プリセット名"
            setSingleLine()
            setText(initial)
            setSelection(text.length)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(submitLabel, null)
            .setNegativeButton("キャンセル", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = et.text.toString().trim()
                val error = onSubmit(name)
                if (error != null) {
                    Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showRenamePresetDialog(preset: Preset) {
        showNameDialog("プリセット名を変更", preset.name, "保存") { name ->
            if (name.isEmpty()) return@showNameDialog "プリセット名を入力してください"
            if (presets.any { it !== preset && it.name == name }) {
                return@showNameDialog "同名のプリセットが既にあります"
            }
            val idx = presets.indexOfFirst { it === preset }
            if (idx < 0) return@showNameDialog null
            val wasLast = store.lastPresetName == preset.name
            val renamed = Preset(name, preset.tabs)
            presets[idx] = renamed
            if (currentPreset === preset) {
                currentPreset = renamed
                btnPreset.text = name
            }
            if (wasLast && !isSecondaryWindow) store.lastPresetName = name
            persistPresets()
            Log.i(TAG, "Renamed preset '${preset.name}' -> '$name'")
            refreshPresetList()
            null
        }
    }

    private fun showNewPresetDialog() {
        showNameDialog("プリセットを追加", "", "追加") { name ->
            if (name.isEmpty()) return@showNameDialog "プリセット名を入力してください"
            if (presets.any { it.name == name }) {
                return@showNameDialog "同名のプリセットが既にあります"
            }
            presets.add(Preset(name, mutableListOf()))
            persistPresets()
            Log.i(TAG, "Added preset '$name' (0 tabs)")
            refreshPresetList()
            null
        }
    }

    private fun confirmDeletePreset(preset: Preset) {
        if (presets.size <= 1) {
            Toast.makeText(this, "最後のプリセットは削除できません", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("プリセットを削除")
            .setMessage("「${preset.name}」を削除しますか？")
            .setPositiveButton("削除") { _, _ ->
                val idx = presets.indexOfFirst { it === preset }
                if (idx >= 0) presets.removeAt(idx)
                persistPresets()
                Log.i(TAG, "Deleted preset '${preset.name}'")
                if (currentPreset === preset) {
                    openPreset(presets.first())
                } else {
                    refreshPresetList()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    override fun onDestroy() {
        clockHandler.removeCallbacksAndMessages(null)
        bgHandler.removeCallbacksAndMessages(null)
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        if (tabDrag?.source === this) tabDrag = null
        tabs.toList().forEach { removeTab(it) }
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = PresetStore.TAG
        private const val EXTRA_PRESET = "extra_preset"
        private const val STATE_PRESET = "state_preset"
        private const val STATE_SELECTED_KEY = "state_selected_key"
        private const val STATE_SELECTED_INDEX = "state_selected_index"
        private const val STATE_TAB_KEYS = "state_tab_keys"
        private const val STATE_TAB_URLS = "state_tab_urls"
        private const val STATE_GUEST_TITLES = "state_guest_titles"
        private const val STATE_GUEST_URLS = "state_guest_urls"
        private const val STATE_GUEST_PAUSE = "state_guest_pause"
        private const val STATE_MOVED_OUT = "state_moved_out"
        private const val FLICK_MIN_DP = 60
        private const val FLICK_TRAIL_DP = 24
        private const val FLICK_MAX_SLOPE = 0.35f
        private const val TAB_MIME = "application/x-auradeck-tab"
        private var tabDrag: TabDrag? = null
        private const val REQ_FILE_CHOOSER = 4101
        // Grace period before a background tab is actually paused.
        private const val PAUSE_GRACE_MS = 150_000L
        private const val UNDO_SHOW_MS = 4_000L
        // Max characters of a site title shown on a tab header.
        private const val TAB_TITLE_MAX = 12
    }
}
