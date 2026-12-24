package com.example.clauderemote

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Claude 远程控制（界面按 Paseo 手机端重画：深色 surface 层次、无边框列表行、胶囊输入框）。
 * 会话列表（桌面端运行中 / 历史 / 手机控制中）→ 对话页（发送、流式输出、权限审批、中断、切换审批模式）。
 */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    // 状态
    private var ws: WebSocket? = null
    private var wantConnected = false
    private var authed = false
    private var reconnectAttempts = 0
    private var currentUrl = ""
    private var currentToken = ""
    private var screen = "login"          // login | list | chat | settings
    private var activeSid = ""
    private var activeKind = ""           // mirror | live | child | none
    private var readonlyMode = false
    private var liveMode = false
    private var writableMode = true
    private var canInterruptMode = true
    private var canSetModeMode = true
    private var defaultCwd = ""
    private var lastStatus = "ready"
    private var serverPlatform = ""

    // 设置
    private var palette: ThemePalette = ThemePalette.PASEO
    private val paletteMap = HashMap<Int, Int>()
    private var thinkingMode = "collapsed"   // full | collapsed | hidden
    private var showMeta = true
    private var showToolResult = true
    private var settingsReturnScreen = "list"

    // 尺寸
    private var screenW = 0
    private var listW = 0
    private var chatW = 0
    private var loginW = 0

    // 登录页
    private lateinit var loginView: LinearLayout
    private lateinit var urlEdit: EditText
    private lateinit var tokenEdit: EditText
    private lateinit var loginErr: TextView
    private lateinit var connectBtn: TextView

    // 会话列表页
    private lateinit var listView: FrameLayout
    private lateinit var sessionsBox: LinearLayout

    // 设置页（内容在 openSettings 时重建）
    private lateinit var settingsHost: FrameLayout

    // 内容根容器与全局弹层（模式菜单 / 新建会话对话框都按当前主题自绘）
    private lateinit var rootHost: FrameLayout
    private var overlay: View? = null

    // 对话页
    private lateinit var chatView: LinearLayout
    private lateinit var dot: View
    private lateinit var titleText: TextView
    private lateinit var meta: TextView
    private lateinit var cbox: LinearLayout
    private lateinit var modeBtn: LinearLayout
    private lateinit var modeLabel: TextView
    private lateinit var intBtn: FrameLayout
    private lateinit var sendBtn: FrameLayout
    private lateinit var sendIcon: ImageView
    private lateinit var roBar: LinearLayout
    private lateinit var roBarText: TextView
    private lateinit var roBarBtn: TextView
    private lateinit var msgScroll: ScrollView
    private lateinit var msgBox: LinearLayout
    private lateinit var input: EditText

    // 流式累积
    private var textBubble: TextView? = null
    private var thinkText: TextView? = null
    private var thinkRow: LinearLayout? = null
    private val toolResults = HashMap<String, TextView>()
    private val toolRows = HashMap<String, LinearLayout>()
    private val permCards = HashMap<String, LinearLayout>()
    private val permActions = HashMap<String, FlowLayout>()
    // 与桌面端权限模式列表一致（顺序按桌面端菜单）：default / auto / acceptEdits / plan / dontAsk / bypassPermissions
    private val modes = listOf("default", "auto", "acceptEdits", "plan", "dontAsk", "bypassPermissions")
    private val modeLabels = listOf("默认审批", "自动判断", "接受编辑", "计划模式", "不询问", "绕过权限")
    private val modeMenuLabels = listOf("默认审批（每次询问）", "自动判断（Auto）", "接受编辑", "计划模式", "不询问（Don't ask）", "绕过权限（Bypass permissions）")
    private var modeIndex = 0
    private var serverMode = "default"

    private val mediumType: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val monoType: Typeface = Typeface.MONOSPACE

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density
    /** 取色：优先用当前主题的令牌映射（运行时可切换），未覆盖的走资源默认值。 */
    private fun color(id: Int): Int = paletteMap[id] ?: resources.getColor(id, theme)
    private fun onAccent(): Int = color(R.color.on_accent)
    private fun hiLight(): Int = if (palette.light) 0x14000000 else 0x14FFFFFF
    private fun hiStrong(): Int = if (palette.light) 0x1F000000 else 0x1FFFFFFF

    private fun applyPalette(id: String) {
        palette = ThemePalette.byId(id)
        paletteMap.clear()
        paletteMap[R.color.bg] = palette.surface0
        paletteMap[R.color.panel] = palette.surface1
        paletteMap[R.color.surface2] = palette.surface2
        paletteMap[R.color.surface3] = palette.surface3
        paletteMap[R.color.sidebar] = palette.sidebar
        paletteMap[R.color.text] = palette.foreground
        paletteMap[R.color.muted] = palette.foregroundMuted
        paletteMap[R.color.extra_muted] = palette.foregroundExtraMuted
        paletteMap[R.color.accent] = palette.accent
        paletteMap[R.color.accent_bright] = palette.accentBright
        paletteMap[R.color.on_accent] = palette.accentForeground
        paletteMap[R.color.destructive] = palette.destructive
        paletteMap[R.color.ok] = palette.ok
        paletteMap[R.color.warn] = palette.warn
        paletteMap[R.color.err] = palette.err
        paletteMap[R.color.dot_success] = palette.dotSuccess
        paletteMap[R.color.dot_warn] = palette.dotWarn
        paletteMap[R.color.dot_running] = palette.dotRunning
        paletteMap[R.color.border] = palette.border
        paletteMap[R.color.border_accent] = palette.borderAccent
        paletteMap[R.color.border_focus] = palette.borderFocus
    }

    private fun applySystemBars() {
        window.statusBarColor = color(R.color.bg)
        window.navigationBarColor = color(R.color.bg)
        val v = window.decorView
        var flags = v.systemUiVisibility
        flags = if (palette.light) {
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else {
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        }
        v.systemUiVisibility = flags
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sp = Prefs.settings(this)
        applyPalette(sp.getString(Prefs.THEME, ThemePalette.PASEO.id) ?: ThemePalette.PASEO.id)
        thinkingMode = sp.getString(Prefs.THINKING, "collapsed") ?: "collapsed"
        showMeta = sp.getBoolean(Prefs.SHOW_META, true)
        showToolResult = sp.getBoolean(Prefs.SHOW_TOOL_RESULT, true)
        screenW = resources.displayMetrics.widthPixels
        val screenDp = (screenW / resources.displayMetrics.density).toInt()
        listW = minOf(screenDp, 760)
        chatW = minOf(screenDp, 900)
        loginW = minOf(screenDp - 48, 400)
        setContentView(buildUi())
        applySystemBars()
        val prefs = getSharedPreferences("conn", Context.MODE_PRIVATE)
        urlEdit.setText(prefs.getString("url", ""))
        tokenEdit.setText(prefs.getString("token", ""))
    }

    /** 切换主题后原地重建界面：保留连接与当前会话（聊天页会重新向服务端要一次 attached/history）。 */
    private fun rebuildUi() {
        val prevScreen = screen
        val prevSid = activeSid
        val url = urlEdit.text.toString()
        val tok = tokenEdit.text.toString()
        applyPalette(Prefs.settings(this).getString(Prefs.THEME, ThemePalette.PASEO.id) ?: ThemePalette.PASEO.id)
        setContentView(buildUi())
        applySystemBars()
        urlEdit.setText(url)
        tokenEdit.setText(tok)
        screen = "login"
        showScreen("login")
        when {
            prevScreen == "chat" && prevSid.isNotEmpty() && authed -> {
                activeSid = prevSid
                send(JSONObject().put("type", "attach_session").put("session_id", prevSid))
            }
            prevScreen == "settings" -> openSettings()
            prevScreen == "list" && authed -> { showScreen("list"); send(JSONObject().put("type", "list_sessions")) }
            authed -> showScreen("list")
        }
    }

    override fun onDestroy() {
        wantConnected = false
        ws?.close(1000, "bye")
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (overlay != null) { hideOverlay(); return }
        if (screen == "chat") { goToList(); return }
        if (screen == "settings") { closeSettings(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------- 绘图工具（Paseo 令牌）
    private fun rounded(fill: Int, radius: Int, strokeW: Int = 0, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dpf(radius.toFloat())
            if (strokeW > 0) setStroke(strokeW, stroke)
        }

    private fun oval(fill: Int, strokeW: Int = 0, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeW > 0) setStroke(strokeW, stroke)
        }

    /** 按压高亮，Paseo 的 interactionHighlight：深色主题白色 8% 叠层，浅色主题黑色 8%。 */
    private fun rippleBg(fill: Int, radius: Int, strokeW: Int = 0, stroke: Int = 0): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(hiLight()), rounded(fill, radius, strokeW, stroke), null)

    private fun rippleCircle(fill: Int, strokeW: Int = 0, stroke: Int = 0): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(hiStrong()), oval(fill, strokeW, stroke), null)

    private fun lp(top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0, width: Int = -2, height: Int = -2): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(if (width > 0) dp(width) else width, if (height > 0) dp(height) else height).apply {
            topMargin = dp(top); bottomMargin = dp(bottom); leftMargin = dp(start); rightMargin = dp(end)
        }

    private fun fplp(width: Int, height: Int, gravity: Int = Gravity.TOP or Gravity.START, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(if (width > 0) dp(width) else width, if (height > 0) dp(height) else height, gravity).apply {
            topMargin = dp(top); bottomMargin = dp(bottom); leftMargin = dp(start); rightMargin = dp(end)
        }

    private fun text(s: CharSequence, size: Float = 14f, c: Int = color(R.color.text), bold: Boolean = false, medium: Boolean = false, selectable: Boolean = false, mono: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(c)
            setIncludeFontPadding(false)
            when {
                mono -> typeface = monoType
                bold -> setTypeface(typeface, Typeface.BOLD)
                medium -> typeface = mediumType
            }
            setTextIsSelectable(selectable)
            if (selectable) isClickable = false
        }

    private fun icon(res: Int, size: Int, tint: Int): ImageView =
        ImageView(this).apply {
            setImageResource(res)
            setColorFilter(tint)
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }

    /** 圆形图标按钮（header 用），带按压高亮。 */
    private fun iconBtn(res: Int, tint: Int, size: Int = 36, iconSize: Int = 20, onClick: () -> Unit): FrameLayout {
        val f = FrameLayout(this).apply {
            background = rippleCircle(Color.TRANSPARENT)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
            addView(icon(res, iconSize, tint), FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER))
        }
        f.layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        return f
    }

    private fun closeable(tv: TextView): TextView = tv.apply { setTextIsSelectable(false); isClickable = false; isFocusable = false }

    /** 去掉平台自带的滚动条与边缘辉光：它们按固定的深色 Material 主题画，和运行时浅色主题对不上。 */
    private fun tidyScroll(sv: ScrollView): ScrollView = sv.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    /** 输入框的选区高亮 / 光标跟随当前主题强调色（自绘光标需要 API 29+）。 */
    private fun tintInput(e: EditText) {
        e.highlightColor = (color(R.color.accent) and 0x00FFFFFF) or 0x55000000
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            e.setTextCursorDrawable(rounded(color(R.color.accent), 1).apply { setSize(dp(2), dp(20)) })
        }
    }

    /** 关掉当前弹层（模式菜单 / 新建会话对话框）。 */
    private fun hideOverlay() {
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
    }

    // ---------------------------------------------------------------- UI 构建
    private fun buildUi(): View {
        val root = FrameLayout(this)
        rootHost = root
        overlay = null
        root.setBackgroundColor(color(R.color.bg))
        loginView = buildLogin()
        listView = buildList()
        chatView = buildChat()
        settingsHost = FrameLayout(this)
        listView.visibility = View.GONE
        chatView.visibility = View.GONE
        settingsHost.visibility = View.GONE
        root.addView(loginView, FrameLayout.LayoutParams(-1, -1))
        root.addView(listView, FrameLayout.LayoutParams(-1, -1))
        root.addView(chatView, FrameLayout.LayoutParams(-1, -1))
        root.addView(settingsHost, FrameLayout.LayoutParams(-1, -1))
        return root
    }

    private fun showScreen(s: String) {
        hideOverlay()
        screen = s
        loginView.visibility = if (s == "login") View.VISIBLE else View.GONE
        listView.visibility = if (s == "list") View.VISIBLE else View.GONE
        chatView.visibility = if (s == "chat") View.VISIBLE else View.GONE
        settingsHost.visibility = if (s == "settings") View.VISIBLE else View.GONE
    }

    private fun editField(hint: String, numeric: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            setHintTextColor(color(R.color.extra_muted))
            setTextColor(color(R.color.text))
            textSize = 15f
            isSingleLine = true
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(color(R.color.surface2), 12, dp(1), Color.TRANSPARENT)
            setOnFocusChangeListener { _, has ->
                background = rounded(color(R.color.surface2), 12, dp(1), if (has) color(R.color.border_focus) else Color.TRANSPARENT)
            }
            tintInput(this)
        }

    private fun buildLogin(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
            gravity = Gravity.CENTER
        }
        val logo = FrameLayout(this).apply {
            background = rounded(color(R.color.accent), 18)
            addView(icon(R.drawable.ic_spark, 28, onAccent()), FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        }
        box.addView(logo, lp(width = 56, height = 56, bottom = 16))
        box.addView(text("Claude 远程", 24f, color(R.color.text), bold = true), lp(width = loginW))
        box.addView(text("连接到电脑上运行的桥接服务（server.js）", 13f, color(R.color.muted)), lp(top = 6, bottom = 20, width = loginW))

        urlEdit = editField("ws://192.168.x.x:8787/ws")
        box.addView(urlEdit, lp(width = loginW))
        tokenEdit = editField("访问令牌（服务端启动时打印）", numeric = true)
        box.addView(tokenEdit, lp(top = 10, width = loginW))

        connectBtn = text("连接", 15f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER
            background = rippleBg(color(R.color.accent), 12)
            isClickable = true; isFocusable = true
            setOnClickListener { startConnect() }
        }
        box.addView(connectBtn, lp(top = 16, width = loginW, height = 46))

        loginErr = text("", 13f, color(R.color.err)).apply { gravity = Gravity.CENTER }
        box.addView(loginErr, lp(top = 12, width = loginW))
        return box
    }

    private fun buildList(): FrameLayout {
        val rootWrap = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 顶栏：品牌 + 刷新
        val headerWrap = FrameLayout(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val logo = FrameLayout(this).apply {
            background = rounded(color(R.color.accent), 9)
            addView(icon(R.drawable.ic_spark, 16, onAccent()), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }
        header.addView(logo, lp(width = 28, height = 28))
        header.addView(text("Claude 远程", 18f, color(R.color.text), bold = true), lp(start = 10))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(iconBtn(R.drawable.ic_settings, color(R.color.muted)) { openSettings() })
        header.addView(iconBtn(R.drawable.ic_refresh, color(R.color.muted)) { send(JSONObject().put("type", "list_sessions")) })
        headerWrap.addView(header, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 8, start = 8, end = 8))
        col.addView(headerWrap, LinearLayout.LayoutParams(-1, dp(60)))

        val scroll = tidyScroll(ScrollView(this).apply { isFillViewport = true })
        val frame = FrameLayout(this)
        sessionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), dp(16))
        }
        frame.addView(sessionsBox, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0, start = 8, end = 8))
        scroll.addView(frame, ViewGroup.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        rootWrap.addView(col, FrameLayout.LayoutParams(-1, -1))

        // 浮动"新建会话"按钮
        val fab = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.accent))
            isClickable = true; isFocusable = true
            elevation = dpf(4f)
            setOnClickListener { showNewSessionDialog() }
            addView(icon(R.drawable.ic_plus, 20, onAccent()), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        val sideMargin = maxOf(dp(16), (screenW - dp(listW)) / 2 + dp(12))
        rootWrap.addView(fab, fplp(48, 48, Gravity.BOTTOM or Gravity.END, bottom = 20, end = 0).apply { rightMargin = sideMargin })
        return rootWrap
    }

    private fun buildChat(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 顶栏：返回 + 标题列 + 状态点
        val headerWrap = FrameLayout(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
        }
        header.addView(iconBtn(R.drawable.ic_back, color(R.color.text)) { goToList() })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleText = text("Claude 远程", 15f, color(R.color.text), medium = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTextIsSelectable(false)
        }
        titleCol.addView(titleText, lp(start = 8, width = -1))
        meta = text("未连接", 12f, color(R.color.muted)).apply {
            maxLines = 1; isSingleLine = true; ellipsize = TextUtils.TruncateAt.START; setTextIsSelectable(false)
        }
        titleCol.addView(meta, lp(start = 8, width = -1))
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        dot = View(this).apply { background = oval(color(R.color.extra_muted)) }
        header.addView(dot, lp(start = 10, width = 8, height = 8))
        headerWrap.addView(header, fplp(chatW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 6, start = 4))
        col.addView(headerWrap, LinearLayout.LayoutParams(-1, dp(58)))

        // 消息区
        msgScroll = tidyScroll(ScrollView(this).apply { isFillViewport = true })
        val frame = FrameLayout(this)
        msgBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(16))
        }
        frame.addView(msgBox, fplp(chatW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0))
        msgScroll.addView(frame, ViewGroup.LayoutParams(-1, -2))
        col.addView(msgScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // 底部：只读提示 + 胶囊输入框
        val footerWrap = FrameLayout(this)
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(12))
        }

        roBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = rounded(color(R.color.panel), 14, dp(1), color(R.color.border_accent))
            visibility = View.GONE
        }
        roBar.addView(closeable(text("只读镜像 · 桌面端正在使用此会话", 13f, color(R.color.muted))).also { roBarText = it }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        roBarBtn = text("在手机续接（副本）", 13f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rippleBg(color(R.color.accent), 999)
            isClickable = true; isFocusable = true
            setOnClickListener {
                if (activeSid.isNotEmpty()) send(JSONObject().put("type", "attach_session").put("session_id", activeSid).put("fork", true))
            }
        }
        roBar.addView(roBarBtn)
        footer.addView(roBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        cbox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(8), dp(6))
            background = rounded(color(R.color.panel), 24, dp(1), color(R.color.border))
        }
        input = EditText(this).apply {
            hint = "输入消息…"
            setHintTextColor(color(R.color.extra_muted))
            setTextColor(color(R.color.text))
            textSize = 15f
            background = null
            setPadding(0, 0, 0, 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 6
            minLines = 1
            setOnFocusChangeListener { _, has ->
                cbox.background = rounded(color(R.color.panel), 24, dp(1), if (has) color(R.color.border_focus) else color(R.color.border))
            }
            tintInput(this)
        }
        cbox.addView(input, LinearLayout.LayoutParams(-1, -2))

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(0, dp(2), dp(2), 0)
        }
        // 审批模式选择（点击弹菜单）
        modeBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rippleBg(Color.TRANSPARENT, 999)
            isClickable = true; isFocusable = true
            setOnClickListener { showModeMenu() }
        }
        modeLabel = closeable(text(modeLabels[0], 13f, color(R.color.muted)))
        modeBtn.addView(modeLabel)
        modeBtn.addView(icon(R.drawable.ic_chevron_down, 14, color(R.color.muted)), lp(start = 2))
        toolbar.addView(modeBtn)
        toolbar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        // 中断（停止）圆钮：运行中才显示
        intBtn = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.surface2))
            isClickable = true; isFocusable = true
            visibility = View.GONE
            setOnClickListener { send(JSONObject().put("type", "interrupt")) }
            addView(icon(R.drawable.ic_stop, 14, color(R.color.text)), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        }
        toolbar.addView(intBtn, lp(end = 8, width = 36, height = 36))

        sendIcon = icon(R.drawable.ic_arrow_up, 18, onAccent())
        sendBtn = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.accent))
            isClickable = true; isFocusable = true
            setOnClickListener { sendInput() }
            addView(sendIcon, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        }
        toolbar.addView(sendBtn, lp(width = 36, height = 36))
        cbox.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        footer.addView(cbox, LinearLayout.LayoutParams(-1, -2))
        footerWrap.addView(footer, fplp(chatW + 16, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0))
        col.addView(footerWrap, LinearLayout.LayoutParams(-1, -2))
        return col
    }

    /** 审批模式弹层：按当前主题自绘的浮层卡片（不用系统 PopupMenu——它按固定深色 Material 主题画，浅色下会弹成黑底）。 */
    private fun showModeMenu() {
        hideOverlay()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(color(R.color.panel), 14, dp(1), color(R.color.border_accent))
            isClickable = true
            setOnClickListener { }
        }
        modes.forEachIndexed { i, m ->
            val selected = m == serverMode
            val danger = m == "bypassPermissions"
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(10), 0)
                background = rippleBg(if (selected) color(R.color.surface2) else Color.TRANSPARENT, 10)
                isClickable = true; isFocusable = true
                setOnClickListener {
                    hideOverlay()
                    send(JSONObject().put("type", "set_permission_mode").put("mode", m))
                    updateModeLabel(m)
                }
            }
            row.addView(closeable(text(modeMenuLabels[i], 14f, if (selected) color(R.color.text) else if (danger) color(R.color.err) else color(R.color.muted), medium = selected)), LinearLayout.LayoutParams(0, -2, 1f))
            if (selected) row.addView(icon(R.drawable.ic_check, 16, color(R.color.accent_bright)), lp(start = 10, width = 16, height = 16))
            card.addView(row, LinearLayout.LayoutParams(-1, dp(42)))
        }
        val menuW = dp(280)
        card.measure(
            View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val locBtn = IntArray(2); modeBtn.getLocationInWindow(locBtn)
        val locRoot = IntArray(2); rootHost.getLocationInWindow(locRoot)
        val margin = dp(8)
        val left = (locBtn[0] - locRoot[0]).coerceIn(margin, maxOf(margin, screenW - menuW - margin))
        val top = maxOf(margin, locBtn[1] - locRoot[1] - card.measuredHeight - dp(6))
        scrim.addView(card, FrameLayout.LayoutParams(menuW, -2, Gravity.TOP or Gravity.START).apply { leftMargin = left; topMargin = top })
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
    }

    // ---------------------------------------------------------------- 连接
    private fun startConnect() {
        val url = urlEdit.text.toString().trim()
        val token = tokenEdit.text.toString().trim()
        if (url.isEmpty() || token.isEmpty()) {
            loginErr.text = "请填写服务器地址和访问令牌"
            return
        }
        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
            loginErr.text = "地址需以 ws:// 开头，例如 ws://192.168.1.5:8787/ws"
            return
        }
        loginErr.text = ""
        currentUrl = url
        currentToken = token
        getSharedPreferences("conn", MODE_PRIVATE).edit().putString("url", url).putString("token", token).apply()
        reconnectAttempts = 0
        wantConnected = true
        openSocket()
    }

    private fun openSocket() {
        ws?.cancel()
        authed = false
        connectBtn.isEnabled = false
        connectBtn.text = "连接中…"
        val req = Request.Builder().url(currentUrl).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "auth").put("token", currentToken).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post { onServerMessage(text) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { if (webSocket === ws) onDisconnected("连接失败: " + (t.message ?: t.javaClass.simpleName)) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (webSocket === ws) onDisconnected("连接已关闭 ($code)") }
            }
        })
    }

    private fun onDisconnected(msg: String) {
        val wasAuthed = authed
        authed = false
        connectBtn.isEnabled = true
        connectBtn.text = "连接"
        if (!wasAuthed && loginErr.text.isNullOrEmpty()) loginErr.text = msg
        updateStatusDot("offline")
        if (wantConnected && (wasAuthed || reconnectAttempts > 0)) {
            reconnectAttempts++
            val delay = minOf(2000L, 500L * reconnectAttempts)
            meta.text = "连接断开，${delay / 1000.0}s 后重连…（第 $reconnectAttempts 次）"
            main.postDelayed({ if (wantConnected) openSocket() }, delay)
        }
    }

    private fun send(obj: JSONObject): Boolean {
        val s = ws ?: return false
        if (!authed) return false
        return s.send(obj.toString())
    }

    // ---------------------------------------------------------------- 收发消息
    private fun sendInput() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        if (!authed) { addSystem("尚未连接"); return }
        input.setText("")
        send(JSONObject().put("type", "user_message").put("text", t))
    }

    private fun goToList() {
        send(JSONObject().put("type", "list_sessions"))
        showScreen("list")
    }

    private fun onServerMessage(raw: String) {
        val ev = try { JSONObject(raw) } catch (e: Exception) { return }
        render(ev)
    }

    private fun render(ev: JSONObject) {
        when (ev.optString("type")) {
            "hello" -> {
                val wasReconnect = wantConnected && reconnectAttempts > 0
                authed = true
                reconnectAttempts = 0
                defaultCwd = ev.optString("default_cwd", ev.optString("cwd", ""))
                serverPlatform = ev.optString("platform", "")
                Prefs.rememberHost(this, currentUrl, currentToken)
                val st = if (ev.optBoolean("busy")) "busy" else "ready"
                updateStatusDot(st)
                updateBusyUi(st)
                // 断线重连后：若之前在会话页/设置页，恢复原页面而不是弹回列表
                when {
                    screen == "chat" && activeSid.isNotEmpty() -> send(JSONObject().put("type", "attach_session").put("session_id", activeSid))
                    screen == "settings" -> renderSettings()
                    else -> showScreen("list")
                }
                if (wasReconnect) main.postDelayed({ if (authed) send(JSONObject().put("type", "list_sessions")) }, 300)
            }
            "sessions" -> {
                if (screen == "list") renderSessions(ev.optJSONArray("items"))
            }
            "attached" -> {
                activeSid = ev.optString("session_id", "")
                activeKind = ev.optString("mode", "")
                clearMessages()
                showScreen("chat")
                val st = if (ev.optBoolean("busy")) "busy" else "ready"
                updateStatusDot(st)
                serverMode = ev.optString("permission_mode", "default")
                if (serverMode.isEmpty()) serverMode = "default"
                modeIndex = modes.indexOf(serverMode).coerceAtLeast(0)
                updateModeLabel(serverMode)
                applySessionMeta(ev.optString("name", ""), ev.optString("cwd", ""), ev.optString("model", ""), ev.optString("env", ""))
                applyComposerState(
                    readonly = ev.optBoolean("readonly", false),
                    live = ev.optBoolean("live", false),
                    writable = if (ev.has("writable")) ev.optBoolean("writable") else !ev.optBoolean("readonly", false),
                    canInterrupt = if (ev.has("can_interrupt")) ev.optBoolean("can_interrupt") else !ev.optBoolean("readonly", false),
                    canSetMode = if (ev.has("can_set_mode")) ev.optBoolean("can_set_mode") else !ev.optBoolean("readonly", false),
                )
                updateBusyUi(st)
                val pending = ev.optJSONArray("pending")
                if (pending != null) for (i in 0 until pending.length()) renderPermission(pending.getJSONObject(i))
            }
            "auth_failed" -> {
                wantConnected = false
                ws?.close(4003, "bad token")
                loginErr.text = "访问令牌错误，请重试"
            }
            "history" -> {
                clearStreaming()
                val items = ev.optJSONArray("items") ?: return
                for (i in 0 until items.length()) {
                    val it = items.getJSONObject(i)
                    val type = it.optString("type")
                    if (type == "permission_request" || type == "permission_resolved" || type == "status" || type == "hello" || type == "history") continue
                    renderHistoryItem(it)
                }
            }
            "session" -> {
                if (ev.optString("session_id").isNotEmpty()) activeSid = ev.optString("session_id")
                applySessionMeta(ev.optString("name", ""), ev.optString("cwd", ""), ev.optString("model", ""), ev.optString("env", ""))
                val pm = ev.optString("permission_mode", "default")
                serverMode = pm.ifEmpty { "default" }
                modeIndex = modes.indexOf(serverMode).coerceAtLeast(0)
                updateModeLabel(serverMode)
            }
            "status" -> {
                val st = ev.optString("state")
                updateStatusDot(st)
                updateBusyUi(st)
                if (st == "exited") { clearStreaming(); addSystem("Claude 进程已退出" + if (ev.has("code")) " (code ${ev.optInt("code")})" else "") }
            }
            "user" -> { clearStreaming(); addBubble(ev.optString("text"), true) }
            "delta" -> onDelta(ev.optString("kind"), ev.optString("text"), live = true)
            "tool_use" -> { clearStreaming(); addToolUse(ev.optString("id"), ev.optString("name"), ev.optString("summary")) }
            "tool_result" -> { addToolResult(ev.optString("tool_use_id"), ev.optBoolean("is_error"), ev.optString("preview"), ev.optBoolean("truncated")) }
            "permission_request" -> renderPermission(ev)
            "permission_resolved" -> resolvePermission(ev.optString("request_id"), ev.optBoolean("allow"), ev.optBoolean("expired"), ev.optBoolean("released"), ev.optBoolean("interrupted"))
            "turn_end" -> { clearStreaming(); onTurnEnd(ev) }
            "notice" -> addSystem(ev.optString("text"))
        }
    }

    private fun applySessionMeta(name: String, cwd: String, model: String, env: String = "") {
        titleText.text = if (name.isNotEmpty()) name else "Claude 会话"
        val m = if (model.isNotEmpty() && model != "null") " · $model" else ""
        val e = if (env.isNotEmpty()) "$env · " else ""
        meta.text = e + shortCwd(cwd) + m
    }

    /** 历史回放：delta 是累积文本而非增量，其他类型与实时相同。 */
    private fun renderHistoryItem(ev: JSONObject) {
        if (ev.optString("type") == "delta") onDelta(ev.optString("kind"), ev.optString("text"), live = false)
        else render(ev)
    }

    private fun onDelta(kind: String, t: String, live: Boolean) {
        if (t.isEmpty()) return
        if (kind == "thinking") {
            if (thinkingMode == "hidden") return   // 设置：不显示思考
            val tv = thinkText ?: run {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
                val bar = View(this).apply { background = rounded(color(R.color.surface3), 1) }
                row.addView(bar, LinearLayout.LayoutParams(dp(2), -1).apply { topMargin = dp(2); bottomMargin = dp(2) })
                val v = text("", 13f, color(R.color.muted))
                row.addView(v, lp(start = 10, width = -2).apply { weight = 1f; width = 0 })
                msgBox.addView(row, lp(top = 4, width = -1))
                thinkRow = row
                thinkText = v
                v
            }
            tv.text = if (live) tv.text.toString() + t else t
            if (thinkingMode != "full") tv.maxLines = 2   // 折叠：只露两行
            scrollBottom()
        } else {
            if (thinkingMode == "collapsed") thinkRow?.visibility = View.GONE   // 正文开始后收起思考块；完整模式保留全文
            val tv = textBubble ?: run {
                val v = text("", 15f, color(R.color.text), selectable = true).apply {
                    setLineSpacing(dpf(3f), 1f)
                }
                msgBox.addView(v, lp(top = 10, bottom = 4, width = -1))
                textBubble = v
                thinkText = null
                thinkRow = null
                v
            }
            tv.text = if (live) tv.text.toString() + t else t
            scrollBottom()
        }
    }

    private fun clearStreaming() {
        textBubble = null
        thinkText = null
        thinkRow = null
    }

    private fun addBubble(s: String, user: Boolean) {
        if (user) {
            val tv = text(s, 15f, color(R.color.text), selectable = true).apply {
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = GradientDrawable().apply {
                    setColor(color(R.color.surface3))
                    val big = dpf(16f); val small = dpf(3f)
                    cornerRadii = floatArrayOf(big, big, small, small, big, big, big, big)
                }
                setLineSpacing(dpf(3f), 1f)
            }
            tv.maxWidth = ((dp(chatW) - dp(40)) * 0.86f).toInt()
            val p = lp(top = 14, bottom = 8)
            p.gravity = Gravity.END
            msgBox.addView(tv, p)
        } else {
            val tv = text(s, 15f, color(R.color.text), selectable = true)
            msgBox.addView(tv, lp(top = 6, width = -1))
        }
        scrollBottom()
    }

    private fun addSystem(s: String, err: Boolean = false) {
        if (s.isEmpty()) return
        val tv = text(s, 12f, if (err) color(R.color.err) else color(R.color.muted)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        msgBox.addView(tv, lp(top = 8, bottom = 4, width = -1))
        scrollBottom()
    }

    private fun toolIcon(name: String): Int {
        val n = name.lowercase()
        return when {
            n in setOf("write", "edit", "multiedit", "notebookedit", "read") || n.startsWith("write") -> R.drawable.ic_pencil
            n == "bash" || n == "shell" || n == "powershell" -> R.drawable.ic_terminal
            n.contains("web") || n.contains("fetch") || n.contains("search") -> R.drawable.ic_globe
            n == "agent" || n == "task" -> R.drawable.ic_list
            n.contains("mcp") || n.endsWith("tool") -> R.drawable.ic_wrench
            else -> R.drawable.ic_file
        }
    }

    private fun addToolUse(id: String, name: String, summary: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(5), 0, dp(5))
        }
        row.addView(icon(toolIcon(name), 15, color(R.color.muted)), lp(end = 8, width = 15, height = 15).apply { topMargin = dp(2) })
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = TextView(this).apply {
            textSize = 13f
            setIncludeFontPadding(false)
            setTextIsSelectable(false)
            val ss = android.text.SpannableStringBuilder()
            val ns = android.text.SpannableString(name)
            ns.setSpan(android.text.style.ForegroundColorSpan(color(R.color.text)), 0, ns.length, 0)
            ns.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, ns.length, 0)
            ss.append(ns)
            if (summary.isNotEmpty()) {
                ss.append("  ")
                val sm = android.text.SpannableString(summary)
                sm.setSpan(android.text.style.ForegroundColorSpan(color(R.color.muted)), 0, sm.length, 0)
                ss.append(sm)
            }
            text = ss
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 1
        }
        inner.addView(head, lp(width = -1))
        val res = text("", 12f, color(R.color.muted)).apply {
            visibility = View.GONE
            setLineSpacing(dpf(2f), 1f)
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        inner.addView(res, lp(top = 2, width = -1))
        row.addView(inner, LinearLayout.LayoutParams(0, -2, 1f))
        if (id.isNotEmpty()) { toolResults[id] = res; toolRows[id] = row }
        msgBox.addView(row, lp(top = 2, width = -1))
        scrollBottom()
        return row
    }

    private fun addToolResult(toolUseId: String, isError: Boolean, preview: String, truncated: Boolean) {
        val res = toolResults[toolUseId] ?: toolResults.values.lastOrNull()
        val line = (if (isError) "✗ " else "✓ ") + preview.replace("\n", " ").take(240) + if (truncated) " …" else ""
        if (res != null) {
            res.text = line
            res.setTextColor(if (isError) color(R.color.err) else color(R.color.muted))
            res.visibility = if (showToolResult || isError) View.VISIBLE else View.GONE
        } else {
            if (showToolResult || isError) addSystem(line, isError)
        }
        scrollBottom()
    }

    // ---------------------------------------------------------------- 权限审批卡片（Paseo 卡片样式）
    private fun newPermCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(color(R.color.panel), 8, dp(1), color(R.color.border))
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    /** 卡片内的操作按钮：surface1 + borderAccent 描边；primary 用前景色文字，其余用 muted。 */
    private fun permBtn(label: String, iconRes: Int, primary: Boolean, onClick: () -> Unit): LinearLayout {
        val fg = if (primary) color(R.color.text) else color(R.color.muted)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(14), 0)
            background = rippleBg(color(R.color.panel), 6, dp(1), color(R.color.border_accent))
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(icon(iconRes, 14, fg))
        row.addView(closeable(text(label, 14f, fg, medium = true)), lp(start = 8))
        return row
    }

    private fun detailBox(detail: String): TextView = text(detail, 12f, color(R.color.muted), mono = true, selectable = true).apply {
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = rounded(color(R.color.bg), 6, dp(1), color(R.color.border))
        maxLines = 8
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(dpf(2f), 1f)
    }

    private fun renderPermission(ev: JSONObject) {
        val id = ev.optString("request_id")
        if (id.isEmpty() || permCards.containsKey(id)) return
        clearStreaming()
        val kind = ev.optString("kind", "tool")
        val card = newPermCard()
        permCards[id] = card
        val actions = FlowLayout(this)
        permActions[id] = actions

        when (kind) {
            "question" -> {
                val questions = ev.optJSONArray("questions") ?: JSONArray()
                QuestionForm(id, questions, actions, ev.optBoolean("can_release", false)).attach(card)
            }
            "plan" -> {
                card.addView(text("计划等待批准", 14f, color(R.color.text), medium = true), lp(width = -1))
                val desc = ev.optString("description", "")
                if (desc.isNotEmpty()) card.addView(text(desc, 14f, color(R.color.muted), selectable = true), lp(top = 4, width = -1))
                val plan = ev.optString("plan", "")
                val planView = text(plan, 13f, color(R.color.text), selectable = true).apply {
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    setLineSpacing(dpf(3f), 1f)
                }
                val sc = tidyScroll(ScrollView(this).apply { addView(planView, ViewGroup.LayoutParams(-1, -2)) })
                val box = FrameLayout(this).apply {
                    background = rounded(color(R.color.bg), 6, dp(1), color(R.color.border))
                    addView(sc, FrameLayout.LayoutParams(-1, -2))
                }
                card.addView(box, lp(top = 8, width = -1).apply { height = minOf(dp(240), maxOf(dp(60), planView.lineCount * dp(18) + dp(16))) })
                actions.addView(permBtn("批准并开始执行", R.drawable.ic_check, true) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true))
                }, lp(height = 38))
                actions.addView(permBtn("拒绝", R.drawable.ic_x, false) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", false))
                }, lp(start = 8, height = 38))
                if (ev.optBoolean("can_release", false)) {
                    actions.addView(permBtn("桌面端处理", R.drawable.ic_chevron_right, false) {
                        send(JSONObject().put("type", "permission_release").put("request_id", id))
                    }, lp(start = 8, height = 38))
                }
                card.addView(actions, lp(top = 10))
            }
            else -> {
                card.addView(text(ev.optString("tool_name", "请求执行"), 14f, color(R.color.text), medium = true), lp(width = -1))
                val desc = ev.optString("description", "")
                val sum = ev.optString("summary", "")
                val line = (if (desc.isNotEmpty()) "$desc\n" else "") + sum
                if (line.isNotBlank()) card.addView(text(line, 14f, color(R.color.muted), selectable = true), lp(top = 4, width = -1))
                val detail = ev.optString("detail", "")
                if (detail.isNotEmpty()) card.addView(detailBox(detail), lp(top = 8, width = -1))
                actions.addView(permBtn("允许", R.drawable.ic_check, true) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true))
                }, lp(height = 38))
                if (ev.optBoolean("has_suggestions", false)) {
                    actions.addView(permBtn("始终允许", R.drawable.ic_check, false) {
                        send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true).put("use_suggestions", true))
                    }, lp(start = 8, height = 38))
                }
                actions.addView(permBtn("拒绝", R.drawable.ic_x, false) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", false))
                }, lp(start = 8, height = 38))
                if (ev.optBoolean("can_release", false)) {
                    actions.addView(permBtn("桌面端处理", R.drawable.ic_chevron_right, false) {
                        send(JSONObject().put("type", "permission_release").put("request_id", id))
                    }, lp(start = 8, height = 38))
                }
                card.addView(actions, lp(top = 10))
            }
        }
        msgBox.addView(card, lp(top = 10, bottom = 6, width = -1))
        scrollBottom()
    }

    /** Paseo 风格问答卡：多问题用标签页切换，选项是单选/复选行，"其他"是文本输入框。 */
    private inner class QuestionForm(private val requestId: String, private val questions: JSONArray, private val actions: FlowLayout, private val canRelease: Boolean = false) {
        private val qList = ArrayList<JSONObject>()
        private val sel = ArrayList<HashSet<String>>()
        private val other = ArrayList<String>()
        private var active = 0
        private lateinit var navRow: LinearLayout
        private lateinit var body: LinearLayout
        private lateinit var submitBtn: LinearLayout
        private var done = false

        init {
            for (i in 0 until questions.length()) {
                qList.add(questions.getJSONObject(i)); sel.add(HashSet()); other.add("")
            }
        }

        fun attach(card: LinearLayout) {
            navRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                visibility = if (qList.size > 1) View.VISIBLE else View.GONE
            }
            body = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            card.addView(navRow, lp(width = -1))
            card.addView(body, lp(top = 2, width = -1))
            submitBtn = permBtn("提交回答", R.drawable.ic_check, true) { submit() }
            actions.addView(permBtn("跳过", R.drawable.ic_x, false) {
                if (!done) { done = true; send(JSONObject().put("type", "permission_response").put("request_id", requestId).put("allow", false)) }
            }, lp(height = 38))
            actions.addView(submitBtn, lp(start = 8, height = 38))
            if (canRelease) {
                actions.addView(permBtn("桌面端处理", R.drawable.ic_chevron_right, false) {
                    if (!done) { done = true; send(JSONObject().put("type", "permission_release").put("request_id", requestId)) }
                }, lp(start = 8, height = 38))
            }
            card.addView(actions, lp(top = 10))
            draw()
        }

        private fun isAnswered(i: Int): Boolean = sel[i].isNotEmpty() || other[i].trim().isNotEmpty()

        private fun drawNav() {
            navRow.removeAllViews()
            if (qList.size <= 1) return
            for (i in qList.indices) {
                val q = qList[i]
                val chip = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(4), dp(10), dp(4))
                    background = rippleBg(if (i == active) color(R.color.surface2) else color(R.color.panel), 6, dp(1), if (i == active) color(R.color.border_focus) else color(R.color.border_accent))
                    isClickable = true; isFocusable = true
                    setOnClickListener { active = i; draw() }
                }
                if (isAnswered(i)) chip.addView(icon(R.drawable.ic_check, 12, if (i == active) color(R.color.text) else color(R.color.muted)), lp(end = 4, width = 12, height = 12))
                chip.addView(closeable(text(q.optString("header", "问题 ${i + 1}"), 13f, if (i == active) color(R.color.text) else color(R.color.muted), medium = true)))
                navRow.addView(chip, lp(end = 6, top = 4))
            }
        }

        private fun updateSubmit() {
            val all = qList.indices.all { isAnswered(it) } && !done
            submitBtn.alpha = if (all) 1f else 0.5f
            submitBtn.isEnabled = all
        }

        private fun draw() {
            drawNav()
            body.removeAllViews()
            if (qList.isEmpty()) return
            val q = qList[active]
            val multi = q.optBoolean("multiSelect", false)
            val qText = q.optString("question", "")
            body.addView(text(qText, 14f, color(R.color.text), selectable = true), lp(top = 6, bottom = 4, width = -1))

            val opts = q.optJSONArray("options") ?: JSONArray()
            for (oi in 0 until opts.length()) {
                val o = opts.getJSONObject(oi)
                val label = o.optString("label", "")
                val desc = o.optString("description", "")
                val selected = sel[active].contains(label)
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = rippleBg(if (selected) color(R.color.surface2) else Color.TRANSPARENT, 6)
                    isClickable = true; isFocusable = true
                    setOnClickListener {
                        if (multi) { if (selected) sel[active].remove(label) else sel[active].add(label) }
                        else {
                            if (selected) sel[active].clear()
                            else { sel[active].clear(); sel[active].add(label); other[active] = "" }
                        }
                        draw()
                    }
                }
                val ind = FrameLayout(this@MainActivity)
                val bgd = GradientDrawable().apply {
                    if (multi) { shape = GradientDrawable.RECTANGLE; cornerRadius = dpf(4f) } else shape = GradientDrawable.OVAL
                    when {
                        selected && multi -> { setColor(color(R.color.accent)); setStroke(dp(1), color(R.color.accent)) }
                        selected -> { setColor(Color.TRANSPARENT); setStroke(dp(1), color(R.color.accent_bright)) }
                        else -> { setColor(Color.TRANSPARENT); setStroke(dp(1), color(R.color.extra_muted)) }
                    }
                }
                ind.background = bgd
                if (selected && multi) ind.addView(icon(R.drawable.ic_check, 12, onAccent()), FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER))
                else if (selected) ind.addView(View(this@MainActivity).apply { background = oval(color(R.color.accent_bright)) }, FrameLayout.LayoutParams(dp(8), dp(8), Gravity.CENTER))
                row.addView(ind, lp(end = 10, width = 18, height = 18).apply { topMargin = dp(2) })
                val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                col.addView(closeable(text(label, 14f, if (selected) color(R.color.text) else color(R.color.muted), selectable = true)))
                if (desc.isNotEmpty()) col.addView(closeable(text(desc, 12f, color(R.color.muted), selectable = true)), lp(top = 2))
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                body.addView(row, lp(width = -1))
            }

            val otherEdit = EditText(this@MainActivity).apply {
                hint = if (opts.length() > 0) "其他回答（可选）" else "输入回答…"
                setHintTextColor(color(R.color.extra_muted))
                setTextColor(color(R.color.text))
                textSize = 14f
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = rounded(color(R.color.surface2), 10, dp(1), Color.TRANSPARENT)
                setOnFocusChangeListener { _, has ->
                    background = rounded(color(R.color.surface2), 10, dp(1), if (has) color(R.color.border_focus) else Color.TRANSPARENT)
                }
                tintInput(this)
                setText(other[active])
                setSelection(text.length)
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) {
                        val t = s?.toString().orEmpty()
                        other[active] = t
                        if (!multi && t.trim().isNotEmpty() && sel[active].isNotEmpty()) {
                            sel[active].clear()
                            // 重新绘制选项行（保留焦点在输入框上）
                            val pos = active
                            body.post { if (pos == active) redrawOptionsKeepFocus() }
                        }
                        drawNav(); updateSubmit()
                    }
                })
            }
            body.addView(otherEdit, lp(top = 8, width = -1))
            updateSubmit()
        }

        private fun redrawOptionsKeepFocus() {
            val q = qList.getOrNull(active) ?: return
            val opts = q.optJSONArray("options") ?: return
            for (oi in 0 until opts.length()) {
                val label = opts.getJSONObject(oi).optString("label", "")
                // 该行是 body 的第 2 + oi 个子 View
                val row = body.getChildAt(2 + oi) as? LinearLayout ?: continue
                val ind = row.getChildAt(0) as? FrameLayout ?: continue
                val selected = sel[active].contains(label)
                val multi = q.optBoolean("multiSelect", false)
                val bgd = GradientDrawable().apply {
                    if (multi) { shape = GradientDrawable.RECTANGLE; cornerRadius = dpf(4f) } else shape = GradientDrawable.OVAL
                    if (selected) { setColor(Color.TRANSPARENT); setStroke(dp(1), color(R.color.accent_bright)) }
                    else { setColor(Color.TRANSPARENT); setStroke(dp(1), color(R.color.extra_muted)) }
                }
                ind.background = bgd
                ind.removeAllViews()
                if (selected && !multi) ind.addView(View(this@MainActivity).apply { background = oval(color(R.color.accent_bright)) }, FrameLayout.LayoutParams(dp(8), dp(8), Gravity.CENTER))
                row.background = rippleBg(if (selected) color(R.color.surface2) else Color.TRANSPARENT, 6)
                val col = row.getChildAt(1) as? LinearLayout ?: continue
                (col.getChildAt(0) as? TextView)?.setTextColor(if (selected) color(R.color.text) else color(R.color.muted))
            }
        }

        private fun submit() {
            if (done) return
            if (qList.indices.any { !isAnswered(it) }) { addSystem("还有问题未回答"); return }
            val answers = JSONObject()
            for (i in qList.indices) {
                val qText = qList[i].optString("question", "")
                val v = if (sel[i].isNotEmpty()) sel[i].joinToString(", ") else other[i].trim()
                answers.put(qText, v)
            }
            done = true
            updateSubmit()
            send(JSONObject().put("type", "permission_response").put("request_id", requestId).put("allow", true).put("answers", answers))
        }
    }

    private fun resolvePermission(id: String, allow: Boolean, expired: Boolean, released: Boolean = false, interrupted: Boolean = false) {
        val card = permCards[id] ?: return
        val actions = permActions[id] ?: return
        val label = text(
            when {
                interrupted -> "已中断"
                released -> "已转交桌面端处理"
                expired -> "已过期（进程退出）"
                allow -> "✓ 已允许"
                else -> "✗ 已拒绝"
            },
            13f, color(R.color.muted), medium = true
        )
        val idx = card.indexOfChild(actions)
        if (idx >= 0) {
            card.removeView(actions)
            card.addView(label, idx, lp(top = 10))
            permActions.remove(id)
        }
    }

    private fun onTurnEnd(ev: JSONObject) {
        if (!showMeta) {
            if (ev.optBoolean("is_error")) {
                val r = ev.optString("result")
                addSystem(if (r.isNotEmpty()) "错误: " + r.take(300) else "本轮出错", err = true)
            }
            return
        }
        val parts = ArrayList<String>()
        if (!ev.isNull("duration_ms")) parts.add("用时 ${String.format("%.1fs", ev.optDouble("duration_ms") / 1000.0)}")
        if (!ev.isNull("cost_usd")) parts.add(String.format("\$%.4f", ev.optDouble("cost_usd")))
        if (ev.isNull("duration_ms") && ev.isNull("cost_usd") && !ev.optBoolean("is_error")) parts.add("本轮结束")
        if (ev.optBoolean("is_error")) {
            parts.add("错误")
            val r = ev.optString("result")
            if (r.isNotEmpty()) addSystem("错误: " + r.take(300), err = true)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(4)) }
        row.addView(icon(R.drawable.ic_spark, 13, if (ev.optBoolean("is_error")) color(R.color.err) else color(R.color.muted)), lp(end = 6, width = 13, height = 13))
        row.addView(closeable(text(parts.joinToString(" · "), 12f, if (ev.optBoolean("is_error")) color(R.color.err) else color(R.color.muted))))
        msgBox.addView(row, lp(width = -1))
        scrollBottom()
    }

    // ---------------------------------------------------------------- 会话列表
    private fun renderSessions(items: JSONArray?) {
        sessionsBox.removeAllViews()
        if (items == null || items.length() == 0) {
            sessionsBox.addView(text("没有找到会话", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        var i = 0
        while (i < items.length()) {
            val live = items.getJSONObject(i).optBoolean("live", false)
            var j = i
            while (j < items.length() && items.getJSONObject(j).optBoolean("live", false) == live) j++
            // 分组标题
            val gh = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(16), dp(6), dp(6))
            }
            gh.addView(icon(if (live) R.drawable.ic_power else R.drawable.ic_clock, 14, color(R.color.muted)), lp(end = 8, width = 14, height = 14))
            gh.addView(closeable(text(if (live) "正在运行" else "历史会话", 13f, color(R.color.muted), medium = true)))
            gh.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            gh.addView(closeable(text("${j - i}", 12f, color(R.color.extra_muted))))
            sessionsBox.addView(gh, lp(width = -1))
            for (k in i until j) sessionsBox.addView(buildSessionRow(items.getJSONObject(k)), lp(width = -1))
            i = j
        }
    }

    private fun buildSessionRow(it: JSONObject): View {
        val sid = it.optString("session_id")
        val owner = it.optString("owner", "history")
        val live = it.optBoolean("live", false)
        val status = it.optString("status", "")
        val busy = status == "busy"
        val isRemote = owner == "remote"
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(6), dp(10))
            background = rippleBg(Color.TRANSPARENT, 12)
            isClickable = true; isFocusable = true
            setOnClickListener { send(JSONObject().put("type", "attach_session").put("session_id", sid)) }
        }
        // 字形 + 状态角标
        val glyph = FrameLayout(this)
        val glyphTint = when {
            isRemote -> color(R.color.accent_bright)
            busy -> color(R.color.dot_running)
            else -> color(R.color.muted)
        }
        val glyphRes = when {
            isRemote || owner == "desktop" -> R.drawable.ic_spark
            live -> R.drawable.ic_terminal
            else -> R.drawable.ic_clock
        }
        glyph.addView(icon(glyphRes, 18, glyphTint), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        if (live) {
            val dotColor = when { busy -> color(R.color.dot_running); isRemote -> color(R.color.accent_bright); else -> color(R.color.dot_success) }
            glyph.addView(View(this).apply { background = oval(dotColor, dp(1) + 1, color(R.color.bg)) }, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.BOTTOM or Gravity.END))
        }
        val glyphWrap = FrameLayout(this).apply {
            background = rounded(color(R.color.surface2), 9)
            addView(glyph, FrameLayout.LayoutParams(-1, -1))
        }
        row.addView(glyphWrap, lp(width = 32, height = 32))

        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val name = it.optString("name", "")
        val env = it.optString("env", "")
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        nameRow.addView(closeable(text(if (name.isNotEmpty()) name else "会话 " + sid.take(8), 15f, color(R.color.text))).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (env.isNotEmpty()) {
            nameRow.addView(text(env, 11f, color(R.color.accent_bright), medium = true).apply {
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = rounded(color(R.color.surface2), 6, dp(1), color(R.color.border_accent))
            }, lp(start = 6, width = -2))
        }
        main.addView(nameRow, lp(width = -1))
        val subParts = ArrayList<String>()
        subParts.add(shortCwd(it.optString("cwd", "")))
        if (!live && it.optLong("updated_at", 0) > 0) subParts.add(ago(it.optLong("updated_at", 0)))
        if (live) subParts.add(if (isRemote) (if (busy) "手机控制中 · 运行" else "手机控制中") else (if (busy) "运行中" else "空闲"))
        main.addView(closeable(text(subParts.joinToString(" · "), 12f, color(R.color.muted))).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        }, lp(top = 2, width = -1))
        row.addView(main, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })

        if (live && !isRemote) {
            val pill = text("续接", 13f, color(R.color.text), medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                background = rippleBg(color(R.color.surface2), 999, dp(1), color(R.color.border_accent))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    send(JSONObject().put("type", "attach_session").put("session_id", sid).put("fork", true))
                }
            }
            row.addView(pill, lp(start = 8, width = -2, height = 30))
        } else {
            row.addView(icon(R.drawable.ic_chevron_right, 16, color(R.color.extra_muted)), lp(start = 4, end = 4, width = 16, height = 16))
        }
        return row
    }

    /** 新建会话对话框：按当前主题自绘的居中卡片（不用系统 AlertDialog，避免浅色主题下弹成黑底）。 */
    private fun showNewSessionDialog() {
        hideOverlay()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true
            setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border_accent))
            isClickable = true
            setOnClickListener { }
        }
        card.addView(text("新建会话", 17f, color(R.color.text), medium = true), lp(width = -1))
        card.addView(closeable(text("在指定工作目录启动一个由手机控制的新会话", 12f, color(R.color.muted))), lp(top = 4, width = -1))
        val edit = EditText(this).apply {
            hint = "工作目录，例如 E:\\project"
            setHintTextColor(color(R.color.extra_muted))
            setTextColor(color(R.color.text))
            textSize = 15f
            isSingleLine = true
            setText(defaultCwd)
            setSelection(text.length)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(color(R.color.surface2), 12, dp(1), Color.TRANSPARENT)
            setOnFocusChangeListener { _, has ->
                background = rounded(color(R.color.surface2), 12, dp(1), if (has) color(R.color.border_focus) else Color.TRANSPARENT)
            }
            tintInput(this)
        }
        card.addView(edit, lp(top = 14, width = -1))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val cancel = text("取消", 14f, color(R.color.text), medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            background = rippleBg(color(R.color.surface2), 12)
            isClickable = true; isFocusable = true
            setOnClickListener { hideOverlay() }
        }
        val ok = text("开始", 14f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), 0, dp(18), 0)
            background = rippleBg(color(R.color.accent), 12)
            isClickable = true; isFocusable = true
            setOnClickListener {
                val cwd = edit.text.toString().trim()
                hideOverlay()
                send(JSONObject().put("type", "new_session").put("cwd", cwd))
            }
        }
        actions.addView(cancel, lp(height = 38, width = -2))
        actions.addView(ok, lp(start = 8, height = 38, width = -2))
        card.addView(actions, lp(top = 16, width = -1))

        val cardW = minOf(screenW - dp(48), dp(420))
        scrim.addView(card, FrameLayout.LayoutParams(cardW, -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        edit.requestFocus()
        edit.post {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // ---------------------------------------------------------------- 设置页
    private fun openSettings() {
        if (screen != "settings" && screen != "login") settingsReturnScreen = screen
        renderSettings()
        showScreen("settings")
    }

    private fun closeSettings() {
        showScreen(settingsReturnScreen)
        if (settingsReturnScreen == "list") send(JSONObject().put("type", "list_sessions"))
    }

    private fun settingsCard(title: String, build: (LinearLayout) -> Unit): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(closeable(text(title, 12f, color(R.color.muted), medium = true)), lp(start = 8, bottom = 6))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.panel), 12, dp(1), color(R.color.border))
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        build(card)
        col.addView(card, lp(width = -1))
        return col
    }

    private fun divider(): View = View(this).apply { setBackgroundColor(color(R.color.border)) }

    private fun toggleRow(label: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(closeable(text(label, 15f, color(R.color.text))))
        if (hint.isNotEmpty()) col.addView(closeable(text(hint, 12f, color(R.color.muted))), lp(top = 3))
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) })
        val sw = FrameLayout(this).apply {
            background = oval(if (checked) color(R.color.accent) else color(R.color.surface3))
            isClickable = true; isFocusable = true
            addView(View(this@MainActivity).apply { background = oval(if (checked) palette.accentForeground else color(R.color.muted)) }, FrameLayout.LayoutParams(dp(20), dp(20), if (checked) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = dp(3); rightMargin = dp(3) })
            setOnClickListener { onChange(!checked) }
        }
        row.addView(sw, lp(width = 46, height = 26))
        return row
    }

    /** 分段选择器：一组互斥选项（如 完整 / 折叠 / 隐藏）。 */
    private fun segmented(label: String, hint: String, options: List<Pair<String, String>>, current: String, onSelect: (String) -> Unit): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12)) }
        col.addView(closeable(text(label, 15f, color(R.color.text))))
        if (hint.isNotEmpty()) col.addView(closeable(text(hint, 12f, color(R.color.muted))), lp(top = 3))
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = rounded(color(R.color.surface2), 10)
        }
        for ((value, textLabel) in options) {
            val active = value == current
            val b = text(textLabel, 13f, if (active) color(R.color.text) else color(R.color.muted), medium = active).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = if (active) rounded(color(R.color.surface3), 8) else rippleBg(Color.TRANSPARENT, 8)
                isClickable = true; isFocusable = true
                setOnClickListener { onSelect(value) }
            }
            seg.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (value != options.first().first) leftMargin = dp(4) })
        }
        col.addView(seg, lp(top = 10, width = -1))
        return col
    }

    /** 主题选择磁贴：两列网格，每个磁贴用该主题自己的令牌画一张迷你预览。 */
    private fun themeTile(t: ThemePalette): LinearLayout {
        val selected = t.id == palette.id
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = if (selected) rounded(color(R.color.surface2), 10, dp(1), color(R.color.accent_bright)) else rippleBg(Color.TRANSPARENT, 10, dp(1), color(R.color.border))
            isClickable = true; isFocusable = true
            setOnClickListener {
                Prefs.settings(this@MainActivity).edit().putString(Prefs.THEME, t.id).apply()
                rebuildUi()
            }
        }
        // 预览：侧栏 + 主区域（标题行 + 用户气泡 + 助手文本行 + 发送圆钮）
        val preview = FrameLayout(this).apply {
            background = rounded(t.surface0, 8, dp(1), t.border)
            clipToOutline = false
        }
        preview.addView(View(this).apply { background = rounded(t.sidebar, 6) }, FrameLayout.LayoutParams(dp(26), -1, Gravity.START).apply { setMargins(dp(4), dp(4), 0, dp(4)) })
        preview.addView(View(this).apply { background = rounded(t.foregroundMuted, 2) }, FrameLayout.LayoutParams(dp(34), dp(4), Gravity.TOP or Gravity.START).apply { setMargins(dp(38), dp(10), 0, 0) })
        preview.addView(View(this).apply { background = rounded(t.surface3, 4) }, FrameLayout.LayoutParams(dp(48), dp(12), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(20), dp(8), 0) })
        preview.addView(View(this).apply { background = rounded(t.foregroundExtraMuted, 2) }, FrameLayout.LayoutParams(dp(64), dp(4), Gravity.TOP or Gravity.START).apply { setMargins(dp(38), dp(38), 0, 0) })
        preview.addView(View(this).apply { background = rounded(t.foregroundExtraMuted, 2) }, FrameLayout.LayoutParams(dp(44), dp(4), Gravity.TOP or Gravity.START).apply { setMargins(dp(38), dp(46), 0, 0) })
        preview.addView(View(this).apply { background = oval(t.accent) }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
        tile.addView(preview, lp(width = -1, height = 64))
        val labelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(8), dp(2), dp(2)) }
        labelRow.addView(closeable(text(t.label, 13f, if (selected) color(R.color.text) else color(R.color.muted), medium = selected)), LinearLayout.LayoutParams(0, -2, 1f))
        if (selected) labelRow.addView(icon(R.drawable.ic_check, 14, color(R.color.accent_bright)))
        tile.addView(labelRow, lp(width = -1))
        return tile
    }

    private fun renderSettings() {
        settingsHost.removeAllViews()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 顶栏
        val headerWrap = FrameLayout(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
        }
        header.addView(iconBtn(R.drawable.ic_back, color(R.color.text)) { closeSettings() })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(closeable(text("设置", 17f, color(R.color.text), medium = true)), lp(start = 8))
        titleCol.addView(closeable(text("外观 · 主题 · 对话显示 · 主机", 12f, color(R.color.muted))), lp(start = 8, top = 2))
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        headerWrap.addView(header, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 6, start = 4))
        col.addView(headerWrap, LinearLayout.LayoutParams(-1, dp(58)))

        val scroll = tidyScroll(ScrollView(this).apply { isFillViewport = true })
        val frame = FrameLayout(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(28))
        }

        // ---- 外观 ----
        body.addView(settingsCard("外观 · 主题") { card ->
            val rowWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
            }
            rowWrap.addView(closeable(text("主题", 15f, color(R.color.text))), lp(bottom = 2))
            rowWrap.addView(closeable(text("参考 Paseo 与 Claude 桌面端的配色（深色为主，含浅色）", 12f, color(R.color.muted))))
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val tiles = ThemePalette.ALL
            var i = 0
            while (i < tiles.size) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0..1) {
                    if (i + c < tiles.size) {
                        r.addView(themeTile(tiles[i + c]), LinearLayout.LayoutParams(0, -2, 1f).apply { if (c == 1) leftMargin = dp(8) })
                    } else {
                        r.addView(View(this), LinearLayout.LayoutParams(0, -2, 1f))
                    }
                }
                grid.addView(r, lp(top = 10, width = -1))
                i += 2
            }
            rowWrap.addView(grid, lp(width = -1))
            card.addView(rowWrap, lp(width = -1))
        }, lp(bottom = 18, width = -1))

        // ---- 对话 ----
        val sp = Prefs.settings(this)
        body.addView(settingsCard("对话显示") { card ->
            card.addView(segmented(
                "显示思考过程", "Claude 的思考（reasoning）内容显示到什么程度",
                listOf("full" to "完整", "collapsed" to "折叠", "hidden" to "隐藏"),
                thinkingMode,
            ) { v ->
                thinkingMode = v
                sp.edit().putString(Prefs.THINKING, v).apply()
                renderSettings()
            }, lp(width = -1))
            card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
            card.addView(toggleRow("显示每轮用时与费用", "每轮回答结束后显示用时和花费", showMeta) { v ->
                showMeta = v
                sp.edit().putBoolean(Prefs.SHOW_META, v).apply()
                renderSettings()
            }, lp(width = -1))
            card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
            card.addView(toggleRow("显示工具结果摘要", "在工具调用行下方显示结果预览", showToolResult) { v ->
                showToolResult = v
                sp.edit().putBoolean(Prefs.SHOW_TOOL_RESULT, v).apply()
                renderSettings()
            }, lp(width = -1))
        }, lp(bottom = 18, width = -1))

        // ---- 主机 ----
        body.addView(settingsCard("主机") { card ->
            val cur = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12)) }
            cur.addView(closeable(text("当前连接", 15f, color(R.color.text))))
            val urlNow = if (authed) currentUrl else getSharedPreferences("conn", MODE_PRIVATE).getString("url", "") ?: ""
            val hostLine = if (urlNow.isNotEmpty()) urlNow else "未连接"
            cur.addView(closeable(text(hostLine + if (authed && serverPlatform.isNotEmpty()) "  ·  " + platformLabel(serverPlatform) else "", 12f, color(R.color.muted), selectable = true)), lp(top = 3))
            cur.addView(closeable(text("服务端可以是 Windows 或 Debian/Linux：桌面端装一次插件（node plugin/install.mjs）后随桌面端自动运行；也可手动 node server.js --port 8787 --token <令牌>，手机填 ws://<主机IP>:8787/ws", 12f, color(R.color.extra_muted))), lp(top = 6))
            card.addView(cur, lp(width = -1))

            val hosts = Prefs.loadHosts(this)
            if (hosts.length() > 0) {
                card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
                val hl = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(4)) }
                hl.addView(closeable(text("已保存的主机（点按切换）", 12f, color(R.color.muted), medium = true)))
                card.addView(hl, lp(width = -1))
                for (i in 0 until hosts.length()) {
                    val h = hosts.optJSONObject(i) ?: continue
                    val hUrl = h.optString("url"); val hTok = h.optString("token"); val hName = h.optString("name", hUrl)
                    val isCur = authed && hUrl == currentUrl && hTok == currentToken
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(4), dp(10))
                        background = rippleBg(Color.TRANSPARENT, 8)
                        isClickable = true; isFocusable = true
                        setOnClickListener { connectToHost(hUrl, hTok) }
                    }
                    row.addView(icon(if (hName == "本机") R.drawable.ic_power else R.drawable.ic_server, 16, if (isCur) color(R.color.accent_bright) else color(R.color.muted)), lp(end = 10, width = 16, height = 16))
                    val hc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    hc.addView(closeable(text(hName + (if (isCur) "  · 当前" else ""), 14f, color(R.color.text), medium = true)), lp(width = -1))
                    hc.addView(closeable(text(hUrl, 12f, color(R.color.muted), selectable = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, lp(top = 2, width = -1))
                    row.addView(hc, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(iconBtn(R.drawable.ic_trash, color(R.color.muted), size = 34, iconSize = 16) {
                        val arr = Prefs.loadHosts(this@MainActivity)
                        val next = JSONArray()
                        for (j in 0 until arr.length()) {
                            val o = arr.optJSONObject(j) ?: continue
                            if (o.optString("url") == hUrl && o.optString("token") == hTok) continue
                            next.put(o)
                        }
                        Prefs.saveHosts(this@MainActivity, next)
                        renderSettings()
                    })
                    card.addView(row, lp(width = -1))
                }
            }
        }, lp(bottom = 18, width = -1))

        // ---- 关于 ----
        body.addView(settingsCard("关于") { card ->
            val ab = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12)) }
            ab.addView(closeable(text("Claude 远程 v0.4.0", 15f, color(R.color.text), medium = true)))
            ab.addView(closeable(text("手机端 → 桥接服务（server.js）→ Claude Code / Claude 桌面端。真同步：消息、审批、中断直接作用于桌面端原会话；续接副本由手机完全控制。", 12f, color(R.color.muted))), lp(top = 4))
            card.addView(ab, lp(width = -1))
        }, lp(bottom = 8, width = -1))

        frame.addView(body, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0, start = 0, end = 0))
        scroll.addView(frame, ViewGroup.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        settingsHost.addView(col, FrameLayout.LayoutParams(-1, -1))
    }

    private fun platformLabel(p: String): String = when (p) {
        "win32" -> "Windows"
        "linux" -> "Linux / Debian"
        "darwin" -> "macOS"
        else -> p
    }

    private fun connectToHost(url: String, token: String) {
        urlEdit.setText(url)
        tokenEdit.setText(token)
        showScreen("login")
        startConnect()
    }

    private fun ago(ms: Long): String {
        val d = System.currentTimeMillis() - ms
        return when {
            d < 60_000 -> "刚刚"
            d < 3_600_000 -> "${d / 60_000} 分钟前"
            d < 86_400_000 -> "${d / 3_600_000} 小时前"
            else -> "${d / 86_400_000} 天前"
        }
    }

    private fun shortCwd(cwd: String): String {
        val parts = cwd.split("\\", "/").filter { it.isNotEmpty() }
        return if (parts.size >= 2) "…/" + parts[parts.size - 2] + "/" + parts.last() else cwd
    }

    /**
     * 输入区的状态由服务端 attached 的三个能力位决定：
     *   readonly 只读镜像（无管道）| live 真同步（可发消息，但中断/模式跟随桌面端）| child 手机控制的子进程（全功能）
     */
    private fun applyComposerState(readonly: Boolean, live: Boolean, writable: Boolean, canInterrupt: Boolean, canSetMode: Boolean) {
        readonlyMode = readonly
        liveMode = live
        writableMode = writable
        canInterruptMode = canInterrupt
        canSetModeMode = canSetMode
        input.isEnabled = writable
        sendBtn.isEnabled = writable
        sendBtn.background = rippleCircle(if (writable) color(R.color.accent) else color(R.color.surface2))
        sendIcon.setColorFilter(if (writable) onAccent() else color(R.color.extra_muted))
        input.hint = when {
            readonly -> "只读镜像：点上方「在手机续接」后在手机输入"
            live -> "输入消息…（真同步到桌面端原会话）"
            else -> "输入消息…"
        }
        modeBtn.visibility = if (canSetMode) View.VISIBLE else View.GONE
        roBar.visibility = if (readonly || live) View.VISIBLE else View.GONE
        if (readonly) {
            roBarText.text = "只读镜像 · 桌面端正在使用此会话"
            roBarBtn.text = "在手机续接（副本）"
        } else if (live) {
            roBarText.text = "真同步 · 消息 / 审批 / 中断作用于桌面端原会话"
            roBarBtn.text = "续接副本"
        }
        updateBusyUi(lastStatus)
    }

    private fun updateBusyUi(state: String) {
        lastStatus = state
        val running = state == "busy" || state == "starting"
        intBtn.visibility = if (running && canInterruptMode) View.VISIBLE else View.GONE
    }

    private fun clearMessages() {
        msgBox.removeAllViews()
        toolResults.clear()
        toolRows.clear()
        permCards.clear()
        permActions.clear()
        clearStreaming()
    }

    private fun updateStatusDot(state: String) {
        val c = when (state) {
            "ready" -> color(R.color.dot_success)
            "busy", "starting" -> color(R.color.dot_running)
            else -> color(R.color.extra_muted)
        }
        dot.background = oval(c)
    }

    private fun updateModeLabel(mode: String) {
        val i = modes.indexOf(mode)
        modeLabel.text = if (i >= 0) modeLabels[i] else mode
    }

    private fun scrollBottom() {
        msgScroll.post { msgScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
