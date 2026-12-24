package com.example.clauderemote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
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
 * Claude 远程控制：通过 WebSocket 连接 PC 上的桥接服务（server.js）。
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
    private var screen = "login"          // login | list | chat
    private var activeSid = ""
    private var activeKind = ""           // mirror | child | none
    private var readonlyMode = false
    private var defaultCwd = ""

    // 登录页
    private lateinit var loginView: LinearLayout
    private lateinit var urlEdit: EditText
    private lateinit var tokenEdit: EditText
    private lateinit var loginErr: TextView
    private lateinit var connectBtn: Button

    // 会话列表页
    private lateinit var listView: LinearLayout
    private lateinit var listDot: TextView
    private lateinit var listMeta: TextView
    private lateinit var sessionsBox: LinearLayout

    // 对话页
    private lateinit var chatView: LinearLayout
    private lateinit var dot: TextView
    private lateinit var titleText: TextView
    private lateinit var meta: TextView
    private lateinit var modeBtn: Button
    private lateinit var intBtn: Button
    private lateinit var roBar: LinearLayout
    private lateinit var msgScroll: ScrollView
    private lateinit var msgBox: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendBtn: Button

    // 流式累积
    private var textBubble: TextView? = null
    private var thinkBubble: TextView? = null
    private val toolViews = HashMap<String, TextView>()
    private val permCards = HashMap<String, LinearLayout>()
    private val permActions = HashMap<String, View>()
    private val modes = listOf("default", "acceptEdits", "plan", "auto")
    private val modeLabels = listOf("审批: 默认", "审批: 接受编辑", "审批: 计划", "审批: 自动判断")
    private var modeIndex = 0
    private var serverMode = "default"

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun color(id: Int): Int = resources.getColor(id, theme)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        val prefs = getSharedPreferences("conn", Context.MODE_PRIVATE)
        urlEdit.setText(prefs.getString("url", ""))
        tokenEdit.setText(prefs.getString("token", ""))
    }

    override fun onDestroy() {
        wantConnected = false
        ws?.close(1000, "bye")
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (screen == "chat") { goToList(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------- UI 构建
    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.setBackgroundColor(color(R.color.bg))
        loginView = buildLogin()
        listView = buildList()
        chatView = buildChat()
        listView.visibility = View.GONE
        chatView.visibility = View.GONE
        root.addView(loginView, FrameLayout.LayoutParams(-1, -1))
        root.addView(listView, FrameLayout.LayoutParams(-1, -1))
        root.addView(chatView, FrameLayout.LayoutParams(-1, -1))
        return root
    }

    private fun showScreen(s: String) {
        screen = s
        loginView.visibility = if (s == "login") View.VISIBLE else View.GONE
        listView.visibility = if (s == "list") View.VISIBLE else View.GONE
        chatView.visibility = if (s == "chat") View.VISIBLE else View.GONE
    }

    private fun buildLogin(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(48), dp(20), dp(20))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        box.addView(text("Claude 远程控制", 24f, color(R.color.accent), bold = true))
        box.addView(text("连接到 PC 上运行的桥接服务（server.js）", 13f, color(R.color.muted)), lp(top = 6, bottom = 24))

        urlEdit = EditText(this).apply {
            hint = "ws://192.168.x.x:8787/ws"
            setHintTextColor(color(R.color.muted))
            setTextColor(color(R.color.text))
            setBackgroundResource(R.drawable.bg_edit)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        box.addView(urlEdit, lp(width = -1))

        tokenEdit = EditText(this).apply {
            hint = "访问令牌（服务端启动时打印）"
            setHintTextColor(color(R.color.muted))
            setTextColor(color(R.color.text))
            setBackgroundResource(R.drawable.bg_edit)
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        box.addView(tokenEdit, lp(top = 12, width = -1))

        connectBtn = Button(this).apply {
            text = "连接"
            setTextColor(Color.WHITE)
            textSize = 16f
            background = GradientDrawable().apply { setColor(color(R.color.accent)); cornerRadius = dp(10).toFloat() }
            setOnClickListener { startConnect() }
        }
        box.addView(connectBtn, lp(top = 20, width = -1, height = 48))

        loginErr = text("", 13f, color(R.color.err)).apply { gravity = Gravity.CENTER }
        box.addView(loginErr, lp(top = 12, width = -1))
        return box
    }

    private fun buildList(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            setBackgroundColor(color(R.color.panel))
        }
        listDot = text("●", 14f, color(R.color.muted))
        header.addView(listDot)
        val tc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tc.addView(text("Claude 远程", 15f, color(R.color.text), bold = true), lp(start = 8))
        listMeta = text("会话列表", 11f, color(R.color.muted)).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        tc.addView(listMeta, lp(start = 8))
        header.addView(tc, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(smallBtn("刷新") { send(JSONObject().put("type", "list_sessions")) })
        header.addView(smallBtn("＋ 新会话") { showNewSessionDialog() }, lp(start = 6))
        col.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this).apply { isFillViewport = true }
        sessionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(12))
        }
        scroll.addView(sessionsBox, ViewGroup.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        return col
    }

    private fun buildChat(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 顶栏
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(color(R.color.panel))
        }
        header.addView(smallBtn("‹ 会话") { goToList() })
        dot = text("●", 14f, color(R.color.muted))
        header.addView(dot, lp(start = 6))
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleText = text("Claude 远程", 15f, color(R.color.text), bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        titleCol.addView(titleText, lp(start = 6))
        meta = text("未连接", 11f, color(R.color.muted)).apply { maxLines = 1; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.START; setTextIsSelectable(false) }
        titleCol.addView(meta, lp(start = 6))
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        modeBtn = smallBtn("审批: 默认") {
            val cur = modes.indexOf(serverMode).let { if (it >= 0) it else modeIndex }
            modeIndex = (cur + 1) % modes.size
            send(JSONObject().put("type", "set_permission_mode").put("mode", modes[modeIndex]))
            updateModeButton(modes[modeIndex])
        }
        header.addView(modeBtn)
        intBtn = smallBtn("中断") { send(JSONObject().put("type", "interrupt")) }
        header.addView(intBtn, lp(start = 6))
        col.addView(header, LinearLayout.LayoutParams(-1, -2))

        // 消息区
        msgScroll = ScrollView(this).apply { isFillViewport = true }
        msgBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        msgScroll.addView(msgBox, ViewGroup.LayoutParams(-1, -2))
        col.addView(msgScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // 只读提示条（镜像桌面会话时显示）
        roBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(8), dp(6))
            setBackgroundColor(color(R.color.panel))
            visibility = View.GONE
        }
        roBar.addView(text("只读镜像 · 桌面端正在使用此会话", 12f, color(R.color.muted)), LinearLayout.LayoutParams(0, -2, 1f))
        roBar.addView(Button(this).apply {
            text = "在手机续接（副本）"
            textSize = 12f
            setTextColor(Color.WHITE)
            isAllCaps = false
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply { setColor(color(R.color.accent)); cornerRadius = dp(8).toFloat() }
            setOnClickListener {
                if (activeSid.isNotEmpty()) send(JSONObject().put("type", "attach_session").put("session_id", activeSid).put("fork", true))
            }
        }, lp(height = 38))
        col.addView(roBar, LinearLayout.LayoutParams(-1, -2))

        // 输入栏
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(color(R.color.panel))
        }
        input = EditText(this).apply {
            hint = "输入消息…"
            setHintTextColor(color(R.color.muted))
            setTextColor(color(R.color.text))
            setBackgroundResource(R.drawable.bg_edit)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5
            minLines = 1
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        footer.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        sendBtn = Button(this).apply {
            text = "发送"
            setTextColor(Color.WHITE)
            textSize = 15f
            background = GradientDrawable().apply { setColor(color(R.color.accent)); cornerRadius = dp(10).toFloat() }
            setOnClickListener { sendInput() }
        }
        footer.addView(sendBtn, lp(start = 8, width = 76, height = 46).apply { gravity = Gravity.BOTTOM })
        col.addView(footer, LinearLayout.LayoutParams(-1, -2))
        return col
    }

    private fun lp(top: Int = 0, bottom: Int = 0, start: Int = 0, width: Int = -2, height: Int = -2): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(if (width > 0) dp(width) else width, if (height > 0) dp(height) else height).apply {
            topMargin = dp(top); bottomMargin = dp(bottom); leftMargin = dp(start)
        }

    private fun text(s: CharSequence, size: Float = 14f, c: Int = color(R.color.text), bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(c)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setTextIsSelectable(true)
        }

    private fun smallBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 11f
            setTextColor(color(R.color.text))
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply { setColor(color(R.color.bg)); setStroke(dp(1), color(R.color.line)); cornerRadius = dp(8).toFloat() }
            setOnClickListener { onClick() }
        }

    private fun solidBtn(label: String, bg: Int, fg: Int = Color.WHITE, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 13f
            setTextColor(fg)
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(8).toFloat() }
            setOnClickListener { onClick() }
        }

    private fun outlineBtn(label: String, c: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 13f
            setTextColor(c)
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            background = GradientDrawable().apply { setColor(color(R.color.bg)); setStroke(dp(1), c); cornerRadius = dp(8).toFloat() }
            setOnClickListener { onClick() }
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
                main.post { onDisconnected("连接失败: " + (t.message ?: t.javaClass.simpleName)) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { onDisconnected("连接已关闭 ($code)") }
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
        if (wantConnected && wasAuthed) {
            reconnectAttempts++
            meta.text = "连接断开，${minOf(2.0, 0.5 * reconnectAttempts)}s 后重连…（第 $reconnectAttempts 次）"
            main.postDelayed({ if (wantConnected) openSocket() }, (minOf(2000L, 500L * reconnectAttempts)))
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
                authed = true
                reconnectAttempts = 0
                defaultCwd = ev.optString("default_cwd", ev.optString("cwd", ""))
                updateStatusDot(if (ev.optBoolean("busy")) "busy" else "ready")
                showScreen("list")
            }
            "sessions" -> {
                if (screen == "list") renderSessions(ev.optJSONArray("items"))
            }
            "attached" -> {
                activeSid = ev.optString("session_id", "")
                activeKind = ev.optString("mode", "")
                clearMessages()
                showScreen("chat")
                updateStatusDot(if (ev.optBoolean("busy")) "busy" else "ready")
                serverMode = ev.optString("permission_mode", "default")
                if (serverMode.isEmpty()) serverMode = "default"
                modeIndex = modes.indexOf(serverMode).coerceAtLeast(0)
                updateModeButton(serverMode)
                applySessionMeta(ev.optString("name", ""), ev.optString("cwd", ""), ev.optString("model", ""))
                val pending = ev.optJSONArray("pending")
                if (pending != null) for (i in 0 until pending.length()) renderPermission(pending.getJSONObject(i))
                applyReadonly(ev.optBoolean("readonly", false))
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
                applySessionMeta(ev.optString("name", ""), ev.optString("cwd", ""), ev.optString("model", ""))
                val pm = ev.optString("permission_mode", "default")
                serverMode = pm.ifEmpty { "default" }
                modeIndex = modes.indexOf(serverMode).coerceAtLeast(0)
                updateModeButton(serverMode)
            }
            "status" -> {
                val st = ev.optString("state")
                updateStatusDot(st)
                if (st == "exited") { clearStreaming(); addSystem("Claude 进程已退出" + if (ev.has("code")) " (code ${ev.optInt("code")})" else "") }
            }
            "user" -> { clearStreaming(); addBubble(ev.optString("text"), true) }
            "delta" -> onDelta(ev.optString("kind"), ev.optString("text"), live = true)
            "tool_use" -> { clearStreaming(); addToolUse(ev.optString("id"), ev.optString("name"), ev.optString("summary")) }
            "tool_result" -> { addToolResult(ev.optString("tool_use_id"), ev.optBoolean("is_error"), ev.optString("preview"), ev.optBoolean("truncated")) }
            "permission_request" -> renderPermission(ev)
            "permission_resolved" -> resolvePermission(ev.optString("request_id"), ev.optBoolean("allow"), ev.optBoolean("expired"))
            "turn_end" -> { clearStreaming(); onTurnEnd(ev) }
            "notice" -> addSystem(ev.optString("text"))
        }
    }

    private fun applySessionMeta(name: String, cwd: String, model: String) {
        titleText.text = if (name.isNotEmpty()) name else "Claude 会话"
        val m = if (model.isNotEmpty() && model != "null") " · $model" else ""
        meta.text = shortCwd(cwd) + m
    }

    /** 历史回放：delta 是累积文本而非增量，其他类型与实时相同。 */
    private fun renderHistoryItem(ev: JSONObject) {
        if (ev.optString("type") == "delta") onDelta(ev.optString("kind"), ev.optString("text"), live = false)
        else render(ev)
    }

    private fun onDelta(kind: String, t: String, live: Boolean) {
        if (t.isEmpty()) return
        if (kind == "thinking") {
            val tv = thinkBubble ?: run {
                val v = text("", 12f, color(R.color.muted)).apply {
                    setPadding(dp(10), dp(4), dp(4), dp(4))
                }
                msgBox.addView(v, lp(top = 4, width = -1))
                thinkBubble = v
                v
            }
            tv.text = if (live) tv.text.toString() + t else t
            scrollBottom()
        } else {
            textBubble?.let { thinkBubble = null; it.visibility = View.VISIBLE }
            val tv = textBubble ?: run {
                val v = text("", 14f, color(R.color.text)).apply {
                    setBackgroundResource(R.drawable.bg_bubble_ai)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                msgBox.addView(v, lp(top = 4, width = -2))
                textBubble = v
                v
            }
            tv.text = if (live) tv.text.toString() + t else t
            scrollBottom()
        }
    }

    private fun clearStreaming() {
        textBubble = null
        thinkBubble = null
    }

    private fun addBubble(s: String, user: Boolean) {
        val tv = text(s, 14f, color(R.color.text)).apply {
            setBackgroundResource(if (user) R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val p = lp(top = 6, width = -2)
        p.gravity = if (user) Gravity.END else Gravity.START
        val maxW = resources.displayMetrics.widthPixels - dp(64)
        tv.maxWidth = maxW
        msgBox.addView(tv, p)
        scrollBottom()
    }

    private fun addSystem(s: String) {
        if (s.isEmpty()) return
        val tv = text(s, 12f, color(R.color.muted)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        msgBox.addView(tv, lp(top = 6, bottom = 2, width = -1))
        scrollBottom()
    }

    private fun addToolUse(id: String, name: String, summary: String) {
        val tv = text("", 13f).apply {
            val prefix = "⚙ $name  "
            setTextColor(color(R.color.accent))
            text = prefix
            append(summary)
            setBackgroundResource(R.drawable.bg_bubble_ai)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        if (id.isNotEmpty()) toolViews[id] = tv
        val p = lp(top = 4, width = -2)
        p.gravity = Gravity.START
        tv.maxWidth = resources.displayMetrics.widthPixels - dp(48)
        msgBox.addView(tv, p)
        scrollBottom()
    }

    private fun addToolResult(toolUseId: String, isError: Boolean, preview: String, truncated: Boolean) {
        val tv = toolViews[toolUseId]
        val line = (if (isError) "  ✗ " else "  ✓ ") + preview.replace("\n", " ").take(240) + if (truncated) " …" else ""
        if (tv != null) {
            tv.text = tv.text.toString() + "\n" + line
            tv.setTextColor(if (isError) color(R.color.err) else color(R.color.muted))
        } else {
            val v = text(line.trim(), 12f, color(R.color.muted)).apply {
                setBackgroundResource(R.drawable.bg_bubble_ai)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                maxWidth = resources.displayMetrics.widthPixels - dp(48)
            }
            val p = lp(top = 2, width = -2); p.gravity = Gravity.START
            msgBox.addView(v, p)
        }
        scrollBottom()
    }

    // ---------------------------------------------------------------- 权限审批卡片
    private fun newPermCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(color(R.color.warn_bg)); setStroke(dp(1), color(R.color.warn)); cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun renderPermission(ev: JSONObject) {
        val id = ev.optString("request_id")
        if (id.isEmpty() || permCards.containsKey(id)) return
        clearStreaming()
        val kind = ev.optString("kind", "tool")
        val card = newPermCard()
        permCards[id] = card
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        permActions[id] = actions

        when (kind) {
            "question" -> {
                card.addView(text("❓ Claude 想问你几个问题", 14f, color(R.color.warn), bold = true), lp(width = -1))
                val questions = ev.optJSONArray("questions") ?: JSONArray()
                val answers = JSONObject()
                val labels = arrayOfNulls<String>(questions.length())
                val submit = solidBtn("提交回答", color(R.color.accent)) {
                    if (labels.any { it == null }) {
                        addSystem("还有问题未回答")
                    } else {
                        val req = JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true).put("answers", answers)
                        send(req)
                    }
                }
                for (qi in 0 until questions.length()) {
                    val q = questions.getJSONObject(qi)
                    val header = q.optString("header", "")
                    val qText = q.optString("question", "")
                    val multi = q.optBoolean("multiSelect", false)
                    if (header.isNotEmpty()) card.addView(text(header, 13f, color(R.color.warn), bold = true), lp(top = 8, width = -1))
                    card.addView(text(qText, 13f, color(R.color.text)), lp(top = 2, width = -1))
                    val opts = q.optJSONArray("options") ?: JSONArray()
                    val chosen = ArrayList<String>()
                    val optButtons = ArrayList<Pair<Button, String>>()
                    for (oi in 0 until opts.length()) {
                        val o = opts.getJSONObject(oi)
                        val label = o.optString("label", "")
                        val desc = o.optString("description", "")
                        val b = outlineBtn(if (desc.isNotEmpty()) "$label · ${desc.take(24)}" else label, color(R.color.line)) {}
                        b.setOnClickListener {
                            if (multi) {
                                if (chosen.contains(label)) chosen.remove(label) else chosen.add(label)
                            } else {
                                chosen.clear(); chosen.add(label)
                            }
                            for ((ob, ol) in optButtons) {
                                val sel = chosen.contains(ol)
                                ob.setTextColor(if (sel) Color.WHITE else color(R.color.text))
                                ob.background = GradientDrawable().apply {
                                    setColor(if (sel) color(R.color.accent) else color(R.color.bg))
                                    setStroke(dp(1), if (sel) color(R.color.accent) else color(R.color.line))
                                    cornerRadius = dp(8).toFloat()
                                }
                            }
                            labels[qi] = chosen.joinToString(", ")
                            if (labels[qi] != null) answers.put(qText, labels[qi])
                        }
                        optButtons.add(b to label)
                        card.addView(b, lp(top = 6, width = -1, height = 40))
                    }
                    // 自由回答（"其他"）
                    val other = EditText(this).apply {
                        hint = "其他回答（可选）"
                        setHintTextColor(color(R.color.muted))
                        setTextColor(color(R.color.text))
                        setBackgroundResource(R.drawable.bg_edit)
                        textSize = 13f
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        addTextChangedListener(object : android.text.TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                            override fun afterTextChanged(s: android.text.Editable?) {
                                val t = s?.toString()?.trim().orEmpty()
                                if (t.isNotEmpty()) { labels[qi] = t; answers.put(qText, t) }
                                else if (chosen.isNotEmpty()) { labels[qi] = chosen.joinToString(", "); answers.put(qText, labels[qi]) }
                                else { labels[qi] = null; answers.remove(qText) }
                            }
                        })
                    }
                    card.addView(other, lp(top = 6, width = -1))
                }
                actions.addView(submit, lp(width = -2, height = 42))
                actions.addView(outlineBtn("跳过", color(R.color.err)) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", false))
                }, lp(start = 10, width = -2, height = 42))
                card.addView(actions, lp(top = 8, width = -2))
            }
            "plan" -> {
                card.addView(text("📋 计划等待批准", 14f, color(R.color.warn), bold = true), lp(width = -1))
                val planView = text(ev.optString("plan", ""), 12f, color(R.color.text)).apply {
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setBackgroundColor(color(R.color.bg))
                }
                card.addView(planView, lp(top = 6, width = -1))
                actions.addView(solidBtn("批准并开始执行", color(R.color.accent)) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true))
                }, lp(width = -2, height = 42))
                actions.addView(outlineBtn("拒绝", color(R.color.err)) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", false))
                }, lp(start = 10, width = -2, height = 42))
                card.addView(actions, lp(top = 8, width = -2))
            }
            else -> {
                card.addView(text("⚠ 请求执行: ${ev.optString("tool_name")}", 14f, color(R.color.warn), bold = true), lp(width = -1))
                val desc = ev.optString("description", "")
                val sum = ev.optString("summary", "")
                card.addView(text((if (desc.isNotEmpty()) "$desc — " else "") + sum, 13f, color(R.color.text)), lp(top = 4, width = -1))
                val detail = ev.optString("detail", "")
                if (detail.isNotEmpty()) {
                    card.addView(text(detail, 11f, color(R.color.muted)).apply { maxLines = 8 }, lp(top = 4, width = -1))
                }
                actions.addView(solidBtn("允许", color(R.color.accent)) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true))
                }, lp(width = -2, height = 42))
                if (ev.optBoolean("has_suggestions", false)) {
                    actions.addView(solidBtn("始终允许", color(R.color.ok)) {
                        send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", true).put("use_suggestions", true))
                    }, lp(start = 10, width = -2, height = 42))
                }
                actions.addView(outlineBtn("拒绝", color(R.color.err)) {
                    send(JSONObject().put("type", "permission_response").put("request_id", id).put("allow", false))
                }, lp(start = 10, width = -2, height = 42))
                card.addView(actions, lp(top = 8, width = -2))
            }
        }
        msgBox.addView(card, lp(top = 8, bottom = 4, width = -1))
        scrollBottom()
    }

    private fun resolvePermission(id: String, allow: Boolean, expired: Boolean) {
        val card = permCards[id] ?: return
        val actions = permActions[id]
        val label = text(if (expired) "已过期（进程退出）" else if (allow) "已允许 ✓" else "已拒绝 ✗", 13f, if (allow) color(R.color.ok) else color(R.color.err))
        if (actions != null) {
            val idx = card.indexOfChild(actions)
            card.removeView(actions)
            card.addView(label, idx, lp(top = 8))
            permActions.remove(id)
        }
    }

    private fun onTurnEnd(ev: JSONObject) {
        val parts = ArrayList<String>()
        if (!ev.isNull("cost_usd")) parts.add(String.format("\$%.4f", ev.optDouble("cost_usd")))
        if (!ev.isNull("duration_ms")) parts.add(String.format("%.1fs", ev.optDouble("duration_ms") / 1000.0))
        if (ev.optBoolean("is_error")) parts.add("错误")
        if (ev.optBoolean("is_error")) {
            val r = ev.optString("result")
            if (r.isNotEmpty()) addSystem("错误: " + r.take(300))
        }
        addSystem(if (parts.isNotEmpty()) "—— 本轮结束 · " + parts.joinToString(" · ") + " ——" else "—— 本轮结束 ——")
    }

    // ---------------------------------------------------------------- 会话列表
    private fun renderSessions(items: JSONArray?) {
        sessionsBox.removeAllViews()
        if (items == null || items.length() == 0) {
            sessionsBox.addView(text("没有找到会话", 13f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 24, width = -1))
            return
        }
        var lastLive: Boolean? = null
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val live = it.optBoolean("live", false)
            if (lastLive == null || lastLive != live) {
                lastLive = live
                sessionsBox.addView(text(if (live) "正在运行" else "历史会话", 11f, color(R.color.muted)), lp(top = if (i == 0) 2 else 12, bottom = 2, start = 4))
            }
            sessionsBox.addView(buildSessionRow(it), lp(top = 6, width = -1))
        }
    }

    private fun buildSessionRow(it: JSONObject): View {
        val sid = it.optString("session_id")
        val owner = it.optString("owner", "history")
        val live = it.optBoolean("live", false)
        val status = it.optString("status", "")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply { setColor(color(R.color.panel)); setStroke(dp(1), color(R.color.line)); cornerRadius = dp(10).toFloat() }
            isClickable = true
            setOnClickListener { send(JSONObject().put("type", "attach_session").put("session_id", sid)) }
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val name = it.optString("name", "")
        left.addView(text(if (name.isNotEmpty()) name else "会话 " + sid.take(8), 15f, color(R.color.text), bold = true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextIsSelectable(false); isClickable = false; isFocusable = false
        }, lp(width = -1))
        val sub = shortCwd(it.optString("cwd", "")) + (if (!live && it.optLong("updated_at", 0) > 0) " · " + ago(it.optLong("updated_at", 0)) else "")
        left.addView(text(sub, 11f, color(R.color.muted)).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.START
            setTextIsSelectable(false); isClickable = false; isFocusable = false
        }, lp(top = 2, width = -1))
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END; minimumWidth = dp(132) }
        val (tagText, tagColor) = when {
            owner == "remote" -> (if (status == "busy") "手机控制 · 运行" else "手机控制") to color(R.color.accent)
            live -> ((if (owner == "desktop") "桌面端" else "终端") + (if (status == "busy") " · 运行" else " · 空闲")) to (if (status == "busy") color(R.color.warn) else color(R.color.ok))
            else -> "历史" to color(R.color.muted)
        }
        right.addView(text(tagText, 11f, tagColor).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(130); setTextIsSelectable(false); isClickable = false; isFocusable = false })
        if (live && owner != "remote") {
            val fork = Button(this).apply {
                text = "续接"
                textSize = 11f
                setTextColor(Color.WHITE)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(10), 0, dp(10), 0)
                background = GradientDrawable().apply { setColor(color(R.color.accent)); cornerRadius = dp(8).toFloat() }
                setOnClickListener {
                    send(JSONObject().put("type", "attach_session").put("session_id", sid).put("fork", true))
                }
            }
            right.addView(fork, lp(top = 6, width = -2, height = 34))
        }
        row.addView(right, lp(start = 8))
        return row
    }

    private fun showNewSessionDialog() {
        val edit = EditText(this).apply {
            hint = "工作目录，例如 E:\\project"
            setHintTextColor(color(R.color.muted))
            setTextColor(color(R.color.text))
            setBackgroundResource(R.drawable.bg_edit)
            setText(defaultCwd)
            setSelection(text.length)
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val wrap = FrameLayout(this).apply { setPadding(dp(18), dp(8), dp(18), 0); addView(edit, FrameLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this)
            .setTitle("新建会话")
            .setView(wrap)
            .setPositiveButton("开始") { _, _ ->
                send(JSONObject().put("type", "new_session").put("cwd", edit.text.toString().trim()))
            }
            .setNegativeButton("取消", null)
            .show()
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

    private fun applyReadonly(ro: Boolean) {
        readonlyMode = ro
        input.isEnabled = !ro
        sendBtn.isEnabled = !ro
        sendBtn.alpha = if (ro) 0.4f else 1f
        input.hint = if (ro) "只读镜像：点上方「在手机续接」后在手机输入" else "输入消息…"
        modeBtn.visibility = if (ro) View.GONE else View.VISIBLE
        intBtn.visibility = if (ro) View.GONE else View.VISIBLE
        roBar.visibility = if (ro) View.VISIBLE else View.GONE
    }

    private fun clearMessages() {
        msgBox.removeAllViews()
        toolViews.clear()
        permCards.clear()
        permActions.clear()
        clearStreaming()
    }

    private fun updateStatusDot(state: String) {
        val c = when (state) {
            "ready" -> color(R.color.ok)
            "busy", "starting" -> color(R.color.warn)
            else -> color(R.color.muted)
        }
        dot.setTextColor(c)
        listDot.setTextColor(c)
    }

    private fun updateModeButton(mode: String) {
        val i = modes.indexOf(mode)
        modeBtn.text = if (i >= 0) modeLabels[i] else "审批: $mode"
    }

    private fun scrollBottom() {
        msgScroll.post { msgScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
