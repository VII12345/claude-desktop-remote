package com.example.clauderemote

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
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
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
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
    private val wsExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val ioExec = java.util.concurrent.Executors.newSingleThreadExecutor()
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
    private var reconnectRunnable: Runnable? = null
    private var lastEventSeq = 0L
    private var sessionEpoch = ""
    private var pendingFullHistoryClear = false
    // 本地历史缓存：每个会话最近同步到的历史事件 + 内容指纹（fp）存到 filesDir/chatcache/<sid>.json；
    // 再次打开该会话时先用本地缓存直接渲染（不等网络），并带 resume_fp 向服务端要增量/校验。
    private var cacheFp = ""               // 当前缓存的会话历史内容指纹（服务端下发的 fp）
    private var cacheLoadedSid = ""        // 当前 UI 上渲染着的历史属于哪个会话（判断是否需要换缓存）
    private val cacheEvents = ArrayList<JSONObject>()   // 当前会话已同步的历史事件（按 seq 升序）
    private var cacheSeq = 0L              // cacheEvents 里最后一条事件的 seq
    private var cacheHasMore = false       // 缓存最早一条之前，服务端是否还有更早的历史
    private var cacheRemaining = 0
    private var cacheBeforeSeq = 0L
    private var cacheDirty = false
    private var cacheSaveRunnable: Runnable? = null
    private val CACHE_MAX_EVENTS = 2000    // 单个会话缓存最多保留条数（更早的通过 load_history 分页再取）
    private var currentUrl = ""
    private var currentToken = ""
    private var screen = "login"          // login | list | chat | settings
    private var activeSid = ""
    private var initialAutoOpenPending = false
    private var pendingOpenSid = ""       // 点击系统通知时待跳转的目标会话 ID
    private var appInForeground = false
    private var activeKind = ""           // mirror | live | waiting | child | none
    private var waitingMode = false       // 桌面端刚 Rewind、还没发下一条消息：只读等待，桌面端继续后自动同步
    private var readonlyMode = false
    private var liveMode = false
    private var writableMode = true
    private var canInterruptMode = true
    private var canSetModeMode = true
    private var defaultCwd = ""
    private var lastStatus = "ready"
    private var serverPlatform = ""

    // 设置
    private var palette: ThemePalette = ThemePalette.GOOGLE_DARK
    private val paletteMap = HashMap<Int, Int>()
    private var thinkingMode = "collapsed"   // full | collapsed | hidden
    private var showMeta = true
    private var showToolResult = true
    private var showForkButton = false       // 输入框上方「续接副本」条（默认关闭，可在设置里打开）
    private var toolDefaultExpanded = false  // 工具调用行默认展开
    private var autoConnect = false          // 启动时自动连接上次主机（默认关闭，先选已保存主机）
    private var settingsReturnScreen = "list"

    // 尺寸（竖屏/横屏切换时会重算并重建界面）
    private var screenW = 0
    private var screenH = 0
    private var listW = 0
    private var chatW = 0
    private var loginW = 0

    // 会话列表 / 侧栏数据
    private var lastSessionsItems: JSONArray? = null
    private var lastSessionDirs: JSONArray? = null
    private var listDirsOnlyPhase = false
    private var lastSections: JSONArray? = null
    private var lastGroups: JSONArray? = null
    private var lastSessionsGroupBy = "savedEnvironment"
    private var projects: JSONArray? = null
    private var drawerExpanded = HashSet<String>()   // 对话记录抽屉分组展开状态（默认全部折叠）
    private var drawerRunningCollapsed = false       // 对话记录抽屉顶部「运行中」栏折叠状态（默认展开）
    private var listCollapsed = HashSet<String>()
    private var rowCollapsed = HashSet<String>()   // fork 父行展开状态（key = "k:" + sid；不在集合里 = 展开）
    private var showArchived = false
    private var listFilter = ""
    private var drawerFilter = ""
    private var chatLoadingView: LinearLayout? = null

    // 斜杠命令（/）自动补全：会话 attached/session 里下发的命令表；slashEnabled = 当前会话由手机子进程控制（会执行 / 命令）
    private var slashCommands: List<Pair<String, String>> = emptyList()
    private var slashEnabled = false
    private var slashPanel: LinearLayout? = null
    private var slashItems: List<Pair<String, String>> = emptyList()
    private var slashSel = 0
    private var slashSuppressWatcher = false

    // 模型 / 思考强度 / 上下文等会话元信息
    private var models: JSONArray? = null
    private var efforts: List<String> = listOf("low", "medium", "high", "xhigh", "max")
    private var defaultEffort = "high"
    private var defaultModel = "claude-fable-5[1m]"
    private var sessionModel = ""
    private var sessionModelName = ""
    private var sessionEffort = ""
    private var sessionUltracode = false
    private var sessionProject = ""
    private var sessionGroupName = ""
    private var sessionPinned = false
    private var sessionArchived = false
    private var sessionName = ""
    private var sessionCwd = ""
    private var sessionEnv = ""
    private var canChangeModel = false
    private var canChangeEffort = false
    private var gitInfo: JSONObject? = null
    private var filesInfo: JSONObject? = null
    private var fileView: JSONObject? = null
    private var contextInfo: JSONObject? = null

    // 附件（待发送）：每项 {name, mime, kind, data(base64)}
    private val attachments = ArrayList<JSONObject>()
    private val PICK_FILE = 4101
    private val TAKE_PHOTO = 4102
    private val PICK_IMAGE = 4103
    private var pendingCamUri: android.net.Uri? = null
    private var pendingCamName: String = ""

    // 历史气泡里的图片附件：事件只带 {id, name, kind, mime}，位图按 id 向后端取一次后缓存（真正 LRU，按总字节数 32MB 上限淘汰）。
    private val attBitmapCache = LinkedHashMap<String, android.graphics.Bitmap>(32, 0.75f, true)
    private var attBitmapCacheBytes = 0L
    private val ATT_CACHE_MAX_BYTES = 32L * 1024L * 1024L
    private val attImageViews = HashMap<String, MutableList<Pair<ImageView, View>>>()
    private val attRequested = HashSet<String>()
    private var pendingAttViewerId = ""
    private var pendingAttViewerName = ""

    // 侧聊状态
    private var sideChatOpen = false
    private var sideChatPending = ""
    private val sideChatHistory = ArrayList<JSONObject>()
    private var sideChatBox: LinearLayout? = null
    private var sideChatInput: EditText? = null
    private var sideChatBusy = false
    private var sideChatFresh = false   // 旁聊「新对话」：不继承主会话上下文（空白子进程），只靠本地旁聊历史连续追问
    private var sideChatSeq = 0
    private var sideChatAnswerViews = HashMap<String, TextView>()
    private var sideChatFocused = false
    private var sideChatCursor = 0
    private var sideChatInputRow: LinearLayout? = null

    // 活动状态行（思考中 / 正在执行的工具 + 已用时 + 脉冲动画）
    private var activityRow: LinearLayout? = null
    private var activityLabel: TextView? = null
    private var activityElapsed: TextView? = null
    private var activityOn = false
    private var activityBaseMs = 0L
    private var activityAt = 0L
    private var activityDots: List<View> = emptyList()
    private var activityAnims: List<android.animation.Animator> = emptyList()
    private var dotAnim: android.animation.Animator? = null
    private val activityTick = object : Runnable {
        override fun run() {
            if (!activityOn) return
            val ms = activityBaseMs + (android.os.SystemClock.uptimeMillis() - activityAt)
            activityElapsed?.text = fmtElapsed(ms)
            main.postDelayed(this, 1000L)
        }
    }
    // 计划表（桌面端 pinned task list）：贴在活动状态行上方，随 plan 事件 / attached.plan 更新
    private var planCard: LinearLayout? = null
    private var planStepsBox: LinearLayout? = null
    private var planTitle: TextView? = null
    private var planCount: TextView? = null
    private var planChev: ImageView? = null
    private var planOpen = true
    private var planPulse: android.animation.ObjectAnimator? = null
    // 后台任务表（子代理 / 工作流 / 后台脚本 / Monitor）：显示在「会话详情 → 任务」页，随 bg_tasks 事件 / attached.bg_tasks 更新
    private var bgTasksData: JSONArray? = null
    private var taskTickOn = false
    private val taskTick = object : Runnable {
        override fun run() {
            if (!taskTickOn || rightTab != "tasks" || rightScrim == null) { taskTickOn = false; return }
            val body = rightBody
            if (body != null) for (i in 0 until body.childCount) {
                val card = body.getChildAt(i)
                val tag = card.tag as? Array<*> ?: continue
                if (tag.size < 5 || tag[2] != "task" || tag[0] != "running") continue
                val dur = tag[1] as? TextView ?: continue
                val startedElapsed = tag[4] as? Long ?: continue
                dur.text = bgKindLabel(tag[3] as? String ?: "") + "  ·  " + bgElapsed(android.os.SystemClock.elapsedRealtime() - startedElapsed)
            }
            main.postDelayed(this, 1000L)
        }
    }
    // 历史批量回放期间暂停逐条自动滚动与入场动画，回放结束后滚一次
    private var bulkReplay = false
    private var msgTargetBox: LinearLayout? = null
    private var historyHasMore = false
    private var historyBeforeSeq = 0L
    private var historyRemaining = 0
    private var historyLoading = false
    private var historyLoadMoreRow: View? = null
    private val localOlderHistory = ArrayList<JSONObject>()
    private var historyLocalTruncated = false
    private val INITIAL_RENDER_EVENTS = 180
    private val MAX_LOCAL_HISTORY_EVENTS = 600

    private fun msgContainer(): LinearLayout = msgTargetBox ?: msgBox

    // 抽屉 / 右侧面板引用
    private var drawerScrim: FrameLayout? = null
    private var drawerBox: LinearLayout? = null
    private var drawerSessions: LinearLayout? = null
    private var rightScrim: FrameLayout? = null
    private var rightPanel: LinearLayout? = null
    private var rightBody: LinearLayout? = null
    private var rightTab = "context"   // actions | tasks | files | git | context | sidechat
    private var attachRow: LinearLayout? = null
    private var chipsRow: LinearLayout? = null
    private var chipFolder: TextView? = null
    private var chipLocation: TextView? = null
    private var chipBranch: TextView? = null
    private var chipModel: TextView? = null
    private var chipContext: TextView? = null

    // 登录页
    private lateinit var loginView: ScrollView
    private lateinit var loginHostsBox: LinearLayout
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
    private var scrollDownBtn: LinearLayout? = null
    private var scrollDownLabel: TextView? = null
    private var scrollDownIcon: ImageView? = null
    private var hasUnreadBelow = false
    private var savedOrientation: Int? = null

    // 流式累积
    private var textBubble: LinearLayout? = null
    private val textRaw = StringBuilder()   // 正文原始 Markdown（渲染成块级视图之前的文本）
    private var textLastRender = 0L
    private var thinkLastRender = 0L
    private var thinkText: TextView? = null
    private var thinkRow: LinearLayout? = null
    private var lastToolId: String = ""
    private val toolViews = HashMap<String, ToolRow>()
    private val permCards = HashMap<String, LinearLayout>()
    private val permActions = HashMap<String, FlowLayout>()
    // 连续工具调用分组：一段没有正文隔开的工具调用收成一个折叠组，默认只留一行（见 ToolGroup）
    private var toolGroup: ToolGroup? = null

    /** 可折叠的工具调用行：头部单行（图标 + 名称 + 摘要 + 箭头），点开时才懒创建输入/输出视图，避免历史回放一次性建上万个隐藏 TextView。 */
    private inner class ToolRow(val id: String, val root: LinearLayout, val head: LinearLayout, val arrow: ImageView, val body: LinearLayout) {
        var expanded = false
        var input = ""
        var result = ""
        var isError = false
        var hasResult = false
        var toolName = ""
        var group: ToolGroup? = null
        private var bodyBuilt = false
        private var inputLabel: TextView? = null
        private var inputView: TextView? = null
        private var resultLabel: TextView? = null
        private var resultView: TextView? = null

        private fun ensureBody() {
            if (bodyBuilt) return
            bodyBuilt = true
            val il = closeable(text("输入", 11f, color(R.color.extra_muted), medium = true))
            val iv = text("", 12f, color(R.color.muted), mono = true, selectable = true).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = rounded(color(R.color.surface2), 9, dp(1), color(R.color.border))
                setLineSpacing(dpf(2f), 1f)
            }
            val rl = closeable(text("输出", 11f, color(R.color.extra_muted), medium = true))
            val rv = text("", 12f, color(R.color.muted), mono = true, selectable = true).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = rounded(color(R.color.surface2), 9, dp(1), color(R.color.border))
                setLineSpacing(dpf(2f), 1f)
            }
            body.addView(il, lp(start = 2, top = 2, bottom = 3))
            body.addView(iv, lp(width = -1))
            body.addView(rl, lp(start = 2, top = 8, bottom = 3))
            body.addView(rv, lp(bottom = 2, width = -1))
            inputLabel = il
            inputView = iv
            resultLabel = rl
            resultView = rv
        }

        fun applyExpanded(v: Boolean) {
            expanded = v
            if (v) {
                ensureBody()
                refresh()
            }
            if (bulkReplay) {
                body.visibility = if (v) View.VISIBLE else View.GONE
                body.alpha = 1f
                body.translationY = 0f
                arrow.rotation = if (v) 180f else 0f
                return
            }
            body.animate().cancel()
            if (v) {
                body.visibility = View.VISIBLE
                body.alpha = 0f
                body.translationY = -dpf(4f)
                body.animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(m3EmphasizedDecel).start()
            } else if (body.visibility == View.VISIBLE) {
                body.animate().alpha(0f).translationY(-dpf(4f)).setDuration(140).setInterpolator(m3EmphasizedAccel).withEndAction {
                    if (!expanded) { body.visibility = View.GONE; body.alpha = 1f; body.translationY = 0f }
                }.start()
            } else {
                body.visibility = View.GONE
            }
            arrow.animate().rotation(if (v) 180f else 0f).setDuration(220).setInterpolator(m3Standard).start()
        }

        fun refresh() {
            if (!bodyBuilt) return
            val il = inputLabel ?: return
            val iv = inputView ?: return
            val rl = resultLabel ?: return
            val rv = resultView ?: return
            val showIn = input.isNotEmpty()
            il.visibility = if (showIn) View.VISIBLE else View.GONE
            iv.visibility = if (showIn) View.VISIBLE else View.GONE
            if (showIn) iv.text = input
            val showRes = hasResult && (showToolResult || isError)
            rl.visibility = if (showRes) View.VISIBLE else View.GONE
            rv.visibility = if (showRes) View.VISIBLE else View.GONE
            if (showRes) {
                rv.text = result
                rv.setTextColor(if (isError) color(R.color.err) else color(R.color.muted))
            }
        }
    }

    /**
     * 连续工具调用组（和桌面端一致）：前后紧挨着、中间没有正文的工具调用合成一组，默认只显示一行摘要
     * （图标 + 总次数 + 各工具次数 + 出错数 + 箭头）；点这一行展开整组，组内每个工具各占一行，
     * 再点单个工具行可看它的输入/输出。设置里打开「工具调用默认展开」时，整组与每个工具默认都展开。
     */
    private inner class ToolGroup(val headText: TextView) {
        val root = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
        val head = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rippleBg(color(R.color.panel), 16, dp(1), color(R.color.border))
            isClickable = true; isFocusable = true
        }
        val arrow: ImageView = icon(R.drawable.ic_chevron_down, 13, color(R.color.extra_muted))
        val body = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(0, dp(4), 0, 0) }
        val rows = ArrayList<ToolRow>()
        private val counts = LinkedHashMap<String, Int>()
        private var errors = 0
        var expanded = false

        init {
            val lead = FrameLayout(this@MainActivity).apply {
                background = rounded(color(R.color.surface2), 7, dp(1), color(R.color.border))
                addView(icon(R.drawable.ic_terminal, 12, color(R.color.accent_bright)), FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER))
            }
            head.addView(lead, lp(end = 9, width = 22, height = 22))
            head.addView(headText, LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(arrow, lp(start = 6, width = 13, height = 13))
            head.setOnClickListener { applyGroupExpanded(!expanded) }
            root.addView(head, lp(width = -1))
            root.addView(body, lp(start = 14, width = -1))
        }

        fun add(tr: ToolRow) {
            tr.group = this
            rows.add(tr)
            counts[tr.toolName] = (counts[tr.toolName] ?: 0) + 1
            body.addView(tr.root, lp(bottom = 2, width = -1))
            if (rows.size == 1) {
                // 单个工具调用：不显示组头，直接就是那一行（点开看输入/输出，和桌面端一样）
                head.visibility = View.GONE
                body.visibility = View.VISIBLE
                tr.applyExpanded(toolDefaultExpanded)
            } else {
                if (rows.size == 2) {
                    // 第二个工具到来 → 变成一组，默认收成一行
                    head.visibility = View.VISIBLE
                    expanded = toolDefaultExpanded
                    body.visibility = if (expanded) View.VISIBLE else View.GONE
                    arrow.rotation = if (expanded) 180f else 0f
                }
                if (!expanded) rows[0].applyExpanded(false)
                tr.applyExpanded(expanded && toolDefaultExpanded)
            }
            refreshTitle()
        }

        fun onError() { errors++; refreshTitle() }

        fun applyGroupExpanded(v: Boolean) {
            if (rows.size < 2) return
            expanded = v
            if (bulkReplay) {
                body.visibility = if (v) View.VISIBLE else View.GONE
                body.alpha = 1f
                body.translationY = 0f
                arrow.rotation = if (v) 180f else 0f
                for (t in rows) t.applyExpanded(v && toolDefaultExpanded)
                return
            }
            body.animate().cancel()
            if (v) {
                body.visibility = View.VISIBLE
                body.alpha = 0f
                body.translationY = -dpf(6f)
                body.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(m3EmphasizedDecel).start()
            } else if (body.visibility == View.VISIBLE) {
                body.animate().alpha(0f).translationY(-dpf(6f)).setDuration(150).setInterpolator(m3EmphasizedAccel).withEndAction {
                    if (!expanded) { body.visibility = View.GONE; body.alpha = 1f; body.translationY = 0f }
                }.start()
            } else {
                body.visibility = View.GONE
            }
            arrow.animate().rotation(if (v) 180f else 0f).setDuration(220).setInterpolator(m3Standard).start()
            for (t in rows) t.applyExpanded(v && toolDefaultExpanded)
        }

        private fun refreshTitle() {
            val parts = counts.entries.joinToString(" · ") { "${prettyToolName(it.key)} ×${it.value}" }
            val ss = android.text.SpannableStringBuilder()
            val ts = android.text.SpannableString("${rows.size} 次工具调用")
            ts.setSpan(android.text.style.ForegroundColorSpan(color(R.color.text)), 0, ts.length, 0)
            ts.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, ts.length, 0)
            ss.append(ts)
            if (parts.isNotEmpty()) {
                ss.append("  ")
                val ps = android.text.SpannableString(parts)
                ps.setSpan(android.text.style.ForegroundColorSpan(color(R.color.muted)), 0, ps.length, 0)
                ss.append(ps)
            }
            if (errors > 0) {
                ss.append("  ")
                val es = android.text.SpannableString("✗ $errors 处出错")
                es.setSpan(android.text.style.ForegroundColorSpan(color(R.color.err)), 0, es.length, 0)
                ss.append(es)
            }
            headText.text = ss
        }
    }

    /** 工具名展示：去掉 mcp__ 前缀并把双下划线换成 /（mcp__ccd_turn__wrap_up → ccd_turn/wrap_up）。 */
    private fun prettyToolName(raw: String): String {
        if (raw.isEmpty()) return raw
        return if (raw.startsWith("mcp__")) raw.removePrefix("mcp__").replace("__", "/") else raw
    }

    /** 非工具内容（正文、思考、用户消息、系统提示、权限卡、回合结束）出现 → 当前工具组到此为止。 */
    private fun endToolGroup() { toolGroup = null }

    /** 建一个工具组并挂到消息区末尾；返回组对象，同时把它设为当前组。 */
    private fun openToolGroup(): ToolGroup {
        val headText = TextView(this).apply {
            textSize = 13f
            setIncludeFontPadding(false)
            setTextIsSelectable(false)
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 1
        }
        val g = ToolGroup(headText)
        msgContainer().addView(g.root, lp(width = -1))
        fadeIn(g.root, 6f)
        toolGroup = g
        return g
    }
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

    @Suppress("DEPRECATION")
    private fun applySystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.isNavigationBarContrastEnforced = false
            val appearance = if (palette.light) {
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            } else {
                0
            }
            window.insetsController?.setSystemBarsAppearance(
                appearance,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        } else {
            window.statusBarColor = color(R.color.bg)
            window.navigationBarColor = color(R.color.bg)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
            val v = window.decorView
            var flags = v.systemUiVisibility
            flags = if (palette.light) {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
            v.systemUiVisibility = flags
        }
        window.decorView.requestApplyInsets()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sp = Prefs.settings(this)
        applyPalette(sp.getString(Prefs.THEME, ThemePalette.GOOGLE_DARK.id) ?: ThemePalette.GOOGLE_DARK.id)
        thinkingMode = sp.getString(Prefs.THINKING, "collapsed") ?: "collapsed"
        showMeta = sp.getBoolean(Prefs.SHOW_META, true)
        showToolResult = sp.getBoolean(Prefs.SHOW_TOOL_RESULT, true)
        showForkButton = sp.getBoolean(Prefs.SHOW_FORK_BUTTON, false)
        toolDefaultExpanded = sp.getBoolean(Prefs.TOOL_EXPANDED, false)
        autoConnect = sp.getBoolean(Prefs.AUTO_CONNECT, false)
        computeSizes()
        setContentView(buildUi())
        applySystemBars()
        ensureNotificationChannel()
        requestNotificationPermissionIfNeeded()
        val prefs = getSharedPreferences("conn", Context.MODE_PRIVATE)
        urlEdit.setText(savedInstanceState?.getString("url") ?: prefs.getString("url", ""))
        tokenEdit.setText(savedInstanceState?.getString("token") ?: prefs.getString("token", ""))
        if (savedInstanceState != null) {
            val savedSid = savedInstanceState.getString("activeSid").orEmpty()
            if (savedSid.isNotEmpty() && pendingOpenSid.isEmpty()) pendingOpenSid = savedSid
        }
        renderLoginHosts()
        handleNotificationIntent(intent)
        // 启动时默认停在连接页以便选择已保存主机；点击通知直达、重建恢复或开启「启动时自动连接」时自动连接
        if (urlEdit.text.isNotEmpty() && tokenEdit.text.isNotEmpty() && intent?.getBooleanExtra("stay_list", false) != true) {
            if (!wantConnected && (pendingOpenSid.isNotEmpty() || (autoConnect && prefs.getBoolean("last_ok", false)))) {
                startConnect()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::urlEdit.isInitialized) outState.putString("url", urlEdit.text.toString())
        if (::tokenEdit.isInitialized) outState.putString("token", tokenEdit.text.toString())
        if (activeSid.isNotEmpty()) outState.putString("activeSid", activeSid)
    }

    override fun onResume() {
        super.onResume()
        appInForeground = true
    }

    override fun onPause() {
        appInForeground = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val sid = intent?.getStringExtra("open_session_id")?.trim().orEmpty()
        if (sid.isEmpty()) return
        intent?.removeExtra("open_session_id")
        pendingOpenSid = sid
        initialAutoOpenPending = false
        if (authed) {
            // 先用本地缓存直接铺出该会话，再发 attach（发送失败时保留 pendingOpenSid，等重连 hello 后再补发）
            if (openSessionFromCache(sid)) pendingOpenSid = ""
        } else if (!wantConnected && urlEdit.text.isNotEmpty() && tokenEdit.text.isNotEmpty()) {
            startConnect()
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val ch = NotificationChannel("session_completed", "对话完成提醒", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "当正在运行的 Claude 会话完成时发送提醒，点击可直达该对话"
        }
        nm.createNotificationChannel(ch)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4201)
            }
        }
    }

    private fun showSessionCompletedNotification(sid: String, name: String, project: String, isError: Boolean) {
        if (sid.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            action = "com.example.clauderemote.OPEN_SESSION"
            putExtra("open_session_id", sid)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(this, sid.hashCode(), openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = if (isError) "对话执行出错" else "对话已完成"
        val label = name.ifEmpty { "会话 ${sid.take(8)}" }
        val body = if (project.isNotEmpty()) "$label · $project" else label
        val notif = Notification.Builder(this, "session_completed")
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setShowWhen(true)
            .build()
        nm.notify(sid.hashCode(), notif)
    }

    /** 尺寸随屏幕方向重算：竖屏手机下 listW = 屏宽 - 8dp、chatW = 屏宽；宽屏（平板/横屏）仍居中限宽。 */
    private fun computeSizes() {
        val dm = resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        val wDp = (screenW / dm.density).toInt()
        val portrait = screenH > screenW
        if (portrait && wDp < 600) {
            listW = maxOf(wDp - 4, 300)
            chatW = wDp
            loginW = maxOf(wDp - 48, 240)
        } else {
            listW = minOf(wDp, 760)
            chatW = minOf(wDp, 900)
            loginW = minOf(wDp - 48, 400)
        }
    }

    /** 方向变化（configChanges 拦截了重建）：重算尺寸并原地重建界面，保留连接与当前会话。 */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        computeSizes()
        rebuildUi(keepScreen = true)
    }

    private fun clearTransientViewMaps() {
        attImageViews.clear()
        attRequested.clear()
        sideChatAnswerViews.clear()
        pendingAttViewerId = ""
        pendingAttViewerName = ""
    }

    /** 切换主题/旋转屏幕后原地重建界面：保留连接与当前会话（聊天页会重新向服务端要一次 attached/history）。 */
    private fun rebuildUi(keepScreen: Boolean = false) {
        val prevScreen = screen
        val prevSid = activeSid
        val url = urlEdit.text.toString()
        val tok = tokenEdit.text.toString()
        computeSizes()
        applyPalette(Prefs.settings(this).getString(Prefs.THEME, ThemePalette.GOOGLE_DARK.id) ?: ThemePalette.GOOGLE_DARK.id)
        stopActivityAnim(); stopDotAnim()
        clearTransientViewMaps()
        setContentView(buildUi())
        applySystemBars()
        urlEdit.setText(url)
        tokenEdit.setText(tok)
        screen = "login"
        showScreen("login")
        drawerScrim = null; rightScrim = null
        when {
            prevScreen == "chat" && prevSid.isNotEmpty() && authed -> {
                activeSid = prevSid
                // 原地重建后视图是新的空聊天区：先用本地缓存（若有）把画面铺回来，再带 resume_fp 续接
                openSessionFromCache(prevSid, sessionName)
            }
            prevScreen == "settings" -> openSettings()
            prevScreen == "list" && authed -> { showScreen("list"); send(JSONObject().put("type", "list_sessions")) }
            authed -> showScreen("list")
        }
    }

    override fun onDestroy() {
        activityOn = false
        taskTickOn = false
        main.removeCallbacks(activityTick)
        main.removeCallbacks(taskTick)
        cacheSaveRunnable?.let { main.removeCallbacks(it) }
        cacheSaveRunnable = null
        saveCacheNow()
        try { planPulse?.cancel() } catch (_: Exception) {}
        planPulse = null
        stopActivityAnim(); stopDotAnim()
        clearTransientViewMaps()
        wantConnected = false
        reconnectRunnable?.let { main.removeCallbacks(it) }
        reconnectRunnable = null
        ws?.close(1000, "bye")
        wsExec.shutdownNow()
        ioExec.shutdown()
        try { http.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        try { http.connectionPool.evictAll() } catch (_: Exception) {}
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (overlay != null) { hideOverlay(); return }
        if (rightScrim != null) { closeRightPanel(); return }
        if (drawerScrim != null) { closeDrawer(); return }
        if (screen == "chat") { goToList(); return }
        if (screen == "settings") { closeSettings(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------- 动画小工具（Material Design 3 动效曲线）
    private val m3EmphasizedDecel = android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)
    private val m3EmphasizedAccel = android.view.animation.PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f)
    private val m3Standard = android.view.animation.PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f)
    private val m3Spring = android.view.animation.OvershootInterpolator(1.15f)

    /** 淡入：新加入的消息 / 气泡 / 工具行（M3 Emphasized Decelerate 轻微上浮；历史批量回放时不启动动画）。 */
    private fun fadeIn(v: View, dy: Float = 14f, delay: Long = 0) {
        if (bulkReplay) return
        v.alpha = 0f
        v.translationY = dpf(dy)
        v.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(280).setInterpolator(m3EmphasizedDecel).start()
    }

    /** 弹性弹出：FAB / 品牌徽标入场。 */
    private fun bounceIn(v: View, delay: Long = 0) {
        v.alpha = 0f
        v.scaleX = 0.82f; v.scaleY = 0.82f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(delay).setDuration(360).setInterpolator(m3Spring).start()
    }

    /** 从左侧滑入（M3 导航抽屉）。 */
    private fun slideInFromLeft(v: View) {
        v.translationX = -dpf(340f)
        v.animate().translationX(0f).setDuration(300).setInterpolator(m3EmphasizedDecel).start()
    }

    /** 从右侧滑入（右侧面板）。 */
    private fun slideInFromRight(v: View, width: Int) {
        v.translationX = width.toFloat()
        v.animate().translationX(0f).setDuration(300).setInterpolator(m3EmphasizedDecel).start()
    }

    /** 底部抽屉滑入（M3 Modal Bottom Sheet，同时淡入遮罩）。 */
    private fun slideUpIn(v: View) {
        (v.parent as? View)?.let { p ->
            if (p == overlay) { p.alpha = 0f; p.animate().alpha(1f).setDuration(200).setInterpolator(m3Standard).start() }
        }
        v.alpha = 0f
        v.translationY = dpf(72f)
        v.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(m3EmphasizedDecel).start()
    }

    /** 弹层卡片：M3 缩放 + 轻微上浮淡入（同时淡入遮罩）。 */
    private fun popIn(v: View) {
        (v.parent as? View)?.let { p ->
            if (p == overlay) { p.alpha = 0f; p.animate().alpha(1f).setDuration(180).setInterpolator(m3Standard).start() }
        }
        v.alpha = 0f
        v.scaleX = 0.92f; v.scaleY = 0.92f
        v.translationY = dpf(8f)
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(240).setInterpolator(m3EmphasizedDecel).start()
    }

    /** M3 触控回弹缩放：按下微缩、松手回弹，不影响原有点击事件。 */
    private fun addPressScale(v: View, scale: Float = 0.96f): View {
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> view.animate().scaleX(scale).scaleY(scale).setDuration(110).setInterpolator(m3Standard).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(m3Spring).start()
            }
            false
        }
        return v
    }

    // ---------------------------------------------------------------- 绘图工具（Material Design 3 令牌）
    private fun tintAlpha(c: Int, alpha: Int): Int = (c and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    private fun rounded(fill: Int, radius: Int, strokeW: Int = 0, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dpf(radius.toFloat())
            if (strokeW > 0) setStroke(strokeW, stroke)
        }

    private fun roundedCorners(fill: Int, tl: Int, tr: Int, br: Int, bl: Int, strokeW: Int = 0, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadii = floatArrayOf(dpf(tl.toFloat()), dpf(tl.toFloat()), dpf(tr.toFloat()), dpf(tr.toFloat()), dpf(br.toFloat()), dpf(br.toFloat()), dpf(bl.toFloat()), dpf(bl.toFloat()))
            if (strokeW > 0) setStroke(strokeW, stroke)
        }

    private fun oval(fill: Int, strokeW: Int = 0, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeW > 0) setStroke(strokeW, stroke)
        }

    /** 按压高亮，Material 3 state layer。 */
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
        addPressScale(f, 0.92f)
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

    /** 关掉当前弹层（底部抽屉向下滑出，居中卡片/菜单缩放淡出）。 */
    private fun hideOverlay(instant: Boolean = false) {
        savedOrientation?.let { prev ->
            savedOrientation = null
            try { requestedOrientation = prev } catch (_: Exception) { }
        }
        val ov = overlay ?: return
        overlay = null
        if (instant) { (ov.parent as? ViewGroup)?.removeView(ov); return }
        val child = (ov as? ViewGroup)?.getChildAt(0)
        val isSheet = ((child?.layoutParams as? FrameLayout.LayoutParams)?.gravity ?: 0) and Gravity.BOTTOM == Gravity.BOTTOM
        child?.animate()?.cancel()
        if (isSheet) {
            child?.animate()?.translationY(dpf(72f))?.alpha(0f)?.setDuration(180)?.setInterpolator(m3EmphasizedAccel)?.start()
        } else {
            child?.animate()?.scaleX(0.94f)?.scaleY(0.94f)?.alpha(0f)?.setDuration(150)?.setInterpolator(m3EmphasizedAccel)?.start()
        }
        ov.animate().cancel()
        ov.animate().alpha(0f).setDuration(if (isSheet) 190 else 160).setInterpolator(m3EmphasizedAccel).withEndAction {
            (ov.parent as? ViewGroup)?.removeView(ov)
        }.start()
    }

    // ---------------------------------------------------------------- UI 构建
    private fun buildUi(): View {
        val safeRoot = FrameLayout(this)
        safeRoot.setBackgroundColor(color(R.color.bg))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            safeRoot.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                WindowInsets.CONSUMED
            }
        }
        val root = FrameLayout(this)
        rootHost = root
        overlay = null
        drawerScrim = null; rightScrim = null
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
        safeRoot.addView(root, FrameLayout.LayoutParams(-1, -1))
        return safeRoot
    }

    /** 抽屉 / 右侧面板都挂在 rootHost 最上层；showScreen 会清掉旧引用。 */
    private fun rootOfViews(): FrameLayout = rootHost

    private fun showScreen(s: String) {
        hideOverlay(instant = true)
        closeDrawer(instant = true)
        closeRightPanel(instant = true)
        if (s != "chat") { activityOn = false; main.removeCallbacks(activityTick); stopActivityAnim(); stopDotAnim() }
        screen = s
        if (s == "login" && ::loginHostsBox.isInitialized) renderLoginHosts()
        loginView.visibility = if (s == "login") View.VISIBLE else View.GONE
        listView.visibility = if (s == "list") View.VISIBLE else View.GONE
        chatView.visibility = if (s == "chat") View.VISIBLE else View.GONE
        settingsHost.visibility = if (s == "settings") View.VISIBLE else View.GONE
        val target = when (s) { "login" -> loginView; "list" -> listView; "chat" -> chatView; "settings" -> settingsHost; else -> null }
        if (target != null) {
            target.animate().cancel()
            target.alpha = 0f
            target.translationY = dpf(10f)
            target.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(m3EmphasizedDecel).start()
        }
    }

    private fun editField(hint: String, numeric: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            setHintTextColor(color(R.color.extra_muted))
            setTextColor(color(R.color.text))
            textSize = 15f
            isSingleLine = true
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(color(R.color.surface2), 16, dp(1), color(R.color.border))
            setOnFocusChangeListener { _, has ->
                background = rounded(color(R.color.surface2), 16, if (has) dp(2) else dp(1), if (has) color(R.color.border_focus) else color(R.color.border))
            }
            tintInput(this)
        }

    private fun buildLogin(): ScrollView {
        val scroll = tidyScroll(ScrollView(this).apply { isFillViewport = true })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
            gravity = Gravity.CENTER
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(30), dp(24), dp(24))
            background = rounded(color(R.color.panel), 28, dp(1), color(R.color.border))
            elevation = dpf(8f)
        }
        val logo = FrameLayout(this).apply {
            background = rounded(color(R.color.accent), 20)
            elevation = dpf(5f)
            addView(icon(R.drawable.ic_spark, 30, onAccent()), FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        }
        card.addView(logo, lp(width = 64, height = 64, bottom = 16))
        bounceIn(logo, 80)
        card.addView(text("Claude 远程", 24f, color(R.color.text), bold = true).apply { gravity = Gravity.CENTER; letterSpacing = -0.01f }, lp(width = -1))
        card.addView(text("连接到电脑上运行的桥接服务（server.js）", 13f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 6, bottom = 20, width = -1))

        loginHostsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(loginHostsBox, lp(width = -1))

        urlEdit = editField("ws://192.168.x.x:8787/ws")
        card.addView(urlEdit, lp(width = -1))
        tokenEdit = editField("访问令牌（见 ~/.claude-remote/config.json）", numeric = false)
        card.addView(tokenEdit, lp(top = 12, width = -1))

        connectBtn = text("连接到主机", 15f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER
            background = rippleBg(color(R.color.accent), 999)
            elevation = dpf(4f)
            isClickable = true; isFocusable = true
            setOnClickListener { startConnect() }
        }
        addPressScale(connectBtn, 0.96f)
        card.addView(connectBtn, lp(top = 20, width = -1, height = 50))

        loginErr = text("", 13f, color(R.color.err)).apply { gravity = Gravity.CENTER }
        card.addView(loginErr, lp(top = 12, width = -1))
        box.addView(card, lp(width = loginW))
        scroll.addView(box, ViewGroup.LayoutParams(-1, -2))
        renderLoginHosts()
        return scroll
    }

    /** 在连接页渲染已保存的主机列表，支持刚打开软件时一键选择连接或删除。 */
    private fun renderLoginHosts() {
        loginHostsBox.removeAllViews()
        val hosts = Prefs.loadHosts(this)
        if (hosts.length() == 0) {
            loginHostsBox.visibility = View.GONE
            return
        }
        loginHostsBox.visibility = View.VISIBLE
        loginHostsBox.addView(closeable(text("已保存的主机（点按直接连接）", 12f, color(R.color.muted), medium = true)), lp(bottom = 8, width = -1))
        val connPrefs = getSharedPreferences("conn", Context.MODE_PRIVATE)
        val lastUrl = connPrefs.getString("url", "") ?: ""
        val lastTok = connPrefs.getString("token", "") ?: ""
        for (i in 0 until hosts.length()) {
            val h = hosts.optJSONObject(i) ?: continue
            val hUrl = h.optString("url")
            val hTok = h.optString("token")
            val hName = h.optString("name", hUrl)
            val isLast = hUrl.isNotEmpty() && hUrl == lastUrl && hTok == lastTok
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(6), dp(11))
                background = rippleBg(color(R.color.surface2), 14, dp(1), if (isLast) color(R.color.border_accent) else color(R.color.border))
                isClickable = true; isFocusable = true
                setOnClickListener { connectToHost(hUrl, hTok) }
            }
            addPressScale(row, 0.98f)
            row.addView(icon(if (hName == "本机") R.drawable.ic_power else R.drawable.ic_server, 16, if (isLast) color(R.color.accent_bright) else color(R.color.muted)), lp(end = 10, width = 16, height = 16))
            val hc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            hc.addView(closeable(text(hName + (if (isLast) "  · 上次" else ""), 14f, color(R.color.text), medium = true)), lp(width = -1))
            hc.addView(closeable(text(hUrl, 12f, color(R.color.muted))).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, lp(top = 2, width = -1))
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
                renderLoginHosts()
            })
            loginHostsBox.addView(row, lp(bottom = 8, width = -1))
        }
        val sep = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sep.addView(divider(), LinearLayout.LayoutParams(0, dp(1), 1f))
        sep.addView(closeable(text("或手动连接", 11f, color(R.color.extra_muted))), lp(start = 10, end = 10))
        sep.addView(divider(), LinearLayout.LayoutParams(0, dp(1), 1f))
        loginHostsBox.addView(sep, lp(top = 8, bottom = 14, width = -1))
    }

    /** 会话列表顶栏的菜单：展开/收起左侧抽屉（桌面端分组），以及打开/关闭已归档。 */
    private fun buildList(): FrameLayout {
        val rootWrap = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // M3 顶栏：左侧抽屉按钮 + 品牌 + 归档切换 + 刷新 + 设置
        val headerWrap = FrameLayout(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        header.addView(iconBtn(R.drawable.ic_menu, color(R.color.text), size = 40, iconSize = 21) { toggleDrawer() })
        val logo = FrameLayout(this).apply {
            background = rounded(color(R.color.accent), 11)
            elevation = dpf(2f)
            addView(icon(R.drawable.ic_spark, 16, onAccent()), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }
        header.addView(logo, lp(start = 6, width = 30, height = 30))
        header.addView(text("Claude 远程", 19f, color(R.color.text), medium = true).apply { letterSpacing = -0.01f }, lp(start = 10))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val archBtn = iconBtn(R.drawable.ic_archive, if (showArchived) color(R.color.accent_bright) else color(R.color.muted), size = 40, iconSize = 20) { showArchived = !showArchived; renderSessions(lastSessionsItems) }
        archBtn.contentDescription = "已归档"
        header.addView(archBtn)
        header.addView(iconBtn(R.drawable.ic_refresh, color(R.color.muted), size = 40, iconSize = 20) { send(JSONObject().put("type", "list_sessions")); send(JSONObject().put("type", "list_projects")) })
        header.addView(iconBtn(R.drawable.ic_settings, color(R.color.muted), size = 40, iconSize = 20) { openSettings() })
        headerWrap.addView(header, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 4, start = 0, end = 0))
        col.addView(headerWrap, LinearLayout.LayoutParams(-1, dp(60)))
        col.addView(divider(), lp(width = -1, height = 1))

        val searchWrap = FrameLayout(this)
        searchWrap.addView(buildSearchBox("搜索会话名称、项目或环境…", listFilter) { q -> listFilter = q; renderSessions(lastSessionsItems) }, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 8, bottom = 4, start = 10, end = 10))
        col.addView(searchWrap, LinearLayout.LayoutParams(-1, -2))

        val scroll = tidyScroll(ScrollView(this).apply { isFillViewport = true })
        val frame = FrameLayout(this)
        sessionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(88))
        }
        frame.addView(sessionsBox, fplp(listW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0, start = 0, end = 0))
        scroll.addView(frame, ViewGroup.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        rootWrap.addView(col, FrameLayout.LayoutParams(-1, -1))

        // Material 3 圆角方形 FAB（18dp 圆角 + 弹性入场 + 触控缩放）
        val fab = FrameLayout(this).apply {
            background = rippleBg(color(R.color.accent), 18)
            isClickable = true; isFocusable = true
            elevation = dpf(8f)
            setOnClickListener { showNewSessionDialog() }
            addView(icon(R.drawable.ic_plus, 24, onAccent()), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        }
        addPressScale(fab, 0.92f)
        bounceIn(fab, 180)
        val sideMargin = maxOf(dp(18), (screenW - dp(listW)) / 2 + dp(14))
        rootWrap.addView(fab, fplp(56, 56, Gravity.BOTTOM or Gravity.END, bottom = 24, end = 0).apply { rightMargin = sideMargin })
        return rootWrap
    }

    private fun buildChat(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // M3 顶栏：无边框圆形波纹抽屉按钮 + 标题列 + 状态点 + 详情按钮
        val headerWrap = FrameLayout(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        val drawerBtn = iconBtn(R.drawable.ic_menu, color(R.color.text), size = 40, iconSize = 20) { toggleDrawer() }
        header.addView(drawerBtn, lp(start = 4, width = 40, height = 40))
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleText = text("Claude 远程", 16f, color(R.color.text), medium = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTextIsSelectable(false)
        }
        titleCol.addView(titleText, lp(start = 6, width = -1))
        meta = text("未连接", 12f, color(R.color.muted)).apply {
            maxLines = 1; isSingleLine = true; ellipsize = TextUtils.TruncateAt.START; setTextIsSelectable(false)
        }
        titleCol.addView(meta, lp(start = 6, top = 2, width = -1))
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        dot = View(this).apply { background = oval(color(R.color.extra_muted)) }
        header.addView(dot, lp(start = 2, end = 6, width = 9, height = 9))
        val moreBtn = iconBtn(R.drawable.ic_more, color(R.color.text), size = 40, iconSize = 20) { openRightPanel("actions") }
        header.addView(moreBtn, lp(end = 4, width = 40, height = 40))
        headerWrap.addView(header, fplp(chatW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 4, start = 0, end = 0))
        col.addView(headerWrap, LinearLayout.LayoutParams(-1, dp(60)))
        col.addView(divider(), lp(width = -1, height = 1))

        // 消息区 + 居中加载动画遮罩
        val msgArea = FrameLayout(this)
        msgScroll = tidyScroll(ScrollView(this).apply {
            isFillViewport = true
            setOnScrollChangeListener { _, _, _, _, _ -> updateScrollDownBtn() }
        })
        val frame = FrameLayout(this)
        msgBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(16))
        }
        frame.addView(msgBox, fplp(chatW, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0))
        msgScroll.addView(frame, ViewGroup.LayoutParams(-1, -2))
        msgArea.addView(msgScroll, FrameLayout.LayoutParams(-1, -1))
        // 右下角「回到底部 / 新消息」悬浮按钮（新消息不再自动滚底，由用户按需点击跳转）
        val downIc = icon(R.drawable.ic_arrow_down, 16, color(R.color.text))
        val downLbl = closeable(text("新消息", 12.5f, onAccent(), medium = true)).apply { visibility = View.GONE }
        val downBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rippleBg(color(R.color.panel), 999, dp(1), color(R.color.border_accent))
            elevation = dpf(4f)
            visibility = View.GONE
            isClickable = true; isFocusable = true
            addView(downIc, lp(width = 16, height = 16))
            addView(downLbl, lp(start = 5))
            setOnClickListener { scrollBottom(force = true) }
        }
        addPressScale(downBtn, 0.94f)
        scrollDownBtn = downBtn
        scrollDownLabel = downLbl
        scrollDownIcon = downIc
        msgArea.addView(downBtn, FrameLayout.LayoutParams(-2, dp(36), Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = dp(14); bottomMargin = dp(12)
        })
        val loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border))
            elevation = dpf(2f)
            visibility = View.GONE
        }
        val spinner = android.widget.ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(color(R.color.accent_bright))
        }
        loadingBox.addView(spinner, lp(width = 32, height = 32))
        loadingBox.addView(text("正在加载对话…", 13f, color(R.color.muted), medium = true), lp(top = 10))
        chatLoadingView = loadingBox
        msgArea.addView(loadingBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        col.addView(msgArea, LinearLayout.LayoutParams(-1, 0, 1f))

        // 底部：活动状态行（正在做什么 + 已用时）+ 只读提示（设置里开启时才显示）+ 附件预览 + 胶囊输入框 + 底部 chips
        val footerWrap = FrameLayout(this)
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(10))
        }

        // 计划表（桌面端 pinned task list）：intro 标题 + 完成进度 + 步骤清单，点标题栏折叠
        planCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.panel), 18, dp(1), color(R.color.border))
            elevation = dpf(1f)
            visibility = View.GONE
        }
        val planHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(10), dp(8))
            background = rippleBg(Color.TRANSPARENT, 18)
            isClickable = true; isFocusable = true
            setOnClickListener {
                planOpen = !planOpen
                planStepsBox?.visibility = if (planOpen) View.VISIBLE else View.GONE
                planChev?.animate()?.rotation(if (planOpen) 0f else 270f)?.setDuration(180)?.setInterpolator(m3Standard)?.start()
            }
        }
        planHead.addView(icon(R.drawable.ic_list, 14, color(R.color.accent_bright)), lp(end = 7, width = 14, height = 14))
        planTitle = closeable(text("计划", 12.5f, color(R.color.text), medium = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        planHead.addView(planTitle, LinearLayout.LayoutParams(0, -2, 1f))
        planCount = closeable(text("", 11.5f, color(R.color.muted), medium = true).apply {
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = rounded(color(R.color.surface2), 999)
        })
        planHead.addView(planCount, lp(start = 8, width = -2))
        planChev = icon(R.drawable.ic_chevron_down, 13, color(R.color.extra_muted))
        planHead.addView(planChev, lp(start = 6, width = 13, height = 13))
        planCard!!.addView(planHead, lp(width = -1))
        planStepsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(9))
        }
        planCard!!.addView(planStepsBox, lp(width = -1))
        footer.addView(planCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })


        // M3 胶囊活动状态条：Thinking / 工具执行 + Google 风格三点波浪跳动指示
        activityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(12), dp(8))
            background = rounded(color(R.color.panel), 999, dp(1), color(R.color.border))
            elevation = dpf(1f)
            visibility = View.GONE
        }
        val dotsBox = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        val dots = ArrayList<View>()
        val dotColors = intArrayOf(color(R.color.accent), color(R.color.dot_running), color(R.color.dot_warn))
        for (i in 0 until 3) {
            val dv = View(this).apply { background = oval(dotColors[i % dotColors.size]) }
            dots.add(dv)
            dotsBox.addView(dv, lp(width = 6, height = 6).apply { if (i > 0) leftMargin = dp(4) })
        }
        activityDots = dots
        activityRow!!.addView(dotsBox, lp(end = 10, width = -2))
        activityLabel = closeable(text("", 13f, color(R.color.text), medium = true)).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        activityRow!!.addView(activityLabel, LinearLayout.LayoutParams(0, -2, 1f))
        activityElapsed = closeable(text("", 12.5f, color(R.color.muted), mono = true)).apply { setPadding(dp(8), 0, dp(2), 0) }
        activityRow!!.addView(activityElapsed, lp(width = -2))
        activityRow!!.addView(icon(R.drawable.ic_chevron_right, 13, color(R.color.extra_muted)), lp(start = 2, width = 13, height = 13))
        footer.addView(activityRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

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

        // 待发送附件预览条（横向可滚动的小卡片）
        attachRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        val attachScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(attachRow, ViewGroup.LayoutParams(-2, -2))
        }
        footer.addView(attachScroll, LinearLayout.LayoutParams(-1, -2))

        // / 斜杠命令补全列表（输入以 / 开头时显示在输入框上方）
        slashPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        footer.addView(slashPanel, LinearLayout.LayoutParams(-1, -2))

        cbox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(8))
            background = rounded(color(R.color.panel), 28, dp(1), color(R.color.border))
            elevation = dpf(4f)
        }
        input = EditText(this).apply {
            hint = "输入消息…"
            setHintTextColor(color(R.color.extra_muted))
            setTextColor(color(R.color.text))
            textSize = 15.5f
            background = null
            setPadding(dp(8), 0, dp(8), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 6
            minLines = 1
            setOnFocusChangeListener { _, has ->
                cbox.background = rounded(color(R.color.panel), 28, if (has) dp(2) else dp(1), if (has) color(R.color.border_focus) else color(R.color.border))
            }
            tintInput(this)
        }
        cbox.addView(input, LinearLayout.LayoutParams(-1, -2))
        // 斜杠命令补全：输入内容以 / 开头时刷新列表；回车键在面板打开时先用于补全选中项
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (!slashSuppressWatcher) renderSlashPanel()
            }
        })
        input.setOnKeyListener { _, keyCode, ev ->
            if (ev.action == android.view.KeyEvent.ACTION_DOWN && slashPanelOpen()) {
                val n = slashItems.size
                when (keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { slashSel = (slashSel + 1) % n; renderSlashPanel(); return@setOnKeyListener true }
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> { slashSel = (slashSel + n - 1) % n; renderSlashPanel(); return@setOnKeyListener true }
                    android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> { pickSlash(slashSel); return@setOnKeyListener true }
                }
            }
            false
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(0, dp(4), 0, 0)
        }
        // 加号：上传文件 / 拍照 / 图片（展开选择）
        val plusBtn = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.surface2))
            isClickable = true; isFocusable = true
            setOnClickListener { showAttachMenu() }
            addView(icon(R.drawable.ic_plus, 18, color(R.color.muted)), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        }
        addPressScale(plusBtn, 0.92f)
        toolbar.addView(plusBtn, lp(width = 36, height = 36))
        // 审批模式选择（点击弹菜单）
        modeBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rippleBg(Color.TRANSPARENT, 999)
            isClickable = true; isFocusable = true
            setOnClickListener { showModeMenu() }
        }
        modeLabel = closeable(text(modeLabels[0], 13f, color(R.color.muted), medium = true))
        modeBtn.addView(modeLabel)
        modeBtn.addView(icon(R.drawable.ic_chevron_down, 14, color(R.color.muted)), lp(start = 3))
        addPressScale(modeBtn, 0.94f)
        toolbar.addView(modeBtn, lp(start = 4))
        toolbar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        // 中断（停止）圆钮：运行中才显示
        intBtn = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.surface2))
            isClickable = true; isFocusable = true
            visibility = View.GONE
            setOnClickListener { send(JSONObject().put("type", "interrupt")) }
            addView(icon(R.drawable.ic_stop, 14, color(R.color.text)), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        }
        addPressScale(intBtn, 0.92f)
        toolbar.addView(intBtn, lp(end = 8, width = 38, height = 38))

        sendIcon = icon(R.drawable.ic_arrow_up, 19, onAccent())
        sendBtn = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.accent))
            elevation = dpf(2f)
            isClickable = true; isFocusable = true
            setOnClickListener { sendInput() }
            addView(sendIcon, FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
        }
        addPressScale(sendBtn, 0.90f)
        toolbar.addView(sendBtn, lp(width = 38, height = 38))
        cbox.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        footer.addView(cbox, LinearLayout.LayoutParams(-1, -2))

        // 底部 chips（和 Claude 桌面端一致）：项目 · 位置 · 分支 · 模型/思考强度/Ultracode · 上下文用量，点击各自展开
        val cRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        chipsRow = cRow
        fun chip(iconRes: Int, label: String, onClick: () -> Unit): TextView {
            val tv = text(label, 12f, color(R.color.muted), medium = true).apply {
                setOnClickListener { onClick() }
                isClickable = true; isFocusable = true
                setPadding(dp(11), dp(7), dp(11), dp(7))
                background = rippleBg(color(R.color.surface2), 999, dp(1), color(R.color.border))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(175)
            }
            val d = resources.getDrawable(iconRes, theme).mutate()
            d.setTint(color(R.color.accent_bright))
            d.setBounds(0, 0, dp(13), dp(13))
            tv.setCompoundDrawables(d, null, null, null)
            tv.compoundDrawablePadding = dp(6)
            addPressScale(tv, 0.94f)
            return tv
        }
        chipFolder = chip(R.drawable.ic_folder, "项目", { openRightPanel("files") })
        cRow.addView(chipFolder, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        chipLocation = chip(R.drawable.ic_server, "本地", { openRightPanel("actions") })
        cRow.addView(chipLocation, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        chipBranch = chip(R.drawable.ic_git_branch, "branch", { openRightPanel("git"); send(JSONObject().put("type", "get_git")) })
        cRow.addView(chipBranch, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        chipModel = chip(R.drawable.ic_spark_tiny, "模型", { showModelMenu() })
        cRow.addView(chipModel, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        chipContext = chip(R.drawable.ic_gauge, "上下文 —", { openRightPanel("context"); send(JSONObject().put("type", "get_context_usage")) })
        cRow.addView(chipContext, LinearLayout.LayoutParams(-2, -2))
        val chipsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(cRow, ViewGroup.LayoutParams(-2, -2))
        }
        footer.addView(chipsScroll, LinearLayout.LayoutParams(-1, -2))

        footerWrap.addView(footer, fplp(chatW + 16, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = 0))
        col.addView(footerWrap, LinearLayout.LayoutParams(-1, -2))
        return col
    }

    /** 审批模式弹层：按当前主题自绘的浮层卡片（不用系统 PopupMenu——它按固定深色 Material 主题画，浅色下会弹成黑底）。 */
    private fun showModeMenu() {
        hideOverlay(instant = true)
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = rounded(color(R.color.panel), 20, dp(1), color(R.color.border_accent))
            elevation = dpf(10f)
            isClickable = true
            setOnClickListener { }
        }
        modes.forEachIndexed { i, m ->
            val selected = m == serverMode
            val danger = m == "bypassPermissions"
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(12), 0)
                background = rippleBg(if (selected) tintAlpha(color(R.color.accent), 36) else Color.TRANSPARENT, 14)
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
        val hostW = if (rootHost.width > 0) rootHost.width else screenW
        val left = (locBtn[0] - locRoot[0]).coerceIn(margin, maxOf(margin, hostW - menuW - margin))
        val top = maxOf(margin, locBtn[1] - locRoot[1] - card.measuredHeight - dp(6))
        scrim.addView(card, FrameLayout.LayoutParams(menuW, -2, Gravity.TOP or Gravity.START).apply { leftMargin = left; topMargin = top })
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
    }

    // ---------------------------------------------------------------- 左侧抽屉（会话记录，按桌面端分组）
    private fun toggleDrawer() {
        if (drawerScrim != null) closeDrawer() else openDrawer()
    }

    private fun openDrawer() {
        if (drawerScrim != null) return
        closeRightPanel(instant = true)
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            alpha = 0f
            isClickable = true
            setOnClickListener { closeDrawer() }
        }
        val panelW = minOf(screenW - dp(44), dp(330))
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedCorners(color(R.color.sidebar), 0, 24, 24, 0, dp(1), color(R.color.border))
            elevation = dpf(14f)
            isClickable = true
            setOnClickListener { }
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(2), dp(10))
        }
        head.addView(icon(R.drawable.ic_menu, 18, color(R.color.accent_bright)), lp(end = 10, width = 18, height = 18))
        head.addView(closeable(text("对话记录", 17f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(iconBtn(R.drawable.ic_refresh, color(R.color.muted), size = 36, iconSize = 18) { send(JSONObject().put("type", "list_sessions")) })
        head.addView(iconBtn(R.drawable.ic_x, color(R.color.muted), size = 36, iconSize = 18) { closeDrawer() })
        panel.addView(head, LinearLayout.LayoutParams(-1, -2))
        panel.addView(divider(), lp(width = -1, height = 1))
        panel.addView(buildSearchBox("搜索对话（含已归档）…", drawerFilter, compact = true) { q -> drawerFilter = q; renderDrawer() }, lp(start = 4, end = 4, top = 8, bottom = 4, width = -1))
        val sv = tidyScroll(ScrollView(this).apply { isFillViewport = true })
        drawerSessions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(14)) }
        sv.addView(drawerSessions, ViewGroup.LayoutParams(-1, -2))
        panel.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        // 底部：M3 胶囊新建按钮 + 返回会话列表 + 设置
        val foot = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(8), dp(4), dp(4)) }
        val newBtn = text("＋ 新建对话", 13.5f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rippleBg(color(R.color.accent), 999)
            elevation = dpf(2f)
            isClickable = true; isFocusable = true
            setOnClickListener { closeDrawer(); showNewSessionDialog() }
        }
        addPressScale(newBtn, 0.96f)
        foot.addView(newBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4) })
        foot.addView(iconBtn(R.drawable.ic_list, color(R.color.muted), size = 38, iconSize = 18) { closeDrawer(); goToList() })
        foot.addView(iconBtn(R.drawable.ic_settings, color(R.color.muted), size = 38, iconSize = 18) { closeDrawer(); openSettings() })
        panel.addView(divider(), lp(width = -1, height = 1))
        panel.addView(foot, LinearLayout.LayoutParams(-1, -2))

        scrim.addView(panel, FrameLayout.LayoutParams(panelW, -1, Gravity.START))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        drawerScrim = scrim
        drawerBox = panel
        scrim.animate().alpha(1f).setDuration(220).setInterpolator(m3Standard).start()
        slideInFromLeft(panel)
        renderDrawer()
    }

    private fun closeDrawer(instant: Boolean = false) {
        val scrim = drawerScrim ?: return
        drawerScrim = null; drawerBox = null; drawerSessions = null; drawerFilter = ""
        if (instant) { (scrim.parent as? ViewGroup)?.removeView(scrim); return }
        val panel = scrim.getChildAt(0)
        panel?.animate()?.translationX(-dpf(340f))?.setDuration(220)?.setInterpolator(m3EmphasizedAccel)?.start()
        scrim.animate().alpha(0f).setDuration(220).setInterpolator(m3EmphasizedAccel).withEndAction { (scrim.parent as? ViewGroup)?.removeView(scrim) }.start()
    }

    private fun showChatLoading(title: String = "") {
        showScreen("chat")
        if (::titleText.isInitialized) titleText.text = title.ifEmpty { "加载中…" }
        if (::meta.isInitialized) meta.text = "正在加载对话…"
        clearMessages()
        hidePlan() // 切会话加载期间先收起上一个会话的计划表，新会话的 attached.plan 到达后再显示
        resetBgTasks() // 后台任务表同理，新会话的 attached.bg_tasks 到达后再显示
        val lv = chatLoadingView ?: return
        lv.animate().cancel()
        lv.alpha = 0f
        lv.visibility = View.VISIBLE
        lv.animate().alpha(1f).setDuration(160).setInterpolator(m3Standard).start()
    }

    private fun hideChatLoading() {
        val lv = chatLoadingView ?: return
        lv.animate().cancel()
        if (lv.visibility == View.VISIBLE) {
            lv.animate().alpha(0f).setDuration(140).setInterpolator(m3Standard).withEndAction {
                lv.visibility = View.GONE
                lv.alpha = 1f
            }.start()
        } else {
            lv.visibility = View.GONE
        }
    }

    private fun cancelChatLoading() {
        hideChatLoading()
        if (::meta.isInitialized && meta.text.toString() == "正在加载对话…") meta.text = ""
    }

    private fun renderDrawer() {
        val box = drawerSessions ?: return
        renderGroupedSessions(box, drawerExpanded, inDrawer = true)
    }

    private fun filterSessions(list: List<JSONObject>, query: String): List<JSONObject> {
        val kw = query.trim().lowercase()
        if (kw.isEmpty()) return list
        return list.filter {
            it.optString("name").lowercase().contains(kw) ||
            it.optString("project").lowercase().contains(kw) ||
            it.optString("cwd").lowercase().contains(kw) ||
            it.optString("env").lowercase().contains(kw)
        }
    }

    private fun buildSearchBox(hint: String, initial: String, compact: Boolean = false, onQuery: (String) -> Unit): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(color(R.color.surface2), if (compact) 10 else 12, dp(1), color(R.color.border))
            setPadding(dp(10), dp(if (compact) 4 else 6), dp(6), dp(if (compact) 4 else 6))
        }
        box.addView(icon(R.drawable.ic_search, if (compact) 15 else 16, color(R.color.extra_muted)), lp(end = 8, width = if (compact) 15 else 16, height = if (compact) 15 else 16))
        val et = EditText(this).apply {
            this.hint = hint
            setText(initial)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 13f else 13.5f)
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.extra_muted))
            background = null
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setPadding(0, dp(2), 0, dp(2))
        }
        val clearBtn = iconBtn(R.drawable.ic_x, color(R.color.muted), size = if (compact) 26 else 28, iconSize = 14) { et.setText("") }.apply {
            visibility = if (initial.isNotEmpty()) View.VISIBLE else View.GONE
        }
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString() ?: ""
                clearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                onQuery(q)
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        box.addView(et, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(clearBtn)
        return box
    }

    /** 把会话按桌面端分组渲染到对话记录抽屉（默认全部折叠、不加载已归档；搜索时包含已归档并自动展开）。 */
    private fun renderGroupedSessions(box: LinearLayout, expanded: HashSet<String>, inDrawer: Boolean) {
        box.removeAllViews()
        val items = lastSessionsItems
        if (items == null || items.length() == 0) {
            box.addView(text(if (items == null) "加载中…" else "没有找到会话", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        val query = if (inDrawer) drawerFilter else listFilter
        val hasQuery = query.trim().isNotEmpty()
        // 默认过滤掉已归档对话；搜索时纳入已归档以便搜出历史归档会话
        val raw = ArrayList<JSONObject>()
        for (i in 0 until items.length()) {
            val obj = items.getJSONObject(i)
            if (hasQuery || !obj.optBoolean("archived")) raw.add(obj)
        }
        val all = filterSessions(raw, query)
        if (all.isEmpty()) {
            box.addView(text(if (hasQuery) "没有匹配的会话" else "没有找到会话", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        val running = all.filter { it.optBoolean("live") && !it.optBoolean("archived") }
        val pinned = all.filter { it.optBoolean("pinned") && !it.optBoolean("archived") }
        val archived = if (hasQuery) all.filter { it.optBoolean("archived") } else emptyList()
        val sections = ArrayList<Pair<String, String>>() // (group_id, name)
        val sec = lastSections
        if (sec != null) for (i in 0 until sec.length()) { val s = sec.getJSONObject(i); if (s.optString("kind") == "manual" && s.optString("name").isNotEmpty()) sections.add(s.optString("id") to s.optString("name")) }
        val grp = lastGroups
        if (sections.isEmpty() && grp != null) for (i in 0 until grp.length()) { val g = grp.getJSONObject(i); sections.add(g.optString("id") to g.optString("name")) }
        val groupedIds = sections.map { it.first }.toSet()
        val ungrouped = all.filter { !it.optBoolean("archived") && !it.optBoolean("pinned") && (it.optString("group_id").isEmpty() || !groupedIds.contains(it.optString("group_id"))) }

        fun sorted(list: List<JSONObject>): List<JSONObject> = list.sortedWith(compareByDescending<JSONObject> { it.optBoolean("live") }.thenByDescending { it.optLong("updated_at", 0) })
        fun sortedRunning(list: List<JSONObject>): List<JSONObject> = list.sortedWith(compareByDescending<JSONObject> { it.optString("status") == "busy" }.thenByDescending { it.optLong("updated_at", 0) })
        fun addGroup(key: String, title: String, iconRes: Int, list: List<JSONObject>, count: Int = list.size) {
            if (list.isEmpty()) return
            val isCollapsed = !hasQuery && !expanded.contains(key)
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(12), dp(8), dp(6))
                isClickable = true; isFocusable = true
                background = rippleBg(Color.TRANSPARENT, 8)
                setOnClickListener { if (isCollapsed) expanded.add(key) else expanded.remove(key); if (inDrawer) renderDrawer() else renderSessions(lastSessionsItems) }
            }
            head.addView(icon(if (isCollapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, 12, color(R.color.extra_muted)), lp(end = 4, width = 12, height = 12))
            head.addView(icon(iconRes, 13, if (key == "pinned") color(R.color.accent_bright) else color(R.color.muted)), lp(end = 6, width = 13, height = 13))
            head.addView(closeable(text(title, 13f, color(R.color.muted), medium = true)))
            head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            head.addView(closeable(text("$count", 12f, color(R.color.extra_muted))))
            box.addView(head, lp(width = -1))
            if (isCollapsed) return
            for (rt in threadRows(sorted(list))) {
                box.addView(buildSessionRow(rt.item, rt.depth, rt.hasKids, rt.expanded) { if (rowCollapsed.contains(rt.toggleKey)) rowCollapsed.remove(rt.toggleKey) else rowCollapsed.add(rt.toggleKey); if (inDrawer) renderDrawer() else renderSessions(lastSessionsItems) }, lp(width = -1))
            }
        }

        var runningSeparatorIdx = -1
        if (running.isNotEmpty()) {
            val isCollapsed = !hasQuery && drawerRunningCollapsed
            val hasBusy = running.any { it.optString("status") == "busy" }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(6))
                isClickable = true; isFocusable = true
                background = rippleBg(Color.TRANSPARENT, 8)
                setOnClickListener { drawerRunningCollapsed = !drawerRunningCollapsed; if (inDrawer) renderDrawer() else renderSessions(lastSessionsItems) }
            }
            head.addView(icon(if (isCollapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, 12, color(R.color.dot_running)), lp(end = 6, width = 12, height = 12))
            head.addView(View(this).apply { background = oval(if (hasBusy) color(R.color.dot_running) else color(R.color.dot_success)) }, lp(end = 6, width = 8, height = 8))
            head.addView(closeable(text("运行中", 13f, color(R.color.dot_running), medium = true)))
            head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            head.addView(closeable(text("${running.size}", 12f, color(R.color.dot_running), medium = true)))
            box.addView(head, lp(width = -1))
            if (!isCollapsed) {
                for (rt in threadRows(sortedRunning(running))) {
                    box.addView(buildSessionRow(rt.item, rt.depth, rt.hasKids, rt.expanded) { if (rowCollapsed.contains(rt.toggleKey)) rowCollapsed.remove(rt.toggleKey) else rowCollapsed.add(rt.toggleKey); if (inDrawer) renderDrawer() else renderSessions(lastSessionsItems) }, lp(bottom = 4, width = -1))
                }
            }
            box.addView(divider(), lp(start = 6, end = 6, top = 6, bottom = 2, width = -1, height = 1))
            runningSeparatorIdx = box.childCount - 1
        }

        addGroup("pinned", "置顶", R.drawable.ic_pin, pinned)
        for ((gid, name) in sections) {
            val list = all.filter { !it.optBoolean("archived") && !it.optBoolean("pinned") && it.optString("group_id") == gid }
            addGroup("g:" + gid, name, R.drawable.ic_folder, list)
        }
        val buckets = folderBuckets(ungrouped)
        if (buckets != null) {
            if (buckets.size <= 1 && buckets[0].key.startsWith("none:")) addGroup("sessions", if (pinned.isEmpty() && sections.isEmpty()) "会话" else "未分组", R.drawable.ic_clock, ungrouped)
            else for (b in buckets) addGroup("f:" + b.key, b.name, bucketIcon(b.key), b.list)
        } else {
            addGroup("sessions", if (pinned.isEmpty() && sections.isEmpty()) "会话" else "未分组", R.drawable.ic_clock, ungrouped)
        }
        if (archived.isNotEmpty()) addGroup("archived", "已归档", R.drawable.ic_archive, archived)
        // 「运行中」后面没有其他分组时不画分隔线（与 Web 端 gIdx < groups.length - 1 一致）
        if (runningSeparatorIdx == box.childCount - 1) box.removeViewAt(runningSeparatorIdx)
    }

    /** 某个会话的「⋯」操作菜单：重命名 / 置顶 / 归档 / 移动到分组 / Fork / 删除。 */
    private fun showSessionMenu(it: JSONObject) {
        hideOverlay()
        val sid = it.optString("session_id")
        val name = it.optString("name")
        val pinned = it.optBoolean("pinned")
        val archived = it.optBoolean("archived")
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true
            setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(8), dp(6), dp(6))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border_accent))
            isClickable = true; setOnClickListener { }
        }
        val title = closeable(text(if (name.isNotEmpty()) name else "会话 " + sid.take(8), 14f, color(R.color.text), medium = true)).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(title, lp(start = 10, end = 10, top = 4, bottom = 6, width = -1))
        fun row(iconRes: Int, label: String, danger: Boolean = false, onClick: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                background = rippleBg(Color.TRANSPARENT, 10)
                isClickable = true; isFocusable = true
                setOnClickListener { hideOverlay(); onClick() }
            }
            r.addView(icon(iconRes, 16, if (danger) color(R.color.err) else color(R.color.muted)), lp(end = 12, width = 16, height = 16))
            r.addView(closeable(text(label, 14f, if (danger) color(R.color.err) else color(R.color.text))))
            card.addView(r, LinearLayout.LayoutParams(-1, dp(44)))
        }
        row(R.drawable.ic_pencil, "重命名") { showRenameDialog(sid, name) }
        row(if (pinned) R.drawable.ic_unpin else R.drawable.ic_pin, if (pinned) "取消置顶" else "置顶") {
            send(JSONObject().put("type", "pin_session").put("session_id", sid).put("pinned", !pinned))
        }
        row(if (archived) R.drawable.ic_restore else R.drawable.ic_archive, if (archived) "取消归档" else "归档") {
            send(JSONObject().put("type", "archive_session").put("session_id", sid).put("archived", !archived))
        }
        row(R.drawable.ic_folder, "移动到分组…") { showGroupPicker(sid, it.optString("group_id")) }
        row(R.drawable.ic_git_branch, "Fork 副本（在手机续接）") {
            send(JSONObject().put("type", "fork_session").put("session_id", sid))
        }
        row(R.drawable.ic_trash, "删除", danger = true) {
            send(JSONObject().put("type", "delete_session").put("session_id", sid))
            if (screen == "chat" && activeSid == sid) goToList()
        }
        val cardW = minOf(screenW - dp(40), dp(360))
        scrim.addView(card, FrameLayout.LayoutParams(cardW, -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
    }

    private fun showRenameDialog(sid: String, current: String) {
        hideOverlay()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true; setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border_accent))
            isClickable = true; setOnClickListener { }
        }
        card.addView(text("重命名对话", 17f, color(R.color.text), medium = true), lp(width = -1))
        val edit = EditText(this).apply {
            hint = "会话标题"
            setHintTextColor(color(R.color.extra_muted)); setTextColor(color(R.color.text))
            textSize = 15f; isSingleLine = true
            setText(current); setSelection(text.length)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(color(R.color.surface2), 12, dp(1), Color.TRANSPARENT)
            setOnFocusChangeListener { _, has -> background = rounded(color(R.color.surface2), 12, dp(1), if (has) color(R.color.border_focus) else Color.TRANSPARENT) }
            tintInput(this)
        }
        card.addView(edit, lp(top = 14, width = -1))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        actions.addView(text("取消", 14f, color(R.color.text), medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); background = rippleBg(color(R.color.surface2), 12)
            isClickable = true; isFocusable = true; setOnClickListener { hideOverlay() }
        }, lp(height = 38, width = -2))
        actions.addView(text("保存", 14f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(18), 0, dp(18), 0); background = rippleBg(color(R.color.accent), 12)
            isClickable = true; isFocusable = true
            setOnClickListener {
                val n = edit.text.toString().trim(); if (n.isNotEmpty()) { send(JSONObject().put("type", "rename_session").put("session_id", sid).put("name", n)); hideOverlay() }
            }
        }, lp(start = 8, height = 38, width = -2))
        card.addView(actions, lp(top = 16, width = -1))
        scrim.addView(card, FrameLayout.LayoutParams(minOf(screenW - dp(48), dp(420)), -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
        edit.requestFocus()
        edit.post { (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun showGroupPicker(sid: String, currentGroup: String) {
        hideOverlay()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true; setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(12), dp(6), dp(8))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border_accent))
            isClickable = true; setOnClickListener { }
        }
        card.addView(closeable(text("移动到分组", 15f, color(R.color.text), medium = true)), lp(start = 10, bottom = 6))
        val list = ArrayList<Pair<String, String>>()
        val grp = lastGroups
        if (grp != null) for (i in 0 until grp.length()) list.add(grp.getJSONObject(i).optString("id") to grp.getJSONObject(i).optString("name"))
        list.add("__none" to "未分组")
        for ((gid, gname) in list) {
            val selected = (gid == "__none" && currentGroup.isEmpty()) || gid == currentGroup
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                background = rippleBg(Color.TRANSPARENT, 10)
                isClickable = true; isFocusable = true
                setOnClickListener { hideOverlay(); send(JSONObject().put("type", "move_session").put("session_id", sid).put("group_id", gid)) }
            }
            r.addView(icon(if (gid == "__none") R.drawable.ic_clock else R.drawable.ic_folder, 15, color(R.color.muted)), lp(end = 10, width = 15, height = 15))
            r.addView(closeable(text(gname, 14f, color(R.color.text))), LinearLayout.LayoutParams(0, -2, 1f))
            if (selected) r.addView(icon(R.drawable.ic_check, 15, color(R.color.accent_bright)), lp(width = 15, height = 15))
            card.addView(r, LinearLayout.LayoutParams(-1, dp(44)))
        }
        scrim.addView(card, FrameLayout.LayoutParams(minOf(screenW - dp(48), dp(360)), -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
    }

    // ---------------------------------------------------------------- 底部 chips 弹层（模型/思考强度/Ultracode）
    private val effortLabels = mapOf("low" to "Low", "medium" to "Medium", "high" to "High", "xhigh" to "Extra", "max" to "Max")

    private fun showModelMenu() {
        hideOverlay()
        val scrim = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT); isClickable = true; setOnClickListener { hideOverlay() } }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border_accent))
            isClickable = true; setOnClickListener { }
        }
        card.addView(closeable(text("模型", 12f, color(R.color.muted), medium = true)), lp(start = 8, bottom = 4))
        val modelsArr = models
        val curBase = sessionModel.replace(Regex("\\[[^\\]]*\\]$"), "")
        val canForkNow = activeSid.isNotEmpty()
        if (modelsArr != null && modelsArr.length() > 0) {
            for (i in 0 until modelsArr.length()) {
                val m = modelsArr.getJSONObject(i)
                val id = m.optString("id")
                val label = m.optString("label").ifEmpty { m.optString("name", id) }
                val base = id.replace(Regex("\\[[^\\]]*\\]$"), "")
                val selected = curBase.isNotEmpty() && (base == curBase || m.optString("alias") == curBase)
                val clickable = canChangeModel || canForkNow
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = if (clickable) rippleBg(if (selected) color(R.color.surface2) else Color.TRANSPARENT, 10) else rounded(if (selected) color(R.color.surface2) else Color.TRANSPARENT, 10)
                    isClickable = clickable; isFocusable = clickable
                    if (clickable) setOnClickListener {
                        hideOverlay()
                        if (canChangeModel) send(JSONObject().put("type", "set_model").put("model", id))
                        else showForkWithConfigDialog("模型 $label") { it.put("model", id) }
                    }
                }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(closeable(text(label, 14f, color(R.color.text), medium = selected)))
                val desc = m.optString("description")
                col.addView(closeable(text(if (desc.isNotEmpty()) desc else id, 11f, color(R.color.muted))).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                if (selected) r.addView(icon(R.drawable.ic_check, 15, color(R.color.accent_bright)), lp(start = 8, width = 15, height = 15))
                card.addView(r, lp(top = 2, width = -1))
            }
        } else {
            card.addView(closeable(text(sessionModelName.ifEmpty { sessionModel.ifEmpty { "默认模型" } }, 14f, color(R.color.text))), lp(start = 10, top = 4, bottom = 4))
        }
        card.addView(divider(), lp(top = 8, bottom = 8, width = -1, height = 1))
        card.addView(closeable(text("思考强度", 12f, color(R.color.muted), medium = true)), lp(start = 8, bottom = 4))
        val effortRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), 2, dp(4), 4) }
        val clickableEffort = canChangeEffort || canForkNow
        for (e in efforts) {
            val selected = sessionEffort == e
            val elabel = effortLabels[e] ?: e
            val b = text(elabel, 13f, if (selected) color(R.color.text) else color(R.color.muted), medium = selected).apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = if (selected) rounded(color(R.color.surface2), 10, dp(1), color(R.color.accent_bright)) else if (clickableEffort) rippleBg(Color.TRANSPARENT, 10, dp(1), color(R.color.border)) else rounded(Color.TRANSPARENT, 10, dp(1), color(R.color.border))
                isClickable = clickableEffort; isFocusable = clickableEffort
                if (clickableEffort) setOnClickListener {
                    hideOverlay()
                    if (canChangeEffort) send(JSONObject().put("type", "set_effort").put("effort", e))
                    else showForkWithConfigDialog("思考强度 $elabel") { it.put("effort", e) }
                }
            }
            effortRow.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (e != efforts.first()) leftMargin = dp(4) })
        }
        card.addView(effortRow, lp(width = -1))
        card.addView(divider(), lp(top = 8, bottom = 4, width = -1, height = 1))
        // Ultracode 开关
        var ucBusy = false
        val sw = switchView(sessionUltracode)
        val ucRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = if (clickableEffort) rippleBg(Color.TRANSPARENT, 10) else rounded(Color.TRANSPARENT, 10)
            isClickable = clickableEffort; isFocusable = clickableEffort
            if (clickableEffort) setOnClickListener {
                if (ucBusy) return@setOnClickListener
                val next = !sessionUltracode
                if (canChangeEffort) {
                    ucBusy = true
                    animateSwitch(sw, next) { ucBusy = false; hideOverlay(); send(JSONObject().put("type", "set_ultracode").put("enabled", next)) }
                } else {
                    hideOverlay()
                    showForkWithConfigDialog("Ultracode " + if (next) "开启" else "关闭") { it.put("ultracode", next) }
                }
            }
        }
        val ucCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ucCol.addView(closeable(text("Ultracode", 14f, color(R.color.text), medium = true)))
        ucCol.addView(closeable(text("大任务：让 Claude 规划和运行工作流", 11f, color(R.color.muted))))
        ucRow.addView(ucCol, LinearLayout.LayoutParams(0, -2, 1f))
        ucRow.addView(sw, lp(start = 8, width = SW_W, height = SW_H))
        card.addView(ucRow, lp(width = -1))
        if (!canChangeModel || !canChangeEffort) card.addView(closeable(text("桌面端运行中：点击任意项将自动 Fork 副本并直接应用新配置（原会话不受影响；首轮对话后自动同步到桌面端侧栏）", 11f, color(R.color.extra_muted))), lp(start = 10, top = 6, end = 10, bottom = 2, width = -1))

        val menuW = minOf(screenW - dp(24), dp(340))
        card.measure(View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val locBtn = IntArray(2); (chipModel ?: chipBranch ?: rootHost).getLocationInWindow(locBtn)
        val locRoot = IntArray(2); rootHost.getLocationInWindow(locRoot)
        val margin = dp(8)
        val hostW = if (rootHost.width > 0) rootHost.width else screenW
        val left = (locBtn[0] - locRoot[0]).coerceIn(margin, maxOf(margin, hostW - menuW - margin))
        val top = maxOf(margin, locBtn[1] - locRoot[1] - card.measuredHeight - dp(8))
        scrim.addView(card, FrameLayout.LayoutParams(menuW, -2, Gravity.TOP or Gravity.START).apply { leftMargin = left; topMargin = top })
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
    }

    /** 真同步 / 只读会话点击切换模型/思考强度/Ultracode：确认后一键 Fork 副本并直接应用新配置。 */
    private fun showForkWithConfigDialog(desc: String, applyParams: (JSONObject) -> Unit) {
        if (activeSid.isEmpty()) return
        hideOverlay()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true; setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = rounded(color(R.color.panel), 22, dp(1), color(R.color.border_accent))
            elevation = dpf(10f)
            isClickable = true; setOnClickListener { }
        }
        card.addView(closeable(text("切换为「$desc」", 17f, color(R.color.text), medium = true)), lp(width = -1))
        card.addView(closeable(text("桌面端正在运行此会话，原进程不支持直接修改模型配置。点「Fork 并切换」将自动从当前进度派生手机副本并应用新配置，桌面端原会话不受影响；发出第一条消息后会自动同步到桌面端侧栏。", 13.5f, color(R.color.muted)).apply {
            setLineSpacing(dpf(3f), 1f)
        }), lp(top = 10, width = -1))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        actions.addView(text("取消", 14f, color(R.color.text), medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); background = rippleBg(color(R.color.surface2), 999)
            isClickable = true; isFocusable = true; setOnClickListener { hideOverlay() }
        }, lp(height = 38, width = -2))
        actions.addView(text("Fork 并切换", 14f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(18), 0, dp(18), 0); background = rippleBg(color(R.color.accent), 999)
            isClickable = true; isFocusable = true
            setOnClickListener {
                hideOverlay()
                val req = JSONObject().put("type", "fork_session").put("session_id", activeSid)
                applyParams(req)
                send(req)
            }
        }, lp(start = 8, height = 38, width = -2))
        card.addView(actions, lp(top = 18, width = -1))
        scrim.addView(card, FrameLayout.LayoutParams(minOf(screenW - dp(40), dp(420)), -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
    }

    // ---------------------------------------------------------------- 附件：拍照 / 图片 / 文件
    private fun showAttachMenu() {
        hideOverlay()
        if (!writableMode) { addSystem("当前会话只读：Fork 到手机后再发送附件"); return }
        val scrim = FrameLayout(this).apply { setBackgroundColor(if (palette.light) 0x55000000 else 0x88000000.toInt()); isClickable = true; setOnClickListener { hideOverlay() } }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(8))
            background = rounded(color(R.color.panel), 18, dp(1), color(R.color.border_accent))
            isClickable = true; setOnClickListener { }
        }
        fun row(iconRes: Int, title: String, desc: String, onClick: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rippleBg(Color.TRANSPARENT, 12)
                isClickable = true; isFocusable = true
                setOnClickListener { hideOverlay(); onClick() }
            }
            val ib = FrameLayout(this).apply { background = rounded(color(R.color.surface2), 10); addView(icon(iconRes, 18, color(R.color.text)), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)) }
            r.addView(ib, lp(width = 36, height = 36))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(closeable(text(title, 14f, color(R.color.text), medium = true)))
            col.addView(closeable(text(desc, 11f, color(R.color.muted))), lp(top = 2))
            r.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
            card.addView(r, lp(width = -1))
        }
        row(R.drawable.ic_camera, "拍照", "用相机拍一张照片发给 Claude") { takePhoto() }
        row(R.drawable.ic_image, "选择图片", "从相册选择图片（可多选）") { pickImage() }
        row(R.drawable.ic_paperclip, "选择文件", "上传任意文件（文本/代码/PDF 等）") { pickFile() }
        scrim.addView(card, FrameLayout.LayoutParams(minOf(screenW - dp(24), dp(340)), -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12) })
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
    }

    private fun takePhoto() {
        try {
            val name = "cam_" + System.currentTimeMillis() + ".jpg"
            pendingCamName = name
            pendingCamUri = AttachmentProvider.uriFor(name)
            val it = android.content.Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            it.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, pendingCamUri)
            it.addFlags(android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivityForResult(it, TAKE_PHOTO)
        } catch (e: Exception) { addSystem("无法打开相机: " + e.message, true) }
    }

    private fun pickImage() {
        try {
            val it = android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            startActivityForResult(android.content.Intent.createChooser(it, "选择图片"), PICK_IMAGE)
        } catch (e: Exception) { addSystem("无法打开相册: " + e.message, true) }
    }

    private fun pickFile() {
        try {
            val it = android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
                type = "*/*"
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(android.content.Intent.createChooser(it, "选择文件"), PICK_FILE)
        } catch (e: Exception) { addSystem("无法打开文件选择器: " + e.message, true) }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        try {
            if (requestCode == TAKE_PHOTO) {
                val uri = pendingCamUri ?: return
                val f = java.io.File(AttachmentProvider.cameraDir(this), pendingCamName)
                if (f.exists() && f.length() > 0) addAttachmentFromUri(uri, pendingCamName, "image/jpeg", "image")
                pendingCamUri = null
                return
            }
            if (resultCode != RESULT_OK || data == null) return
            if (requestCode == PICK_IMAGE) {
                val clip = data.clipData
                if (clip != null && clip.itemCount > 0) {
                    for (i in 0 until minOf(clip.itemCount, 6)) { val u = clip.getItemAt(i).uri; addAttachmentFromUri(u, null, null, "image") }
                } else data.data?.let { addAttachmentFromUri(it, null, null, "image") }
            } else if (requestCode == PICK_FILE) {
                data.data?.let { addAttachmentFromUri(it, null, null, "file") }
            }
        } catch (e: Exception) { addSystem("读取附件失败: " + e.message, true) }
    }

    private fun decodeSampledBitmap(uri: android.net.Uri, maxDim: Int): android.graphics.Bitmap? {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
        val w = opts.outWidth; val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > maxDim * 2 || (h / sample) > maxDim * 2) sample *= 2
        val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, decOpts) }
    }

    private fun decodeSampledBytes(bytes: ByteArray, maxDim: Int): android.graphics.Bitmap? {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val w = opts.outWidth; val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > maxDim * 2 || (h / sample) > maxDim * 2) sample *= 2
        val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
    }

    private fun readStreamUpTo(ins: java.io.InputStream, maxBytes: Int): ByteArray? {
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    /** 从 content:// 异步读附件（不阻塞主线程、不 OOM）：图片按采样率解码并压缩成 JPEG（≤1568px）；文件流式限额（≤8MB）。 */
    private fun addAttachmentFromUri(uri: android.net.Uri, fallbackName: String?, fallbackMime: String?, kindHint: String) {
        ioExec.execute {
            try {
                val cr = contentResolver
                var name = fallbackName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "附件"
                var mime = fallbackMime ?: cr.getType(uri) ?: ""
                var reportedSize = -1L
                try {
                    cr.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val n = c.getString(0); if (!n.isNullOrEmpty()) name = n
                            if (!c.isNull(1)) reportedSize = c.getLong(1)
                        }
                    }
                } catch (_: Exception) {}
                val isImage = kindHint == "image" || mime.startsWith("image/")
                if (isImage) {
                    val bmp = try { decodeSampledBitmap(uri, 1568) } catch (_: Throwable) { null }
                    if (bmp != null) {
                        val maxDim = 1568
                        val scale = minOf(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height))
                        val outBmp = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true) else bmp
                        val bos = java.io.ByteArrayOutputStream()
                        outBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 84, bos)
                        if (outBmp !== bmp) bmp.recycle()
                        outBmp.recycle()
                        val bytes = bos.toByteArray()
                        val finalName = if (!name.contains('.')) "$name.jpg" else name
                        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                        main.post { if (!isFinishing && !isDestroyed) addAttachmentEncoded("image", finalName, "image/jpeg", b64) }
                        return@execute
                    }
                    main.post { if (!isFinishing && !isDestroyed) addSystem("无法解码图片", true) }
                    return@execute
                }
                if (reportedSize > 8L * 1024L * 1024L) {
                    main.post { if (!isFinishing && !isDestroyed) addSystem("文件太大（>8MB），请选择更小的文件", true) }
                    return@execute
                }
                val raw = cr.openInputStream(uri)?.use { readStreamUpTo(it, 8 * 1024 * 1024) }
                if (raw == null) {
                    main.post { if (!isFinishing && !isDestroyed) addSystem("文件太大（>8MB）或无法读取", true) }
                    return@execute
                }
                val b64 = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)
                val finalKind = if (mime.startsWith("image/")) "image" else "file"
                val finalMime = mime.ifEmpty { "application/octet-stream" }
                main.post { if (!isFinishing && !isDestroyed) addAttachmentEncoded(finalKind, name, finalMime, b64) }
            } catch (t: Throwable) {
                main.post { if (!isFinishing && !isDestroyed) addSystem("读取附件失败: ${t.message ?: t.javaClass.simpleName}", true) }
            }
        }
    }

    private fun addAttachmentEncoded(kind: String, name: String, mime: String, b64: String) {
        if (attachments.size >= 8) { addSystem("一次最多 8 个附件", true); return }
        attachments.add(JSONObject().put("kind", kind).put("name", name).put("mime", mime).put("data", b64))
        renderAttachments()
    }

    private fun addAttachment(kind: String, name: String, mime: String, bytes: ByteArray) {
        if (attachments.size >= 8) { addSystem("一次最多 8 个附件", true); return }
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        addAttachmentEncoded(kind, name, mime, b64)
    }

    // ---------------------------------------------------------------- 气泡里的图片附件：缩略图 / 按需取图 / 大图查看
    /** 把 ImageView 登记到某个附件 id 下：位图已在缓存 → 立刻显示并接上点击事件；否则向后端请求一次。 */
    private fun attachImageSlot(id: String, iv: ImageView, host: View) {
        val cached = attBitmapCache[id]
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(R.drawable.ic_image)
        iv.setColorFilter(color(R.color.muted))
        attImageViews.getOrPut(id) { ArrayList() }.add(iv to host)
        if (attRequested.add(id)) send(JSONObject().put("type", "get_attachment").put("id", id))
    }

    /** 收到后端 attachment_data：后台线程采样解码，主线程填进等待中的 ImageView，避免主线程卡顿与 OOM。 */
    private fun onAttachmentData(ev: JSONObject) {
        val id = ev.optString("id", "")
        val data = ev.optString("data", "")
        if (id.isEmpty()) return
        if (!ev.optBoolean("ok", false) || data.isEmpty()) {
            attImageViews.remove(id)?.forEach { (iv, _) -> iv.setImageResource(R.drawable.ic_image) }
            attRequested.remove(id)
            if (id == pendingAttViewerId) {
                pendingAttViewerId = ""; pendingAttViewerName = ""
                addSystem("取回图片失败：服务端没有这张图的数据", true)
            }
            return
        }
        ioExec.execute {
            val bmp = try {
                val bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                if (bytes.isNotEmpty()) decodeSampledBytes(bytes, 1600) else null
            } catch (_: Throwable) { null }
            main.post {
                if (isFinishing || isDestroyed) return@post
                if (bmp == null) {
                    attImageViews.remove(id)?.forEach { (iv, _) -> iv.setImageResource(R.drawable.ic_image) }
                    attRequested.remove(id)
                    return@post
                }
                putAttBitmap(id, bmp)
                attImageViews.remove(id)?.forEach { (iv, host) ->
                    iv.clearColorFilter()
                    iv.setImageBitmap(bmp)
                    if (host != iv) {
                        val nm = host.tag as? String ?: "图片"
                        host.isClickable = true; host.isFocusable = true
                        host.setOnClickListener { showImageViewer(bmp, nm) }
                    }
                }
                if (id == pendingAttViewerId) {
                    val nm = pendingAttViewerName
                    pendingAttViewerId = ""; pendingAttViewerName = ""
                    showImageViewer(bmp, nm)
                }
            }
        }
    }

    private fun putAttBitmap(id: String, bmp: android.graphics.Bitmap) {
        attBitmapCache.remove(id)?.let { old -> attBitmapCacheBytes = (attBitmapCacheBytes - old.allocationByteCount.toLong()).coerceAtLeast(0L) }
        val addBytes = bmp.allocationByteCount.toLong().coerceAtLeast(1024L)
        val it = attBitmapCache.entries.iterator()
        while (it.hasNext() && (attBitmapCacheBytes + addBytes > ATT_CACHE_MAX_BYTES || attBitmapCache.size >= 40)) {
            val oldest = it.next()
            attBitmapCacheBytes = (attBitmapCacheBytes - oldest.value.allocationByteCount.toLong()).coerceAtLeast(0L)
            it.remove()
        }
        attBitmapCache[id] = bmp
        attBitmapCacheBytes += addBytes
    }

    /** 点击图片附件：缓存里有位图就直接弹大图；没有就向后端取一次（取到后再弹）。 */
    private fun openAttachmentImage(id: String, name: String) {
        val cached = attBitmapCache[id]
        if (cached != null) { showImageViewer(cached, name); return }
        pendingAttViewerId = id; pendingAttViewerName = name
        if (attRequested.add(id)) send(JSONObject().put("type", "get_attachment").put("id", id))
    }

    /** 全屏大图查看层：黑色遮罩 + 可滚动缩放显示的位图 + 顶部文件名与关闭按钮。 */
    private fun showImageViewer(bmp: android.graphics.Bitmap, name: String) {
        hideOverlay(instant = true)
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(0xE6000000.toInt())
            isClickable = true
            setOnClickListener { hideOverlay() }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
        }
        header.addView(closeable(text(name.ifEmpty { "图片" }, 14f, Color.WHITE, medium = true)).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val closeBtn = FrameLayout(this).apply {
            isClickable = true; isFocusable = true
            setOnClickListener { hideOverlay() }
            addView(icon(R.drawable.ic_x, 20, Color.WHITE), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        header.addView(closeBtn)
        col.addView(header, lp(width = -1))
        val iv = ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp)
            adjustViewBounds = true
            isClickable = true
            setOnClickListener { hideOverlay() }
        }
        val aw = minOf(screenW - dp(16), dp(900))
        val ah = minOf((screenH * 0.78f).toInt(), aw * 2)
        col.addView(iv, LinearLayout.LayoutParams(aw, ah).apply { gravity = Gravity.CENTER_HORIZONTAL })
        scrim.addView(col, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
    }

    private fun renderAttachments() {
        val row = attachRow ?: return
        row.removeAllViews()
        if (attachments.isEmpty()) { row.visibility = View.GONE; return }
        row.visibility = View.VISIBLE
        attachments.forEachIndexed { idx, att ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(4), dp(4), dp(4))
                background = rounded(color(R.color.surface2), 12, dp(1), color(R.color.border))
            }
            if (att.optString("kind") == "image") {
                try {
                    val bytes = android.util.Base64.decode(att.optString("data"), android.util.Base64.DEFAULT)
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val iv = ImageView(this).apply {
                        setImageBitmap(bmp); scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        background = rounded(color(R.color.surface3), 8)
                        layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                    }
                    chip.addView(iv)
                } catch (e: Exception) { chip.addView(icon(R.drawable.ic_image, 16, color(R.color.muted)), lp(width = 16, height = 16)) }
            } else chip.addView(icon(R.drawable.ic_file, 16, color(R.color.muted)), lp(width = 16, height = 16))
            val nm = att.optString("name")
            chip.addView(closeable(text(if (nm.length > 14) nm.take(12) + "…" else nm, 12f, color(R.color.text))), lp(start = 6, end = 2))
            val x = FrameLayout(this).apply {
                background = rippleCircle(Color.TRANSPARENT)
                isClickable = true; isFocusable = true
                setOnClickListener { attachments.removeAt(idx); renderAttachments() }
                addView(icon(R.drawable.ic_x, 12, color(R.color.muted)), FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER))
            }
            chip.addView(x, lp(width = 24, height = 24))
            row.addView(chip, lp(end = 6))
        }
    }

    // ---------------------------------------------------------------- 右侧面板（操作 / 文件 / Git / 上下文 / 旁聊）
    private fun openRightPanel(tab: String) {
        rightTab = tab
        if (rightScrim == null) {
            closeDrawer(instant = true)
            val scrim = FrameLayout(this).apply {
                setBackgroundColor(if (palette.light) 0x55000000 else 0x88000000.toInt())
                alpha = 0f
                isClickable = true
                setOnClickListener { closeRightPanel() }
            }
            val panelW = minOf(screenW - dp(20), dp(392))
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedCorners(color(R.color.panel), 24, 0, 0, 24, dp(1), color(R.color.border))
                elevation = dpf(14f)
                isClickable = true; setOnClickListener { }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(12), dp(8), dp(12)) }
            head.addView(closeable(text("会话详情", 17f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(iconBtn(R.drawable.ic_x, color(R.color.muted), size = 36, iconSize = 18) { closeRightPanel() })
            panel.addView(head, LinearLayout.LayoutParams(-1, -2))
            panel.addView(divider(), lp(width = -1, height = 1))
            val tabs = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = rounded(color(R.color.bg), 999, dp(1), color(R.color.border))
            }
            val tabDefs = listOf("actions" to "操作", "tasks" to "任务", "files" to "文件", "git" to "Git", "context" to "上下文", "sidechat" to "旁聊")
            for ((tid, label) in tabDefs) {
                val b = text(label, 12.5f, color(R.color.muted), medium = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(2), dp(8), dp(2), dp(8))
                    isClickable = true; isFocusable = true
                    tag = tid
                    setOnClickListener { rightTab = tid; renderRightPanel(); onRightTab(tid) }
                }
                tabs.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (tid != "actions") leftMargin = dp(2) })
            }
            panel.addView(tabs, lp(start = 12, end = 12, top = 10, bottom = 6, width = -1))
            val sv = tidyScroll(ScrollView(this).apply { isFillViewport = true })
            rightBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(6), dp(16), dp(22)) }
            sv.addView(rightBody, ViewGroup.LayoutParams(-1, -2))
            panel.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
            scrim.addView(panel, FrameLayout.LayoutParams(panelW, -1, Gravity.END))
            rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
            rightScrim = scrim; rightPanel = panel
            scrim.animate().alpha(1f).setDuration(220).setInterpolator(m3Standard).start()
            slideInFromRight(panel, panelW)
        }
        renderRightPanel()
        onRightTab(tab)
    }

    private fun onRightTab(tab: String) {
        when (tab) {
            "git" -> send(JSONObject().put("type", "get_git"))
            "files" -> { filesInfo = null; fileView = null; send(JSONObject().put("type", "list_files").put("path", "")) }
            "context" -> send(JSONObject().put("type", "get_context_usage"))
            "sidechat" -> send(JSONObject().put("type", "get_context_usage"))
        }
    }

    private fun closeRightPanel(instant: Boolean = false) {
        val scrim = rightScrim ?: return
        taskTickOn = false; main.removeCallbacks(taskTick)
        rightScrim = null; rightPanel = null; rightBody = null
        if (instant) { (scrim.parent as? ViewGroup)?.removeView(scrim); return }
        val panel = scrim.getChildAt(0)
        panel?.animate()?.translationX(panel.width.toFloat())?.setDuration(220)?.setInterpolator(m3EmphasizedAccel)?.start()
        scrim.animate().alpha(0f).setDuration(220).setInterpolator(m3EmphasizedAccel).withEndAction { (scrim.parent as? ViewGroup)?.removeView(scrim) }.start()
    }

    private fun renderRightPanel() {
        val body = rightBody ?: return
        val panel = rightPanel ?: return
        // M3 胶囊标签高亮
        (panel.getChildAt(2) as? LinearLayout)?.let { tabs ->
            for (i in 0 until tabs.childCount) {
                val v = tabs.getChildAt(i) as? TextView ?: continue
                val active = v.tag == rightTab
                v.setTextColor(if (active) color(R.color.accent_bright) else color(R.color.muted))
                v.background = if (active) rounded(tintAlpha(color(R.color.accent), 38), 999) else rippleBg(Color.TRANSPARENT, 999)
            }
        }
        taskTickOn = false; main.removeCallbacks(taskTick)
        body.removeAllViews()
        when (rightTab) {
            "actions" -> renderActionsTab(body)
            "tasks" -> renderTasksTab(body)
            "files" -> renderFilesTab(body)
            "git" -> renderGitTab(body)
            "context" -> renderContextTab(body)
            "sidechat" -> renderSideChatTab(body)
        }
        body.animate().cancel()
        body.alpha = 0.55f
        body.translationY = dpf(6f)
        body.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(m3EmphasizedDecel).start()
    }

    private fun renderActionsTab(body: LinearLayout) {
        fun kv(k: String, v: String) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(2), dp(6), dp(2), dp(6)) }
            row.addView(closeable(text(k, 12f, color(R.color.muted))), lp(width = 76))
            row.addView(closeable(text(v.ifEmpty { "—" }, 13f, color(R.color.text), selectable = true)), LinearLayout.LayoutParams(0, -2, 1f))
            body.addView(row, lp(width = -1))
        }
        body.addView(closeable(text(sessionName.ifEmpty { "会话" }, 16f, color(R.color.text), medium = true)).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, lp(bottom = 6, width = -1))
        kv("项目", sessionProject.ifEmpty { shortCwd(sessionCwd) })
        kv("位置", sessionEnv.ifEmpty { "本地" })
        kv("目录", sessionCwd)
        kv("模型", (sessionModelName.ifEmpty { sessionModel }) + if (sessionEffort.isNotEmpty()) " · " + (effortLabels[sessionEffort] ?: sessionEffort) else "")
        kv("Ultracode", if (sessionUltracode) "开启" else "关闭")
        kv("模式", if (activeKind == "child") "手机控制" else if (activeKind == "live") "真同步" else if (activeKind == "mirror") "只读镜像" else if (activeKind == "waiting") "等待桌面端继续" else activeKind)
        if (sessionPinned || sessionArchived || sessionGroupName.isNotEmpty()) kv("分组", listOfNotNull(if (sessionPinned) "置顶" else null, sessionGroupName.ifEmpty { null }, if (sessionArchived) "已归档" else null).joinToString(" · "))
        body.addView(divider(), lp(top = 8, bottom = 8, width = -1, height = 1))

        fun action(iconRes: Int, label: String, desc: String, danger: Boolean = false, onClick: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = rippleBg(Color.TRANSPARENT, 10)
                isClickable = true; isFocusable = true
                setOnClickListener { onClick() }
            }
            r.addView(icon(iconRes, 17, if (danger) color(R.color.err) else color(R.color.muted)), lp(width = 17, height = 17))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(closeable(text(label, 14f, if (danger) color(R.color.err) else color(R.color.text), medium = true)))
            if (desc.isNotEmpty()) col.addView(closeable(text(desc, 11f, color(R.color.muted))), lp(top = 2))
            r.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
            r.addView(icon(R.drawable.ic_chevron_right, 14, color(R.color.extra_muted)), lp(width = 14, height = 14))
            body.addView(r, lp(width = -1))
        }
        val sid = activeSid
        action(R.drawable.ic_pencil, "重命名对话", "给这个会话起个名字") { showRenameDialog(sid, sessionName) }
        action(if (sessionPinned) R.drawable.ic_unpin else R.drawable.ic_pin, if (sessionPinned) "取消置顶" else "置顶对话", "固定到列表顶部的「置顶」分组") {
            send(JSONObject().put("type", "pin_session").put("session_id", sid).put("pinned", !sessionPinned))
        }
        action(if (sessionArchived) R.drawable.ic_restore else R.drawable.ic_archive, if (sessionArchived) "取消归档" else "归档对话", "移到「已归档」，不删除") {
            send(JSONObject().put("type", "archive_session").put("session_id", sid).put("archived", !sessionArchived))
        }
        action(R.drawable.ic_folder, "移动到分组", if (sessionGroupName.isNotEmpty()) "当前：$sessionGroupName" else "按桌面端分组归类") { showGroupPicker(sid, if (sessionGroupName.isEmpty()) "" else it_groupId()) }
        action(R.drawable.ic_git_branch, "Fork 副本（在手机续接）", "用 --resume --fork-session 复制一份，手机完全控制，不影响桌面端") {
            send(JSONObject().put("type", "fork_session").put("session_id", sid))
        }
        if (activeKind == "child") {
            action(R.drawable.ic_refresh, "同步到桌面端侧栏", "首轮对话后会自动导入；如桌面端当时未启动，可在此手动重试") {
                send(JSONObject().put("type", "import_to_desktop").put("session_id", sid))
                closeRightPanel()
            }
        }
        action(R.drawable.ic_chat, "旁聊 Sidechat", "问一个不影响主对话的小问题（不写入对话、不带工具）") { rightTab = "sidechat"; renderRightPanel() }
        action(R.drawable.ic_trash, "删除会话", "从列表移除（仅本服务隐藏，不改桌面端文件）", danger = true) {
            send(JSONObject().put("type", "delete_session").put("session_id", sid))
            closeRightPanel(); goToList()
        }
    }

    private var currentGroupId = ""
    private fun it_groupId(): String = currentGroupId

    private fun renderFilesTab(body: LinearLayout) {
        val fv = fileView
        if (fv != null) {
            // 文件内容视图
            val back = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
                background = rippleBg(Color.TRANSPARENT, 8); isClickable = true; isFocusable = true
                setOnClickListener { fileView = null; renderRightPanel() }
            }
            back.addView(icon(R.drawable.ic_back, 15, color(R.color.text)), lp(end = 8, width = 15, height = 15))
            back.addView(closeable(text(fv.optString("path"), 13f, color(R.color.text), medium = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
            body.addView(back, lp(width = -1))
            val content = fv.optString("content")
            val tv = text(content, 12f, color(R.color.text), mono = true, selectable = true).apply {
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = rounded(color(R.color.bg), 10, dp(1), color(R.color.border))
                setLineSpacing(dpf(2f), 1f)
            }
            body.addView(tv, lp(top = 6, width = -1))
            return
        }
        val fi = filesInfo
        val path = fi?.optString("path", "") ?: ""
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(4), dp(2), dp(8)) }
        if (path.isNotEmpty()) {
            val up = text("↑ 上一级", 13f, color(R.color.text), medium = true).apply {
                setPadding(dp(10), dp(6), dp(10), dp(6)); background = rippleBg(color(R.color.surface2), 10)
                isClickable = true; isFocusable = true
                setOnClickListener { val parent = path.substringBeforeLast('/', ""); send(JSONObject().put("type", "list_files").put("path", parent)) }
            }
            row.addView(up)
        }
        row.addView(closeable(text(if (path.isEmpty()) "工作目录" else "/" + path, 13f, color(R.color.muted), medium = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.START }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
        row.addView(iconBtn(R.drawable.ic_refresh, color(R.color.muted), size = 30, iconSize = 15) { send(JSONObject().put("type", "list_files").put("path", path)) })
        body.addView(row, lp(width = -1))
        if (fi == null) { body.addView(closeable(text("读取中…", 13f, color(R.color.muted))), lp(top = 12)); return }
        if (!fi.optBoolean("ok", false)) { body.addView(closeable(text("无法读取目录: " + fi.optString("error"), 13f, color(R.color.err))), lp(top = 8)); return }
        val entries = fi.optJSONArray("entries") ?: JSONArray()
        if (entries.length() == 0) body.addView(closeable(text("空目录", 13f, color(R.color.muted))), lp(top = 8))
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            val name = e.optString("name")
            val isDir = e.optBoolean("dir")
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(9), dp(6), dp(9))
                background = rippleBg(Color.TRANSPARENT, 8); isClickable = true; isFocusable = true
                setOnClickListener {
                    val rel = if (path.isEmpty()) name else "$path/$name"
                    if (isDir) send(JSONObject().put("type", "list_files").put("path", rel))
                    else send(JSONObject().put("type", "read_file").put("path", rel))
                }
            }
            r.addView(icon(if (isDir) R.drawable.ic_folder else R.drawable.ic_file, 15, if (isDir) color(R.color.accent_bright) else color(R.color.muted)), lp(end = 10, width = 15, height = 15))
            r.addView(closeable(text(name, 13f, color(R.color.text))).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, -2, 1f))
            if (!isDir) r.addView(closeable(text(fmtSize(e.optLong("size", 0)), 11f, color(R.color.extra_muted))), lp(start = 8))
            body.addView(r, lp(width = -1))
        }
    }

    private fun fmtSize(n: Long): String = when {
        n < 1024 -> "${n}B"
        n < 1024 * 1024 -> String.format("%.1fK", n / 1024.0)
        else -> String.format("%.1fM", n / 1024.0 / 1024.0)
    }

    private fun renderGitTab(body: LinearLayout) {
        val g = gitInfo
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(4), dp(2), dp(8)) }
        row.addView(icon(R.drawable.ic_git_branch, 16, color(R.color.accent_bright)), lp(end = 8, width = 16, height = 16))
        row.addView(closeable(text(if (g != null && g.optBoolean("ok")) (g.optString("branch") + (if (g.optInt("ahead") > 0) " ↑${g.optInt("ahead")}" else "") + (if (g.optInt("behind") > 0) " ↓${g.optInt("behind")}" else "")) else "Git", 14f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(iconBtn(R.drawable.ic_refresh, color(R.color.muted), size = 30, iconSize = 15) { send(JSONObject().put("type", "get_git")) })
        body.addView(row, lp(width = -1))
        if (g == null) { body.addView(closeable(text("读取中…", 13f, color(R.color.muted))), lp(top = 8)); return }
        if (!g.optBoolean("ok", false)) { body.addView(closeable(text("不是 git 仓库，或无法读取: " + g.optString("error"), 13f, color(R.color.muted))), lp(top = 6)); return }
        val changes = g.optJSONArray("changes") ?: JSONArray()
        body.addView(closeable(text("变更文件 (${changes.length()})", 12f, color(R.color.muted), medium = true)), lp(top = 6, bottom = 4))
        if (changes.length() == 0) body.addView(closeable(text("工作区干净", 13f, color(R.color.muted))), lp(bottom = 6))
        for (i in 0 until changes.length()) {
            val c = changes.getJSONObject(i)
            val st = c.optString("status")
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(5), dp(4), dp(5)) }
            val badge = text(st.ifEmpty { "?" }, 11f, color(if (st.contains("D")) R.color.err else if (st.contains("A") || st.contains("?")) R.color.ok else R.color.warn), medium = true, mono = true).apply {
                setPadding(dp(5), dp(1), dp(5), dp(1)); background = rounded(color(R.color.surface2), 5); gravity = Gravity.CENTER
            }
            r.addView(badge, lp(width = -2, height = -2))
            r.addView(closeable(text(c.optString("path"), 12f, color(R.color.text), mono = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
            body.addView(r, lp(width = -1))
        }
        val ds = g.optString("diffstat")
        if (ds.isNotEmpty()) {
            body.addView(closeable(text("Diff 统计", 12f, color(R.color.muted), medium = true)), lp(top = 12, bottom = 4))
            body.addView(text(ds, 11f, color(R.color.muted), mono = true, selectable = true).apply { setPadding(dp(10), dp(8), dp(10), dp(8)); background = rounded(color(R.color.bg), 8, dp(1), color(R.color.border)) }, lp(width = -1))
        }
        val commits = g.optJSONArray("commits") ?: JSONArray()
        if (commits.length() > 0) {
            body.addView(closeable(text("最近提交", 12f, color(R.color.muted), medium = true)), lp(top = 12, bottom = 4))
            for (i in 0 until commits.length()) {
                val c = commits.getJSONObject(i)
                val r = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4)) }
                r.addView(closeable(text(c.optString("subject"), 13f, color(R.color.text))).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                r.addView(closeable(text(c.optString("hash") + " · " + c.optString("when"), 11f, color(R.color.extra_muted), mono = true)))
                body.addView(r, lp(width = -1))
            }
        }
    }

    private fun renderContextTab(body: LinearLayout) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(4), dp(2), dp(6)) }
        row.addView(closeable(text("上下文用量", 14f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(iconBtn(R.drawable.ic_refresh, color(R.color.muted), size = 30, iconSize = 15) { send(JSONObject().put("type", "get_context_usage")) })
        body.addView(row, lp(width = -1))
        val c = contextInfo
        if (c == null) { body.addView(closeable(text("读取中…", 13f, color(R.color.muted))), lp(top = 8)); return }
        if (c.has("error")) { body.addView(closeable(text("获取失败: " + c.optString("error"), 13f, color(R.color.err))), lp(top = 6)); return }
        val used = c.optLong("used", 0)
        val max = c.optLong("max", 0)
        val pct = c.optInt("percent", 0)
        val estimated = c.optBoolean("estimated", false)
        val big = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        big.addView(closeable(text("$pct%", 30f, color(R.color.text), bold = true)))
        big.addView(closeable(text("  used", 12f, color(R.color.muted))), lp(bottom = 6, start = 2))
        body.addView(big, lp(top = 4))
        body.addView(closeable(text("${fmtTokens(used)} / ${fmtTokens(max)}  ·  " + (if (estimated) "估算值（最近一次用量）" else "实时值") + (if (c.optString("autocompact_source").isNotEmpty()) "  ·  auto-compact: " + c.optString("autocompact_source") else ""), 12f, color(R.color.muted))), lp(top = 2, bottom = 8))
        // 进度条
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(color(R.color.surface2), 5); clipToOutline = true }
        val fillW = pct.coerceIn(0, 100)
        if (fillW > 0) bar.addView(View(this).apply { background = rounded(color(R.color.accent), 5) }, LinearLayout.LayoutParams(0, dp(8), fillW.toFloat()))
        if (fillW < 100) bar.addView(View(this), LinearLayout.LayoutParams(0, dp(8), (100 - fillW).toFloat()))
        body.addView(bar, lp(width = -1))
        val cats = c.optJSONArray("categories") ?: JSONArray()
        if (cats.length() > 0) {
            body.addView(closeable(text("构成", 12f, color(R.color.muted), medium = true)), lp(top = 14, bottom = 4))
            for (i in 0 until cats.length()) {
                val cat = cats.getJSONObject(i)
                val name = cat.optString("name"); val tokens = cat.optLong("tokens", 0)
                if (cat.optString("kind") == "free") continue
                val p = if (max > 0) (tokens * 100.0 / max) else 0.0
                val r = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(2), dp(5), dp(2), dp(5)) }
                val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val dotColor = when (cat.optString("id")) {
                    "messages" -> color(R.color.accent_bright)
                    "system_tools" -> color(R.color.dot_warn)
                    "mcp_tools" -> color(R.color.dot_running)
                    "skills" -> color(R.color.ok)
                    "autocompact_buffer" -> color(R.color.surface3)
                    else -> color(R.color.muted)
                }
                line.addView(View(this).apply { background = oval(dotColor) }, lp(end = 8, width = 8, height = 8))
                line.addView(closeable(text(name, 13f, color(R.color.text))), LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(closeable(text("${fmtTokens(tokens)}  ·  ${String.format("%.1f", p)}%", 12f, color(R.color.muted), mono = true)))
                r.addView(line, lp(width = -1))
                val cb = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(color(R.color.surface2), 3); clipToOutline = true }
                val fp = p.coerceIn(0.0, 100.0)
                if (fp > 0) cb.addView(View(this).apply { background = rounded(dotColor, 3) }, LinearLayout.LayoutParams(0, dp(4), fp.toFloat()))
                if (fp < 100) cb.addView(View(this), LinearLayout.LayoutParams(0, dp(4), (100 - fp).toFloat().coerceAtLeast(0.01f)))
                r.addView(cb, lp(top = 4, width = -1))
                body.addView(r, lp(width = -1))
            }
        }
        val ledger = c.optJSONObject("ledger")
        if (ledger != null) {
            val inTok = ledger.optLong("input", 0)
            val outTok = ledger.optLong("output", 0)
            val crTok = ledger.optLong("cache_read", 0)
            val cwTok = ledger.optLong("cache_write", 0)
            val totalTok = inTok + outTok + crTok + cwTok
            val cwText = if (cwTok > 0) " / 缓存写 ${fmtTokens(cwTok)}" else ""
            body.addView(closeable(text("桌面端账本（本会话累计）", 12f, color(R.color.muted), medium = true)), lp(top = 14, bottom = 4))
            body.addView(closeable(text("共 ${fmtTokens(totalTok)} tokens  ·  ${ledger.optInt("turns", 0)} 轮  ·  输入 ${fmtTokens(inTok)} / 输出 ${fmtTokens(outTok)} / 缓存读 ${fmtTokens(crTok)}$cwText", 12f, color(R.color.muted))), lp(bottom = 6))
            val tools = ledger.optJSONArray("tools") ?: JSONArray()
            val fl = FlowLayout(this)
            for (i in 0 until minOf(tools.length(), 8)) {
                val t = tools.getJSONObject(i)
                val chip = text(t.optString("name") + " ×" + t.optInt("count"), 11f, color(R.color.muted), mono = true).apply {
                    setPadding(dp(7), dp(3), dp(7), dp(3)); background = rounded(color(R.color.surface2), 6, dp(1), color(R.color.border))
                }
                fl.addView(chip, lp(end = 6, bottom = 6))
            }
            body.addView(fl, lp(top = 2, width = -1))
        }
        body.addView(closeable(text(if (estimated) "只读镜像 / 真同步会话拿不到 CLI 的实时统计，这里按转录里最近一次请求的用量估算；Fork 到手机或新建会话后为实时值。" else "数据来自 CLI 的 get_context_usage 控制请求。", 11f, color(R.color.extra_muted))), lp(top = 12))
    }

    private fun fmtTokens(n: Long): String = when {
        n >= 1_000_000 -> String.format("%.2fM", n / 1_000_000.0)
        n >= 1000 -> String.format("%.1fK", n / 1000.0)
        else -> n.toString()
    }

    private fun renderSideChatTab(body: LinearLayout) {
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(closeable(text("旁聊 Sidechat", 15f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(text("＋ 新对话", 12f, if (sideChatFresh) onAccent() else color(R.color.text), medium = true).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = if (sideChatFresh) rounded(color(R.color.accent), 10) else rippleBg(color(R.color.surface2), 10, dp(1), color(R.color.border))
            isClickable = true; isFocusable = true
            setOnClickListener { newSideChat() }
        }, lp(start = 8))
        body.addView(head, lp(top = 4, bottom = 2, width = -1))
        val sub = if (sideChatFresh) "新对话：从空白开始，不带上主会话上下文、不写入对话记录、不带工具；这轮旁聊内可连续追问。"
        else "不影响主对话：不写入对话记录、不带工具；由同一会话的上下文回答（常驻旁聊子进程，可连续追问）。"
        body.addView(closeable(text(sub, 11f, color(R.color.muted))), lp(bottom = 10))
        sideChatBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sideChatAnswerViews.clear()
        for (h in sideChatHistory) addSideChatEntry(h.optString("question"), h.optString("request_id"), h.optString("answer"), h.optString("error"), animate = false)
        body.addView(sideChatBox, lp(width = -1))
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(4), dp(4))
            background = rounded(color(R.color.surface2), 22, dp(1), color(R.color.border))
        }
        sideChatInputRow = inputRow
        val e = EditText(this).apply {
            hint = "问一个旁聊问题…"
            setHintTextColor(color(R.color.extra_muted)); setTextColor(color(R.color.text)); textSize = 14f
            background = null; setPadding(dp(4), dp(10), dp(4), dp(10)); maxLines = 4
            tintInput(this)
            setText(sideChatPending)
            val cur = sideChatCursor.coerceIn(0, text.length)
            setSelection(cur)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    sideChatPending = s?.toString() ?: ""
                    sideChatCursor = selectionStart.coerceAtLeast(0)
                }
            })
            setOnFocusChangeListener { _, has -> sideChatFocused = has }
        }
        sideChatInput = e
        inputRow.addView(e, LinearLayout.LayoutParams(0, -2, 1f))
        val sb = FrameLayout(this).apply {
            background = rippleCircle(color(R.color.accent)); isClickable = true; isFocusable = true
            setOnClickListener { sendSideChat() }
            addView(icon(R.drawable.ic_arrow_up, 16, onAccent()), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }
        inputRow.addView(sb, lp(start = 6, width = 34, height = 34))
        body.addView(inputRow, lp(top = 10, width = -1))
    }

    /** 旁聊问答的一条：问气泡 + 答（或 … / 失败）。rid 非空时把答的 TextView 记下来，回包就地更新、不重建输入行。 */
    private fun addSideChatEntry(q: String, rid: String, a: String = "", err: String = "", animate: Boolean = true) {
        val box = sideChatBox ?: return
        val qb = text(q, 14f, color(R.color.text), selectable = true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply { setColor(color(R.color.surface3)); cornerRadii = floatArrayOf(dpf(14f), dpf(14f), dpf(14f), dpf(14f), dpf(14f), dpf(14f), dpf(3f), dpf(3f)) }
        }
        val ab = text("", 14f, if (err.isNotEmpty() && a.isEmpty()) color(R.color.err) else color(R.color.text), selectable = true).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setLineSpacing(dpf(2f), 1f)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
        }
        ab.text = sideChatAnswerText(a, err)
        if (rid.isNotEmpty()) sideChatAnswerViews[rid] = ab
        box.addView(qb, lp(top = 8, bottom = 4, width = -1))
        box.addView(ab, lp(top = 2, bottom = 6, width = -1))
        if (animate) { fadeIn(qb, 8f); fadeIn(ab, 8f) }
        scrollRightPanel()
    }

    private fun sideChatAnswerText(a: String, err: String): CharSequence {
        val answer = if (a.isNotEmpty()) a else if (err.isNotEmpty()) "（失败：$err）" else "…"
        return if (err.isNotEmpty() && a.isEmpty()) answer else Markdown.render(answer, mdStyle(), 14f)
    }

    private fun scrollRightPanel() {
        val sv = rightBody?.parent as? ScrollView ?: return
        sv.post { sv.scrollTo(0, maxOf(0, (sv.getChildAt(0)?.height ?: 0) - sv.height)) }
    }

    /** 旁聊回包：只改对应答文字，不重建面板（否则输入框会被销毁、失焦）。 */
    private fun updateSideChatAnswer(rid: String) {
        val h = sideChatHistory.firstOrNull { it.optString("request_id") == rid } ?: return
        val tv = sideChatAnswerViews[rid] ?: return
        val err = h.optString("error"); val a = h.optString("answer")
        tv.setTextColor(if (err.isNotEmpty() && a.isEmpty()) color(R.color.err) else color(R.color.text))
        tv.text = sideChatAnswerText(a, err)
    }

    private fun sendSideChat() {
        val e = sideChatInput ?: return
        val q = e.text.toString().trim()
        if (q.isEmpty() || sideChatBusy) return
        sideChatBusy = true
        sideChatPending = ""
        sideChatCursor = 0
        e.setText("")
        val rid = "sc-" + (++sideChatSeq) + "-" + System.currentTimeMillis()
        val hist = JSONArray()
        for (h in sideChatHistory) if (h.optString("answer").isNotEmpty()) hist.put(JSONObject().put("question", h.optString("question")).put("response", h.optString("answer")))
        sideChatHistory.add(JSONObject().put("request_id", rid).put("question", q).put("answer", "").put("error", ""))
        send(JSONObject().put("type", "sidechat_ask").put("request_id", rid).put("question", q).put("history", hist).put("fresh", sideChatFresh))
        if (rightTab == "sidechat" && rightScrim != null) addSideChatEntry(q, rid)
    }

    /** 旁聊「新对话」：清空本地的旁聊历史和界面，通知服务端回收常驻旁聊子进程；之后的问题以 fresh 空白上下文发问。 */
    private fun newSideChat() {
        sideChatFresh = true
        sideChatBusy = false
        sideChatHistory.clear()
        sideChatAnswerViews.clear()
        send(JSONObject().put("type", "sidechat_new"))
        if (rightTab == "sidechat" && rightScrim != null) renderRightPanel() // 输入草稿存在 sideChatPending 里，重建后会填回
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
        reconnectRunnable?.let { main.removeCallbacks(it) }
        reconnectRunnable = null
        ws?.cancel()
        authed = false
        connectBtn.isEnabled = false
        connectBtn.text = "连接中…"
        val snapToken = currentToken
        val snapSid = activeSid
        val snapScreen = screen
        val snapEpoch = sessionEpoch
        val snapSeq = lastEventSeq
        val snapCacheSid = cacheLoadedSid
        val snapCacheFp = cacheFp
        val snapHasMsgs = ::msgBox.isInitialized && msgBox.childCount > 0
        val snapReconn = reconnectAttempts > 0
        val req = Request.Builder().url(currentUrl).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val auth = JSONObject().put("type", "auth").put("token", snapToken)
                if (snapScreen == "chat" && snapSid.isNotEmpty()) {
                    // 有本地缓存指纹时按内容指纹续传（服务端只补增量/确认没变），否则退回 epoch+seq 续传
                    val fp = if (snapCacheSid == snapSid && snapHasMsgs) snapCacheFp else ""
                    if (fp.isNotEmpty()) auth.put("resume_sid", snapSid).put("resume_fp", fp)
                    else if (snapEpoch.isNotEmpty() && snapHasMsgs) auth.put("resume_sid", snapSid).put("resume_epoch", snapEpoch).put("last_seq", snapSeq)
                }
                if (snapReconn) {
                    auth.put("reconnect", true).put("screen", snapScreen)
                }
                webSocket.send(auth.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    wsExec.execute {
                        val ev = try {
                            parseServerPayload(text)
                        } catch (t: Throwable) {
                            main.post { if (webSocket === ws && !isFinishing && !isDestroyed) addSystem("消息体积过大或解析失败：${t.javaClass.simpleName}", err = true) }
                            null
                        } ?: return@execute
                        main.post {
                            if (webSocket === ws && !isFinishing && !isDestroyed) {
                                try { render(ev) } catch (t: Throwable) { addSystem("消息渲染异常：${t.javaClass.simpleName}", err = true) }
                            }
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {}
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
        cancelChatLoading()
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
            reconnectRunnable?.let { main.removeCallbacks(it) }
            val r = Runnable { reconnectRunnable = null; if (wantConnected) openSocket() }
            reconnectRunnable = r
            main.postDelayed(r, delay)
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
        if (t.isEmpty() && attachments.isEmpty()) return
        if (!authed) { addSystem("尚未连接"); return }
        if (!writableMode) { addSystem("当前会话只读：点右上「⋯」→ Fork 副本 后在手机输入"); return }
        val att = JSONArray()
        for (a in attachments) att.put(JSONObject(a.toString()))
        input.setText("")
        attachments.clear()
        renderAttachments()
        hideSlashPanel()
        val msg = JSONObject().put("type", "user_message").put("text", t)
        if (att.length() > 0) msg.put("attachments", att)
        send(msg)
    }

    // ---------------------------------------------------------------- 斜杠命令（/）自动补全
    /** 当前输入是不是「正在敲命令名」：以 / 开头、还没输入参数（没有空格/换行）。返回小写前缀；否则 null。 */
    private fun slashQuery(): String? {
        val v = input.text.toString()
        if (!v.startsWith("/") || v.contains('\n')) return null
        val m = Regex("^/([A-Za-z0-9_:.\\-]*)$").matchEntire(v) ?: return null
        return m.groupValues[1].lowercase()
    }
    private fun slashPanelOpen(): Boolean = slashPanel?.visibility == View.VISIBLE && slashItems.isNotEmpty()
    private fun hideSlashPanel() {
        slashItems = emptyList(); slashSel = 0
        slashPanel?.visibility = View.GONE
        slashPanel?.removeAllViews()
    }
    /** 按输入内容刷新补全列表：命令名匹配当前前缀，最多 12 条；点击补全为「/命令 」并留在输入框等参数。 */
    private fun renderSlashPanel() {
        val panel = slashPanel ?: return
        val q = slashQuery()
        if (q == null || !writableMode || slashCommands.isEmpty()) { hideSlashPanel(); return }
        val items = slashCommands.filter { it.first.lowercase().startsWith(q) }.take(12)
        if (items.isEmpty()) { hideSlashPanel(); return }
        slashItems = items
        if (slashSel >= items.size) slashSel = 0
        panel.removeAllViews()
        panel.background = rounded(color(R.color.panel), 18, dp(1), color(R.color.border_accent))
        panel.setPadding(dp(6), dp(6), dp(6), dp(6))
        items.forEachIndexed { idx, (name, desc) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = rippleBg(if (idx == slashSel) color(R.color.surface2) else Color.TRANSPARENT, 10)
                isClickable = true; isFocusable = true
                setOnClickListener { pickSlash(idx) }
            }
            row.addView(closeable(text("/$name", 13.5f, color(R.color.text), medium = true)))
            if (desc.isNotEmpty()) row.addView(closeable(text(desc, 12f, color(R.color.muted)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }), LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
            panel.addView(row, LinearLayout.LayoutParams(-1, dp(38)))
        }
        if (!slashEnabled) {
            panel.addView(closeable(text("真同步 / 只读模式下斜杠命令不会在原会话执行；Fork 副本或续接副本后可在这里使用", 11.5f, color(R.color.extra_muted)).apply { setPadding(dp(10), dp(4), dp(10), dp(4)) }), lp(width = -1))
        }
        panel.visibility = View.VISIBLE
    }
    private fun pickSlash(i: Int) {
        val c = slashItems.getOrNull(i) ?: return
        slashSuppressWatcher = true
        input.setText("/" + c.first + " ")
        input.setSelection(input.text.length)
        slashSuppressWatcher = false
        hideSlashPanel()
        input.requestFocus()
    }
    private fun parseSlashCommands(arr: JSONArray?): List<Pair<String, String>> {
        if (arr == null) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val n = o.optString("name", "")
            if (n.isNotEmpty()) out.add(n to o.optString("desc", ""))
        }
        return out
    }

    /** 点会话行的「⋯」：在列表里直接弹出操作菜单。 */
    private fun showRowMenu(it: JSONObject) { showSessionMenu(it) }

    private fun goToList() {
        initialAutoOpenPending = false
        listDirsOnlyPhase = true
        showScreen("list")
        // 第一帧先只渲染目录名让页面立刻展示，下一帧再填充会话并在后台刷新完整列表
        if (lastSessionsItems != null) renderSessions(lastSessionsItems, dirsOnly = true)
        else if (lastSessionDirs != null) renderSessionDirs(lastSessionDirs)
        sessionsBox.post {
            listDirsOnlyPhase = false
            if (screen == "list" && lastSessionsItems != null) renderSessions(lastSessionsItems)
            if (authed) send(JSONObject().put("type", "list_sessions").put("staged", true))
        }
    }

    /** 抽屉里的会话行点击：切到该会话并关闭抽屉（列表主界面直接走 attach）。 */

    /** 后台线程解析服务端消息：遇到超大历史帧（如旧版 server.js 一次推几十 MB）走 JsonReader 流式窗口解析，避免 JSONObject(raw) OOM。 */
    private fun parseServerPayload(raw: String): JSONObject? {
        if (raw.length > 512_000) {
            val headIdx = raw.indexOf("\"history\"")
            if (headIdx in 0..240) return parseLargeHistoryStreaming(raw, MAX_LOCAL_HISTORY_EVENTS)
        }
        return try { JSONObject(raw) } catch (_: Exception) { null }
    }

    private fun parseLargeHistoryStreaming(raw: String, maxKeep: Int): JSONObject {
        val out = JSONObject().put("type", "history")
        val ring = ArrayDeque<JSONObject>(minOf(maxKeep + 1, 64))
        var seen = 0
        var serverHasMore = false
        var serverBeforeSeq = 0L
        var serverRemaining = 0
        var serverTotal = 0
        val reader = android.util.JsonReader(java.io.StringReader(raw))
        reader.isLenient = true
        try {
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "type" -> out.put("type", reader.nextString())
                    "epoch" -> out.put("epoch", reader.nextString())
                    "last_seq" -> out.put("last_seq", reader.nextLong())
                    "fp" -> out.put("fp", reader.nextString())
                    "has_more" -> serverHasMore = reader.nextBoolean()
                    "before_seq" -> serverBeforeSeq = reader.nextLong()
                    "remaining" -> serverRemaining = reader.nextInt()
                    "total" -> serverTotal = reader.nextInt()
                    "items" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            val item = readJsonValue(reader)
                            if (item is JSONObject) {
                                seen++
                                ring.addLast(item)
                                if (ring.size > maxKeep) ring.removeFirst()
                            }
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        } finally {
            try { reader.close() } catch (_: Exception) {}
        }
        val arr = JSONArray()
        for (o in ring) arr.put(o)
        out.put("items", arr)
        out.put("total", maxOf(serverTotal, seen))
        val dropped = seen - ring.size
        if (dropped > 0) {
            out.put("has_more", true)
            out.put("remaining", dropped + serverRemaining)
            out.put("local_truncated", true)
            out.put("before_seq", if (ring.isNotEmpty()) ring.first().optLong("seq", serverBeforeSeq) else serverBeforeSeq)
        } else {
            out.put("has_more", serverHasMore)
            out.put("remaining", serverRemaining)
            out.put("before_seq", serverBeforeSeq)
        }
        return out
    }

    private fun readJsonValue(r: android.util.JsonReader): Any? = when (r.peek()) {
        android.util.JsonToken.BEGIN_OBJECT -> {
            val o = JSONObject()
            r.beginObject()
            while (r.hasNext()) {
                val k = r.nextName()
                val v = readJsonValue(r)
                if (v == null) o.put(k, JSONObject.NULL) else o.put(k, v)
            }
            r.endObject()
            o
        }
        android.util.JsonToken.BEGIN_ARRAY -> {
            val a = JSONArray()
            r.beginArray()
            while (r.hasNext()) {
                val v = readJsonValue(r)
                a.put(v ?: JSONObject.NULL)
            }
            r.endArray()
            a
        }
        android.util.JsonToken.STRING -> r.nextString()
        android.util.JsonToken.BOOLEAN -> r.nextBoolean()
        android.util.JsonToken.NULL -> { r.nextNull(); null }
        android.util.JsonToken.NUMBER -> {
            val s = r.nextString()
            s.toLongOrNull() ?: s.toDoubleOrNull() ?: s
        }
        else -> { r.skipValue(); null }
    }

    private fun onServerMessage(raw: String) {
        val ev = try { JSONObject(raw) } catch (e: Exception) { return }
        render(ev)
    }

    /** 从会话列表中挑选一个正在运行的会话（优先 busy，其次最近活跃的 live 会话，排除已归档）。 */
    private fun pickRunningSession(items: JSONArray?): JSONObject? {
        if (items == null) return null
        var best: JSONObject? = null
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            if (it.optBoolean("archived") || !it.optBoolean("live")) continue
            if (it.optString("session_id").isEmpty()) continue
            if (best == null) { best = it; continue }
            val bBusy = if (best.optString("status") == "busy") 1 else 0
            val cBusy = if (it.optString("status") == "busy") 1 else 0
            if (cBusy > bBusy || (cBusy == bBusy && it.optLong("updated_at", 0L) > best.optLong("updated_at", 0L))) {
                best = it
            }
        }
        return best
    }

    private fun render(ev: JSONObject) {
        val evSeq = ev.optLong("seq", 0L)
        if (evSeq > lastEventSeq) lastEventSeq = evSeq
        when (ev.optString("type")) {
            "hello" -> {
                val wasReconnect = wantConnected && reconnectAttempts > 0
                authed = true
                reconnectAttempts = 0
                getSharedPreferences("conn", MODE_PRIVATE).edit().putBoolean("last_ok", true).apply()
                defaultCwd = ev.optString("default_cwd", ev.optString("cwd", ""))
                serverPlatform = ev.optString("platform", "")
                ev.optJSONArray("models")?.let { models = it }
                ev.optJSONArray("efforts")?.let { arr -> val l = ArrayList<String>(); for (i in 0 until arr.length()) l.add(arr.optString(i)); if (l.isNotEmpty()) efforts = l }
                defaultEffort = ev.optString("default_effort", defaultEffort)
                defaultModel = ev.optString("default_model", defaultModel)
                Prefs.rememberHost(this, currentUrl, currentToken)
                val st = if (ev.optBoolean("busy")) "busy" else "ready"
                updateStatusDot(st)
                updateBusyUi(st)
                send(JSONObject().put("type", "list_projects"))
                // 断线重连后：若服务端当前活动会话就是本机正在看的会话，auth 阶段已自动下发 attached/history_delta，不再重复 attach
                // 注意：org.json 的 optString 会把 JSON null 读成字符串 "null"，服务端没有活动会话时 hello.active 是 null，必须用 isNull 判断
                val activeOnServer = if (ev.isNull("active")) "" else ev.optString("active", "")
                when {
                    pendingOpenSid.isNotEmpty() -> {
                        val target = pendingOpenSid
                        pendingOpenSid = ""
                        initialAutoOpenPending = false
                        openSessionFromCache(target)
                    }
                    screen == "chat" && activeSid.isNotEmpty() && activeOnServer != activeSid -> {
                        initialAutoOpenPending = false
                        val req = attachRequest(activeSid)
                        if (cacheLoadedSid != activeSid && sessionEpoch.isNotEmpty() && msgBox.childCount > 0) {
                            req.put("resume_sid", activeSid).put("resume_epoch", sessionEpoch).put("last_seq", lastEventSeq)
                        }
                        send(req)
                    }
                    screen == "chat" && activeSid.isNotEmpty() -> { initialAutoOpenPending = false /* 等待服务端自动续接 */ }
                    screen == "settings" -> { initialAutoOpenPending = false; renderSettings() }
                    screen == "login" -> {
                        // 首次打开软件：若服务端已有活动会话则等待自动 attached；否则等 sessions 下发后自动加载一个正在跑的会话，没有再进会话列表
                        initialAutoOpenPending = activeOnServer.isEmpty()
                    }
                    else -> { initialAutoOpenPending = false; showScreen("list") }
                }
                if (wasReconnect) main.postDelayed({ if (authed) send(JSONObject().put("type", "list_sessions")) }, 300)
            }
            "session_dirs" -> {
                lastSessionDirs = ev.optJSONArray("dirs")
                ev.optJSONArray("sections")?.let { lastSections = it }
                ev.optJSONArray("groups")?.let { lastGroups = it }
                lastSessionsGroupBy = ev.optString("sessions_group_by", lastSessionsGroupBy)
                if (initialAutoOpenPending) {
                    initialAutoOpenPending = false
                    val runningSid = ev.optString("running_session_id", "")
                    if (runningSid.isNotEmpty()) {
                        openSessionFromCache(runningSid)
                    } else {
                        showScreen("list")
                        renderSessionDirs(lastSessionDirs)
                    }
                } else if (screen == "list" && lastSessionsItems == null) {
                    renderSessionDirs(lastSessionDirs)
                }
            }
            "sessions" -> {
                lastSessionsItems = ev.optJSONArray("items")
                ev.optJSONArray("sections")?.let { lastSections = it }
                ev.optJSONArray("groups")?.let { lastGroups = it }
                lastSessionsGroupBy = ev.optString("sessions_group_by", lastSessionsGroupBy)
                if (initialAutoOpenPending) {
                    initialAutoOpenPending = false
                    val running = pickRunningSession(lastSessionsItems)
                    if (running != null) {
                        openSessionFromCache(running.optString("session_id"))
                    } else {
                        showScreen("list")
                    }
                }
                if (screen == "list" && !listDirsOnlyPhase) renderSessions(lastSessionsItems)
                if (drawerScrim != null) renderDrawer()
            }
            "session_completed" -> {
                val sid = ev.optString("session_id", "")
                if (sid.isNotEmpty() && (!appInForeground || screen != "chat" || activeSid != sid)) {
                    showSessionCompletedNotification(
                        sid = sid,
                        name = ev.optString("name", ""),
                        project = ev.optString("project", ""),
                        isError = ev.optBoolean("is_error", false),
                    )
                }
            }
            "projects" -> {
                projects = ev.optJSONArray("items")
                if (overlay != null && screen == "list") { /* 新建会话对话框打开时不需要重绘 */ }
            }
            "attached" -> {
                initialAutoOpenPending = false
                val prevSid = activeSid
                val nextSid = ev.optString("session_id", "")
                val sameSid = prevSid.isNotEmpty() && prevSid == nextSid
                val isResume = ev.optBoolean("resume", false) && sameSid && msgBox.childCount > 0
                activeSid = nextSid
                activeKind = ev.optString("mode", "")
                ev.optString("epoch", "").let { if (it.isNotEmpty()) sessionEpoch = it }
                // 服务端下发的历史内容指纹：只在服务端确认「内容没变（无增量）」时信任，避免增量未落缓存前抢先改指纹
                if (ev.optBoolean("resume", false) && !ev.optBoolean("has_delta", false) && ev.has("fp") && !ev.isNull("fp")) {
                    val fp = ev.optString("fp", "")
                    if (nextSid == cacheLoadedSid) cacheFp = fp
                }
                // resume_fp 命中时服务端会给出 anchor_seq（命中的那条事件在当前转录里的 seq）：
                // 本地缓存的 seq 若是旧一次转录的编号（服务端重启/重建后重排），把缓存的 seq 轴重挂到当前编号上
                if (ev.optBoolean("resume", false) && nextSid == cacheLoadedSid && ev.has("anchor_seq") && !ev.isNull("anchor_seq")) {
                    rebaseCacheSeqs(ev.optLong("anchor_seq", 0L))
                }
                // 切到另一个会话时清掉上一个会话残留的输入/附件；同一会话的 rewind 会紧跟着发 prefill 事件把原文填回来
                if (prevSid.isNotEmpty() && prevSid != activeSid) { input.setText(""); if (attachments.isNotEmpty()) { attachments.clear(); renderAttachments() } }
                // 换了会话：旁聊历史属于上一个会话的上下文，清空并从「继承主会话上下文」的默认模式重新开始
                if (prevSid != activeSid) {
                    sideChatFresh = false; sideChatBusy = false
                    sideChatHistory.clear(); sideChatAnswerViews.clear()
                }
                if (isResume) {
                    pendingFullHistoryClear = false
                    hideChatLoading()
                    if (!ev.optBoolean("has_delta", false)) {
                        val ls = ev.optLong("last_seq", 0L)
                        if (ls > lastEventSeq) lastEventSeq = ls
                    }
                } else if (sameSid && msgBox.childCount > 0) {
                    // 同一会话需要全量重载时，先保留当前画面，等 history 到达时再原子替换，避免网络抖动白屏
                    pendingFullHistoryClear = true
                } else if (nextSid == cacheLoadedSid && ev.optBoolean("resume", false)) {
                    // 画面已经由本地缓存铺好（prepareOpenSession / 当前就是该会话）：服务端按 resume_fp 只补增量或确认内容没变。
                    // 保留缓存画面，等 history_delta 追加（或确认无新内容后直接停留）。
                    pendingFullHistoryClear = false
                    hideChatLoading()
                    if (!ev.optBoolean("has_delta", false)) {
                        val ls = ev.optLong("last_seq", 0L)
                        if (ls > lastEventSeq) lastEventSeq = ls
                    }
                    scheduleCacheSave()
                } else {
                    pendingFullHistoryClear = false
                    if (msgBox.childCount > 0) {
                        // 本地缓存铺好了旧画面、但服务端要求整页重发（指纹对不上）：等 history 到达再原子替换，别先清成空白
                        pendingFullHistoryClear = true
                    } else {
                        lastEventSeq = 0L
                        clearMessages()
                    }
                }
                // 同一会话重新 attached（刷新/回退同步/旋转重建后重新拉取）时保留右侧面板（旁聊等）不关闭，
                // 否则正在旁聊的输入框会被销毁而失焦；只有从别的页面进来或换了会话才走 showScreen 关面板。
                if (screen == "chat" && sameSid) { hideOverlay() } else showScreen("chat")
                val st = if (ev.optBoolean("busy")) "busy" else "ready"
                updateStatusDot(st)
                serverMode = ev.optString("permission_mode", "default")
                if (serverMode.isEmpty()) serverMode = "default"
                modeIndex = modes.indexOf(serverMode).coerceAtLeast(0)
                updateModeLabel(serverMode)
                canChangeModel = ev.optBoolean("can_change_model", false)
                canChangeEffort = ev.optBoolean("can_change_effort", false)
                sessionEffort = ev.optString("effort", "")
                sessionUltracode = ev.optBoolean("ultracode", false)
                sessionPinned = ev.optBoolean("pinned", false)
                sessionArchived = ev.optBoolean("archived", false)
                sessionProject = ev.optString("project", "")
                sessionGroupName = ev.optString("group_name", "")
                currentGroupId = ev.optString("group_id", "")
                sessionName = ""; sessionModel = ""; sessionModelName = ""; sessionEnv = ""; sessionCwd = ""
                slashCommands = parseSlashCommands(ev.optJSONArray("slash_commands"))
                slashEnabled = ev.optBoolean("slash_enabled", false)
                hideSlashPanel()
                applyPlan(ev.optJSONObject("plan")) // 服务端随 attached 下发当前计划表（无计划时 active:false）
                applyBgTasks(ev.optJSONObject("bg_tasks")) // 服务端随 attached 下发当前后台任务表（无任务时 active:false）
                applySessionMeta(ev.optString("name", ""), ev.optString("cwd", ""), ev.optString("model", ""), ev.optString("env", ""), ev.optString("model_name", ""))
                if (sessionProject.isEmpty()) sessionProject = shortCwd(sessionCwd).substringAfterLast('/')
                chipFolder?.text = sessionProject
                applyComposerState(
                    readonly = ev.optBoolean("readonly", false),
                    live = ev.optBoolean("live", false),
                    writable = if (ev.has("writable")) ev.optBoolean("writable") else !ev.optBoolean("readonly", false),
                    canInterrupt = if (ev.has("can_interrupt")) ev.optBoolean("can_interrupt") else !ev.optBoolean("readonly", false),
                    canSetMode = if (ev.has("can_set_mode")) ev.optBoolean("can_set_mode") else !ev.optBoolean("readonly", false),
                    waiting = ev.optBoolean("waiting", false) || activeKind == "waiting",
                )
                renderSlashPanel()
                updateBusyUi(st)
                val pending = ev.optJSONArray("pending")
                if (pending != null) for (i in 0 until pending.length()) pending.optJSONObject(i)?.let { renderPermission(it) }
                // 进入会话后顺手取一次 git / 上下文（增量续接时不重置现有 chip，后台静默刷新）
                if (!isResume) {
                    gitInfo = null; contextInfo = null; filesInfo = null; fileView = null
                    if (chipBranch != null) chipBranch?.text = "branch"
                    if (chipContext != null) chipContext?.text = "上下文 —"
                }
                send(JSONObject().put("type", "get_git"))
                send(JSONObject().put("type", "get_context_usage"))
            }
            "attach_failed" -> cancelChatLoading()
            "auth_failed" -> {
                wantConnected = false
                ws?.close(4003, "bad token")
                loginErr.text = "访问令牌错误，请重试"
            }
            "history" -> {
                if (pendingFullHistoryClear) {
                    pendingFullHistoryClear = false
                    clearMessages()
                } else {
                    clearStreaming()
                }
                ev.optString("epoch", "").let { if (it.isNotEmpty()) sessionEpoch = it }
                var maxSeq = ev.optLong("last_seq", 0L)
                val items = ev.optJSONArray("items") ?: return
                val all = ArrayList<JSONObject>(items.length())
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    val s = it.optLong("seq", 0L)
                    if (s > maxSeq) maxSeq = s
                    val type = it.optString("type")
                    if (type == "permission_request" || type == "permission_resolved" || type == "status" || type == "hello" || type == "history") continue
                    all.add(it)
                }
                lastEventSeq = maxSeq
                localOlderHistory.clear()
                historyLoading = false
                historyHasMore = ev.optBoolean("has_more", false)
                historyBeforeSeq = ev.optLong("before_seq", 0L)
                historyRemaining = ev.optInt("remaining", 0)
                historyLocalTruncated = ev.optBoolean("local_truncated", false)
                // 缓存：本次是服务端下发的这一段历史（全量最新页或分页后的最新一段）。
                // 用它替换该会话的 cacheEvents 并记下服务端此刻的 fp（has_more 时还有更早页，由 history_more 往前补）。
                if (activeSid.isNotEmpty()) {
                    if (ev.has("fp") && !ev.isNull("fp")) cacheFp = ev.optString("fp")
                    cacheLoadedSid = activeSid
                    cacheEvents.clear()
                    for (e in all) if (keepHistoryEvent(e)) cacheEvents.add(e)
                    cacheSeq = cacheEvents.maxOfOrNull { it.optLong("seq", 0L) } ?: maxSeq
                    cacheHasMore = historyHasMore
                    cacheBeforeSeq = historyBeforeSeq
                    cacheRemaining = historyRemaining
                    scheduleCacheSave()
                }

                var start = maxOf(0, all.size - INITIAL_RENDER_EVENTS)
                var back = 0
                while (start > 0 && back < 30 && all[start].optString("type") == "tool_result") {
                    start--
                    back++
                }
                if (start > 0) {
                    for (i in 0 until start) localOlderHistory.add(all[i])
                }
                bulkReplay = true
                try {
                    for (i in start until all.size) renderHistoryItem(all[i])
                    clearStreaming()
                    endToolGroup()
                } finally { bulkReplay = false }
                hideChatLoading()
                updateLoadMoreBanner()
                if (all.size > start) scrollBottom(force = true)
            }
            "history_delta" -> {
                val sid = ev.optString("session_id", "")
                if (sid.isNotEmpty() && activeSid.isNotEmpty() && sid != activeSid) return
                ev.optString("epoch", "").let { if (it.isNotEmpty()) sessionEpoch = it }
                var maxSeq = ev.optLong("last_seq", 0L)
                val items = ev.optJSONArray("items")
                var added = 0
                val kept = ArrayList<JSONObject>()
                if (items != null && items.length() > 0) {
                    bulkReplay = true
                    try {
                        for (i in 0 until items.length()) {
                            val it = items.optJSONObject(i) ?: continue
                            val s = it.optLong("seq", 0L)
                            if (s > maxSeq) maxSeq = s
                            val type = it.optString("type")
                            if (type == "permission_request" || type == "permission_resolved" || type == "status" || type == "hello" || type == "history") continue
                            renderHistoryItem(it)
                            added++
                            kept.add(it)
                        }
                    } finally { bulkReplay = false }
                }
                if (activeSid.isNotEmpty() && activeSid == cacheLoadedSid) {
                    if (ev.has("fp") && !ev.isNull("fp")) ev.optString("fp", "").let { if (it.isNotEmpty()) cacheFp = it }
                    if (kept.isNotEmpty()) cacheAppendEvents(kept) else scheduleCacheSave()
                }
                if (maxSeq > lastEventSeq) lastEventSeq = maxSeq
                if (cacheSeq > lastEventSeq) lastEventSeq = cacheSeq
                if (added > 0) scrollBottom()
            }
            "history_more" -> {
                val sid = ev.optString("session_id", "")
                if (sid.isNotEmpty() && activeSid.isNotEmpty() && sid != activeSid) return
                historyLoading = false
                historyHasMore = ev.optBoolean("has_more", false)
                historyBeforeSeq = ev.optLong("before_seq", 0L)
                historyRemaining = ev.optInt("remaining", 0)
                val items = ev.optJSONArray("items")
                val list = ArrayList<JSONObject>()
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val it = items.optJSONObject(i) ?: continue
                        val type = it.optString("type")
                        if (type == "permission_request" || type == "permission_resolved" || type == "status" || type == "hello" || type == "history") continue
                        list.add(it)
                    }
                }
                if (activeSid.isNotEmpty() && activeSid == cacheLoadedSid) {
                    // 先记服务端给的翻页信息，再往前插更早的事件（插多了会由 trimCacheHead 覆盖成「还有更早」）
                    cacheHasMore = historyHasMore
                    cacheBeforeSeq = historyBeforeSeq
                    cacheRemaining = historyRemaining
                    cachePrependEvents(list)
                    scheduleCacheSave()
                }
                if (list.isNotEmpty()) prependHistoryItems(list)
                updateLoadMoreBanner()
            }
            "session" -> {
                if (ev.optString("session_id").isNotEmpty()) activeSid = ev.optString("session_id")
                if (ev.has("effort")) sessionEffort = ev.optString("effort", "")
                if (ev.has("ultracode")) sessionUltracode = ev.optBoolean("ultracode", false)
                val nm = ev.optString("name", "")
                if (nm.isNotEmpty()) sessionName = nm
                applySessionMeta(nm, ev.optString("cwd", ""), ev.optString("model", ""), ev.optString("env", ""), ev.optString("model_name", ""))
                val pm = ev.optString("permission_mode", "default")
                serverMode = pm.ifEmpty { "default" }
                modeIndex = modes.indexOf(serverMode).coerceAtLeast(0)
                updateModeLabel(serverMode)
                if (ev.has("slash_commands")) {
                    slashCommands = parseSlashCommands(ev.optJSONArray("slash_commands"))
                    slashEnabled = ev.optBoolean("slash_enabled", false)
                    renderSlashPanel()
                }
                cacheLiveEvent(ev)
            }
            "status" -> {
                val st = ev.optString("state")
                updateStatusDot(st)
                updateBusyUi(st)
                if (st == "exited") { clearStreaming(); addSystem("Claude 进程已退出" + if (ev.has("code")) " (code ${ev.optInt("code")})" else "") }
            }
            "user" -> { clearStreaming(); addUserMessage(ev.optString("text"), ev.optJSONArray("attachments"), ev.optString("msg_id")); cacheLiveEvent(ev) }
            "prefill" -> {
                val t = ev.optString("text", "")
                if (t.isNotEmpty()) { input.setText(t); input.setSelection(t.length); input.requestFocus() }
            }
            "delta" -> { onDelta(ev.optString("kind"), ev.optString("text"), live = true); cacheLiveEvent(ev) }
            "tool_use" -> { clearStreaming(); addToolUse(ev.optString("id"), ev.optString("name"), ev.optString("summary"), ev.optString("input", "")); cacheLiveEvent(ev) }
            "tool_result" -> { addToolResult(ev.optString("tool_use_id"), ev.optBoolean("is_error"), ev.optString("preview"), ev.optBoolean("truncated"), ev.optString("full", "")); cacheLiveEvent(ev) }
            "permission_request" -> {
                // 后台会话的审批：不画进当前会话的聊天流，提示用户切到那个会话（切过去时 attached 的 pending 会补出卡片）
                if (ev.optBoolean("background", false) && ev.optString("session_id", "") != activeSid) {
                    val bgSid = ev.optString("session_id", "")
                    var bgName = "会话 " + bgSid.take(8)
                    lastSessionsItems?.let { arr -> for (i in 0 until arr.length()) { val x = arr.optJSONObject(i) ?: continue; if (x.optString("session_id") == bgSid) { val n = x.optString("name", ""); if (n.isNotEmpty()) bgName = n; break } } }
                    android.widget.Toast.makeText(this, "后台会话「$bgName」等待审批，请切到该会话处理", android.widget.Toast.LENGTH_LONG).show()
                } else renderPermission(ev)
            }
            "permission_resolved" -> resolvePermission(ev.optString("request_id"), ev.optBoolean("allow"), ev.optBoolean("expired"), ev.optBoolean("released"), ev.optBoolean("interrupted"))
            "turn_end" -> { clearStreaming(); onTurnEnd(ev); cacheLiveEvent(ev) }
            "context_usage" -> {
                contextInfo = ev
                if (!ev.has("error")) chipContext?.text = "上下文 " + ev.optInt("percent", 0) + "%" + (if (ev.optBoolean("estimated", false)) " ≈" else "")
                if (rightTab == "context" && rightScrim != null) renderRightPanel()
            }
            "git" -> {
                gitInfo = ev
                if (ev.optBoolean("ok", false)) chipBranch?.text = ev.optString("branch", "branch") + (if (ev.optInt("ahead") > 0) " ↑" + ev.optInt("ahead") else "") + (if (ev.optInt("behind") > 0) " ↓" + ev.optInt("behind") else "")
                if (rightTab == "git" && rightScrim != null) renderRightPanel()
            }
            "files" -> { filesInfo = ev; fileView = null; if (rightTab == "files" && rightScrim != null) renderRightPanel() }
            "file" -> { fileView = ev; if (rightTab == "files" && rightScrim != null) renderRightPanel() }
            "sidechat_reply" -> {
                val rid = ev.optString("request_id")
                sideChatBusy = false
                for (h in sideChatHistory) {
                    if (h.optString("request_id") == rid) { h.put("answer", ev.optString("answer", "")); h.put("error", ev.optString("error", "")); break }
                }
                // 就地更新答文字，不重建面板：输入框保持焦点和已输入内容
                updateSideChatAnswer(rid)
            }
            "activity" -> handleActivity(ev)
            "plan" -> applyPlan(ev)
            "bg_tasks" -> applyBgTasks(ev)
            "notice" -> { addSystem(ev.optString("text")); cacheLiveEvent(ev) }
            "attachment_data" -> onAttachmentData(ev)
        }
    }

    private fun applySessionMeta(name: String, cwd: String, model: String, env: String = "", modelName: String = "") {
        if (name.isNotEmpty()) sessionName = name
        titleText.text = sessionName.ifEmpty { "Claude 会话" }
        if (cwd.isNotEmpty()) sessionCwd = cwd
        if (env.isNotEmpty()) sessionEnv = env else if (activeKind == "child" && sessionEnv.isEmpty()) sessionEnv = ""
        if (model.isNotEmpty() && model != "null") { sessionModel = model; sessionModelName = if (modelName.isNotEmpty()) modelName else model.replace(Regex("\\[[^\\]]*\\]$"), "") }
        val m = if (sessionModel.isNotEmpty()) " · " + sessionModelName + (if (sessionEffort.isNotEmpty()) " " + (effortLabels[sessionEffort] ?: sessionEffort) else "") + (if (sessionUltracode) " · Ultracode" else "") else ""
        val e = if (sessionEnv.isNotEmpty()) "$sessionEnv · " else ""
        meta.text = e + shortCwd(sessionCwd) + m
        if (sessionProject.isEmpty()) sessionProject = shortCwd(sessionCwd).substringAfterLast('/')
        chipFolder?.text = sessionProject.ifEmpty { "项目" }
        chipLocation?.text = sessionEnv.ifEmpty { "本地" }
        chipModel?.text = (sessionModelName.ifEmpty { sessionModel }.ifEmpty { "模型" }) + (if (sessionEffort.isNotEmpty()) " " + (effortLabels[sessionEffort] ?: sessionEffort) else "") + (if (sessionUltracode) " · Ultracode" else "")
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
                var open = thinkingMode == "full"
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(color(R.color.panel), 12, dp(1), color(R.color.border))
                }
                val head = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(11), dp(7), dp(11), dp(7))
                    background = rippleBg(Color.TRANSPARENT, 11)
                    isClickable = true; isFocusable = true
                }
                head.addView(icon(R.drawable.ic_spark, 13, color(R.color.accent_bright)), lp(end = 6, width = 13, height = 13))
                head.addView(closeable(text("思考过程", 12.5f, color(R.color.muted), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
                val chev = icon(R.drawable.ic_chevron_down, 13, color(R.color.extra_muted)).apply { rotation = if (open) 180f else 0f }
                head.addView(chev, lp(start = 6, width = 13, height = 13))
                val sep = divider().apply { visibility = if (open) View.VISIBLE else View.GONE }
                val v = text("", 13f, color(R.color.muted), selectable = open).apply {
                    setPadding(dp(12), dp(8), dp(12), dp(10))
                    setLineSpacing(dpf(2.5f), 1f)
                    visibility = if (open) View.VISIBLE else View.GONE
                    tag = StringBuilder()
                }
                head.setOnClickListener {
                    open = !open
                    v.animate().cancel()
                    if (open) {
                        sep.visibility = View.VISIBLE
                        v.visibility = View.VISIBLE
                        if (!v.isTextSelectable) { v.setTextIsSelectable(true); v.isClickable = false }
                        v.text = (v.tag as? StringBuilder)?.toString() ?: ""
                        v.alpha = 0f
                        v.translationY = -dpf(4f)
                        v.animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(m3EmphasizedDecel).start()
                    } else if (v.visibility == View.VISIBLE) {
                        v.animate().alpha(0f).translationY(-dpf(4f)).setDuration(140).setInterpolator(m3EmphasizedAccel).withEndAction {
                            if (!open) { sep.visibility = View.GONE; v.visibility = View.GONE; v.alpha = 1f; v.translationY = 0f }
                        }.start()
                    } else {
                        sep.visibility = View.GONE
                        v.visibility = View.GONE
                    }
                    chev.animate().rotation(if (open) 180f else 0f).setDuration(200).setInterpolator(m3Standard).start()
                }
                card.addView(head, lp(width = -1))
                card.addView(sep, lp(width = -1, height = 1))
                card.addView(v, lp(width = -1))
                endToolGroup()
                msgContainer().addView(card, lp(top = 6, bottom = 2, width = -1))
                fadeIn(card, 8f)
                thinkRow = card
                thinkText = v
                v
            }
            val buf = (tv.tag as? StringBuilder) ?: StringBuilder().also { tv.tag = it }
            if (live) {
                buf.append(t)
                val now = android.os.SystemClock.uptimeMillis()
                if (tv.visibility == View.VISIBLE && now - thinkLastRender >= 60L) {
                    tv.text = buf.toString()
                    thinkLastRender = now
                }
            } else {
                buf.setLength(0); buf.append(t)
                if (tv.visibility == View.VISIBLE) tv.text = buf.toString()
            }
            scrollBottom()
        } else {
            if (thinkingMode == "collapsed") {
                thinkRow?.let { card ->
                    if (card.childCount >= 3) {
                        card.getChildAt(1).visibility = View.GONE
                        card.getChildAt(2).visibility = View.GONE
                    }
                }
            }
            val box = textBubble ?: run {
                val v = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    tag = HashMap<Int, Boolean>() // 记录本气泡内各表格的横/竖版切换状态
                }
                endToolGroup()
                msgContainer().addView(v, lp(top = 10, bottom = 4, width = -1))
                fadeIn(v, 8f)
                textBubble = v
                textRaw.setLength(0)
                textLastRender = 0L
                thinkText = null
                thinkRow = null
                v
            }
            if (live) {
                textRaw.append(t)
                val now = android.os.SystemClock.uptimeMillis()
                if (now - textLastRender >= 60L) renderTextBubble(box)   // 流式时节流重绘，最终在 clearStreaming 里补一次完整渲染
            } else {
                // 历史回放：delta 是累积全文；若 call 方按增量喂（同一气泡多次调用），这里兼容两种
                textRaw.setLength(0); textRaw.append(t)
                renderTextBubble(box)
            }
            scrollBottom()
        }
    }

    private fun mdStyle(): Markdown.Style = Markdown.Style(
        text = color(R.color.text),
        muted = color(R.color.muted),
        accent = if (palette.light) palette.accent else palette.accentBright,
        codeBg = color(R.color.surface2),
        density = resources.displayMetrics.density,
        onLink = { url -> openMdLink(url) },
        border = color(R.color.border),
    )

    private fun renderTextBubble(box: LinearLayout) {
        renderMarkdownInto(box, textRaw.toString(), 15f)
        textLastRender = android.os.SystemClock.uptimeMillis()
    }

    private fun makeRichTextView(md: String, st: Markdown.Style, baseSize: Float): TextView =
        text("", baseSize, color(R.color.text), selectable = true).apply {
            setLineSpacing(dpf(3f), 1f)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
            text = Markdown.render(md, st, baseSize)
        }

    /**
     * 将 Markdown 按块渲染到容器中：普通富文本走轻量 TextView，
     * 表格与围栏代码块走手机端专属适配卡片（支持横/竖版切换、横向滚动、全屏/横屏查看、复制）。
     */
    @Suppress("UNCHECKED_CAST")
    private fun renderMarkdownInto(box: LinearLayout, raw: String, baseSize: Float) {
        val st = mdStyle()
        if (!Markdown.hasBlockElements(raw)) {
            val existing = if (box.childCount == 1) box.getChildAt(0) as? TextView else null
            if (existing != null) {
                existing.text = Markdown.render(raw, st, baseSize)
            } else {
                box.removeAllViews()
                box.addView(makeRichTextView(raw, st, baseSize), lp(width = -1))
            }
            return
        }
        val blocks = Markdown.parseBlocks(raw)
        if (blocks.size == 1 && blocks[0] is Markdown.Block.RichText) {
            val md = (blocks[0] as Markdown.Block.RichText).markdown
            val existing = if (box.childCount == 1) box.getChildAt(0) as? TextView else null
            if (existing != null) {
                existing.text = Markdown.render(md, st, baseSize)
            } else {
                box.removeAllViews()
                box.addView(makeRichTextView(md, st, baseSize), lp(width = -1))
            }
            return
        }
        val modeMap = (box.tag as? MutableMap<Int, Boolean>) ?: HashMap<Int, Boolean>().also { box.tag = it }
        box.removeAllViews()
        var tableIdx = 0
        for ((idx, blk) in blocks.withIndex()) {
            val topGap = if (idx == 0) 0 else 8
            when (blk) {
                is Markdown.Block.RichText -> {
                    box.addView(makeRichTextView(blk.markdown, st, baseSize), lp(top = topGap, width = -1))
                }
                is Markdown.Block.Table -> {
                    box.addView(buildTableCard(blk, st, tableIdx++, modeMap, inFullscreen = false), lp(top = topGap, bottom = 2, width = -1))
                }
                is Markdown.Block.Code -> {
                    box.addView(buildCodeCard(blk), lp(top = topGap, bottom = 2, width = -1))
                }
            }
        }
    }

    private fun copyPlainText(label: String, content: String, toastMsg: String) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, content))
            android.widget.Toast.makeText(this, toastMsg, android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Exception) { }
    }

    /** 手机端围栏代码块卡片：顶部语言标识 + 一键复制，内部横向滚动不乱折行。 */
    private fun buildCodeCard(code: Markdown.Block.Code): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.surface2), 12, dp(1), color(R.color.border))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(8), dp(6))
            background = roundedCorners(tintAlpha(color(R.color.surface3), if (palette.light) 130 else 150), 12, 12, 0, 0)
        }
        val langLabel = code.lang.ifEmpty { "代码" }
        head.addView(closeable(text(langLabel, 11.5f, color(R.color.muted), medium = true, mono = true)), LinearLayout.LayoutParams(0, -2, 1f))
        val copyBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rippleBg(Color.TRANSPARENT, 8)
            isClickable = true; isFocusable = true
            addView(icon(R.drawable.ic_copy, 13, color(R.color.muted)), lp(end = 4, width = 13, height = 13))
            addView(closeable(text("复制", 11.5f, color(R.color.muted), medium = true)))
            setOnClickListener { copyPlainText("code", code.code, "已复制代码") }
        }
        head.addView(copyBtn, lp(width = -2))
        card.addView(head, lp(width = -1))
        card.addView(divider(), lp(width = -1, height = 1))
        val hsv = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val codeTv = text(code.code, 12.5f, color(R.color.text), mono = true, selectable = true).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setLineSpacing(dpf(2.5f), 1f)
            setHorizontallyScrolling(true)
        }
        hsv.addView(codeTv, ViewGroup.LayoutParams(-2, -2))
        card.addView(hsv, lp(width = -1))
        return card
    }

    /**
     * 手机端表格专属卡片：支持「横版（网格横滑）」与「竖版（单手阅读记录卡片）」一键切换，
     * 并支持全屏查看（含横屏旋转）与一键复制 Markdown。
     */
    private fun buildTableCard(
        table: Markdown.Block.Table,
        st: Markdown.Style,
        tableIdx: Int,
        modeMap: MutableMap<Int, Boolean>,
        inFullscreen: Boolean,
    ): LinearLayout {
        val colCount = table.headers.size
        val rowCount = table.rows.size
        // 手机竖屏下 4 列及以上默认竖版卡片更易读，3 列及以下默认横版表格；用户手动切换后记住选择
        var vertical = modeMap[tableIdx] ?: (colCount >= 4 && !inFullscreen)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.panel), 14, dp(1), color(R.color.border))
            elevation = if (inFullscreen) 0f else dpf(1f)
        }

        // 顶部工具栏：维度信息 + [横版|竖版] 分段切换 + 全屏 + 复制
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(8), dp(7))
            background = roundedCorners(color(R.color.surface2), 14, 14, 0, 0)
        }
        val metaText = "表格 · ${colCount}列×${rowCount}行"
        bar.addView(closeable(text(metaText, 11.5f, color(R.color.muted), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))

        // 分段切换器 [横版 | 竖版]
        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = rounded(color(R.color.bg), 999, dp(1), color(R.color.border))
        }
        val btnH = closeable(text("横版", 11.5f, color(R.color.text), medium = true)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(4), dp(9), dp(4))
            isClickable = true; isFocusable = true
        }
        val btnV = closeable(text("竖版", 11.5f, color(R.color.text), medium = true)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(4), dp(9), dp(4))
            isClickable = true; isFocusable = true
        }
        segWrap.addView(btnH, lp(width = -2))
        segWrap.addView(btnV, lp(width = -2))
        bar.addView(segWrap, lp(end = 6, width = -2))

        if (!inFullscreen) {
            val fullBtn = closeable(text("全屏", 11.5f, color(R.color.accent_bright), medium = true)).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(5), dp(8), dp(5))
                background = rippleBg(tintAlpha(color(R.color.accent), if (palette.light) 26 else 36), 999)
                isClickable = true; isFocusable = true
                setOnClickListener { showTableFullscreen(table, vertical) }
            }
            bar.addView(fullBtn, lp(end = 4, width = -2))
        }

        val copyBtn = FrameLayout(this).apply {
            background = rippleBg(Color.TRANSPARENT, 999)
            isClickable = true; isFocusable = true
            addView(icon(R.drawable.ic_copy, 14, color(R.color.muted)), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
            setOnClickListener { copyPlainText("table", table.rawMarkdown, "已复制表格") }
        }
        bar.addView(copyBtn, lp(width = 28, height = 28))

        card.addView(bar, lp(width = -1))
        card.addView(divider(), lp(width = -1, height = 1))

        val bodyHost = FrameLayout(this)
        card.addView(bodyHost, lp(width = -1))

        fun applyMode(isVert: Boolean) {
            vertical = isVert
            modeMap[tableIdx] = isVert
            if (isVert) {
                btnV.background = rounded(color(R.color.accent), 999)
                btnV.setTextColor(onAccent())
                btnH.background = null
                btnH.setTextColor(color(R.color.muted))
            } else {
                btnH.background = rounded(color(R.color.accent), 999)
                btnH.setTextColor(onAccent())
                btnV.background = null
                btnV.setTextColor(color(R.color.muted))
            }
            bodyHost.removeAllViews()
            val content = if (isVert) buildVerticalTableView(table, st) else buildHorizontalTableView(table, st, inFullscreen)
            bodyHost.addView(content, FrameLayout.LayoutParams(-1, -2))
        }

        btnH.setOnClickListener { if (vertical) applyMode(false) }
        btnV.setOnClickListener { if (!vertical) applyMode(true) }
        applyMode(vertical)
        return card
    }

    /** 横版网格表格：支持横向丝滑滑动、列对齐、表头强调、斑马纹、行内 Markdown。 */
    private fun buildHorizontalTableView(table: Markdown.Block.Table, st: Markdown.Style, inFullscreen: Boolean): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val hsv = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        val tl = TableLayout(this).apply {
            isShrinkAllColumns = false
            isStretchAllColumns = false
        }
        val cellMaxW = dp(if (inFullscreen) 300 else 215)
        val cellMinW = dp(64)
        val borderC = color(R.color.border)
        val headBg = tintAlpha(color(R.color.accent), if (palette.light) 22 else 30)
        val stripeBg = tintAlpha(color(R.color.surface2), if (palette.light) 150 else 120)

        fun cellGravity(align: Markdown.TableAlign): Int = when (align) {
            Markdown.TableAlign.CENTER -> Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
            Markdown.TableAlign.RIGHT -> Gravity.END or Gravity.CENTER_VERTICAL
            Markdown.TableAlign.LEFT -> Gravity.START or Gravity.CENTER_VERTICAL
        }

        fun makeCell(raw: String, align: Markdown.TableAlign, isHeader: Boolean): TextView {
            return text("", if (isHeader) 13f else 13.5f, color(R.color.text), medium = isHeader, selectable = true).apply {
                text = Markdown.renderInline(raw, st, bold = isHeader)
                gravity = cellGravity(align)
                minWidth = cellMinW
                maxWidth = cellMaxW
                setPadding(dp(12), dp(9), dp(12), dp(9))
                setLineSpacing(dpf(2.5f), 1f)
                movementMethod = LinkMovementMethod.getInstance()
                highlightColor = Color.TRANSPARENT
            }
        }

        // 表头行
        val headRow = TableRow(this).apply { setBackgroundColor(headBg) }
        for ((ci, h) in table.headers.withIndex()) {
            val align = table.alignments.getOrElse(ci) { Markdown.TableAlign.LEFT }
            headRow.addView(makeCell(h, align, isHeader = true))
        }
        tl.addView(headRow, TableLayout.LayoutParams(-2, -2))
        tl.addView(View(this).apply { setBackgroundColor(color(R.color.border_accent)) }, TableLayout.LayoutParams(-1, dp(1)))

        // 数据行
        for ((ri, r) in table.rows.withIndex()) {
            val tr = TableRow(this).apply {
                if (ri % 2 == 1) setBackgroundColor(stripeBg)
            }
            for ((ci, cell) in r.withIndex()) {
                val align = table.alignments.getOrElse(ci) { Markdown.TableAlign.LEFT }
                tr.addView(makeCell(cell, align, isHeader = false))
            }
            tl.addView(tr, TableLayout.LayoutParams(-2, -2))
            if (ri < table.rows.lastIndex) {
                tl.addView(View(this).apply { setBackgroundColor(borderC) }, TableLayout.LayoutParams(-1, 1))
            }
        }
        hsv.addView(tl, ViewGroup.LayoutParams(-2, -2))
        wrap.addView(hsv, lp(width = -1))
        if (!inFullscreen && table.headers.size >= 3) {
            val hint = closeable(text("← 左右滑动查看完整表格，或点右上「竖版」切换卡片视图 →", 11f, color(R.color.extra_muted))).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(5), dp(8), dp(6))
                background = roundedCorners(tintAlpha(color(R.color.surface2), 110), 0, 0, 14, 14)
            }
            wrap.addView(divider(), lp(width = -1, height = 1))
            wrap.addView(hint, lp(width = -1))
        }
        return wrap
    }

    /** 竖版记录卡片视图：每行数据一张清晰卡片，手机单手竖屏阅读无需横滑。 */
    private fun buildVerticalTableView(table: Markdown.Block.Table, st: Markdown.Style): View {
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        if (table.rows.isEmpty()) {
            list.addView(text("（无数据行）", 13f, color(R.color.muted)), lp(width = -1))
            return list
        }
        val colCount = table.headers.size
        val useLeadTitle = colCount >= 2 && table.rows.any { it.firstOrNull()?.isNotBlank() == true }
        val badgeBg = tintAlpha(color(R.color.accent), if (palette.light) 26 else 38)

        for ((ri, row) in table.rows.withIndex()) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(color(R.color.bg), 10, dp(1), color(R.color.border))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            // 卡片头部：行号徽章 + 第 1 列主标题（当列数 >= 2 时）
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val numBadge = closeable(text("#${ri + 1}", 11f, color(R.color.accent_bright), medium = true)).apply {
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = rounded(badgeBg, 999)
            }
            head.addView(numBadge, lp(end = 8, width = -2))
            val startCol = if (useLeadTitle) {
                val firstVal = row.getOrElse(0) { "" }
                val titleTv = text("", 14f, color(R.color.text), medium = true, selectable = true).apply {
                    text = Markdown.renderInline(firstVal.ifBlank { "—" }, st, bold = true)
                    movementMethod = LinkMovementMethod.getInstance()
                    highlightColor = Color.TRANSPARENT
                    setLineSpacing(dpf(2f), 1f)
                }
                head.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f))
                val h0 = table.headers.getOrElse(0) { "" }.trim()
                if (h0.isNotEmpty()) {
                    head.addView(closeable(text(h0, 11f, color(R.color.extra_muted))), lp(start = 6, width = -2))
                }
                1
            } else 0
            item.addView(head, lp(width = -1))
            if (startCol < colCount) {
                item.addView(divider(), lp(top = 8, bottom = 6, width = -1, height = 1))
            }
            // 字段键值列表
            for (ci in startCol until colCount) {
                val k = table.headers.getOrElse(ci) { "列 ${ci + 1}" }.ifBlank { "列 ${ci + 1}" }
                val v = row.getOrElse(ci) { "" }
                val kv = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    setPadding(0, dp(4), 0, dp(4))
                }
                val keyTv = text("", 12f, color(R.color.muted), medium = true).apply {
                    text = Markdown.renderInline(k, st, bold = false)
                    maxWidth = dp(112)
                    setLineSpacing(dpf(2f), 1f)
                }
                val valTv = text("", 13.5f, color(R.color.text), selectable = true).apply {
                    text = if (v.isBlank()) "—" else Markdown.renderInline(v, st, bold = false)
                    movementMethod = LinkMovementMethod.getInstance()
                    highlightColor = Color.TRANSPARENT
                    setLineSpacing(dpf(2.5f), 1f)
                }
                kv.addView(keyTv, lp(end = 10, width = 96))
                kv.addView(valTv, LinearLayout.LayoutParams(0, -2, 1f))
                item.addView(kv, lp(width = -1))
                if (ci < colCount - 1) {
                    item.addView(View(this).apply { setBackgroundColor(tintAlpha(color(R.color.border), 130)) }, lp(width = -1, height = 1))
                }
            }
            list.addView(item, lp(bottom = if (ri < table.rows.lastIndex) 8 else 0, width = -1))
        }
        return list
    }

    /** 全屏表格查看器：支持横版/竖版切换、一键旋转横屏、自由双轴滚动与复制。 */
    private fun showTableFullscreen(table: Markdown.Block.Table, initialVertical: Boolean) {
        hideOverlay()
        val st = mdStyle()
        var vertical = initialVertical
        var landscape = false

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(color(R.color.bg))
            isClickable = true
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 顶栏
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = roundedCorners(color(R.color.panel), 0, 0, 0, 0)
        }
        bar.addView(closeable(text("表格 · ${table.headers.size}列×${table.rows.size}行", 14f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))

        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = rounded(color(R.color.bg), 999, dp(1), color(R.color.border))
        }
        val btnH = closeable(text("横版", 12f, color(R.color.text), medium = true)).apply {
            gravity = Gravity.CENTER; setPadding(dp(10), dp(5), dp(10), dp(5)); isClickable = true; isFocusable = true
        }
        val btnV = closeable(text("竖版", 12f, color(R.color.text), medium = true)).apply {
            gravity = Gravity.CENTER; setPadding(dp(10), dp(5), dp(10), dp(5)); isClickable = true; isFocusable = true
        }
        segWrap.addView(btnH, lp(width = -2))
        segWrap.addView(btnV, lp(width = -2))
        bar.addView(segWrap, lp(end = 6, width = -2))

        val rotBtn = closeable(text("横屏", 12f, color(R.color.accent_bright), medium = true)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rippleBg(tintAlpha(color(R.color.accent), if (palette.light) 26 else 38), 999)
            isClickable = true; isFocusable = true
        }
        rotBtn.setOnClickListener {
            if (!landscape) {
                if (savedOrientation == null) savedOrientation = requestedOrientation
                try { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE } catch (_: Exception) { }
                landscape = true
                rotBtn.text = "竖屏"
            } else {
                val prev = savedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                savedOrientation = null
                try { requestedOrientation = prev } catch (_: Exception) { }
                landscape = false
                rotBtn.text = "横屏"
            }
        }
        bar.addView(rotBtn, lp(end = 6, width = -2))

        val copyBtn = FrameLayout(this).apply {
            background = rippleBg(color(R.color.surface2), 999)
            isClickable = true; isFocusable = true
            addView(icon(R.drawable.ic_copy, 15, color(R.color.text)), FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER))
            setOnClickListener { copyPlainText("table", table.rawMarkdown, "已复制表格") }
        }
        bar.addView(copyBtn, lp(end = 6, width = 32, height = 32))

        val closeBtn = closeable(text("关闭", 12.5f, color(R.color.text), medium = true)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = rippleBg(color(R.color.surface2), 999, dp(1), color(R.color.border))
            isClickable = true; isFocusable = true
            setOnClickListener { hideOverlay() }
        }
        bar.addView(closeBtn, lp(width = -2))

        root.addView(bar, lp(width = -1))
        root.addView(divider(), lp(width = -1, height = 1))

        val sv = tidyScroll(ScrollView(this).apply { isFillViewport = false })
        val contentHost = FrameLayout(this).apply { setPadding(dp(10), dp(10), dp(10), dp(20)) }
        sv.addView(contentHost, ViewGroup.LayoutParams(-1, -2))
        root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))

        fun applyMode(isVert: Boolean) {
            vertical = isVert
            if (isVert) {
                btnV.background = rounded(color(R.color.accent), 999)
                btnV.setTextColor(onAccent())
                btnH.background = null
                btnH.setTextColor(color(R.color.muted))
            } else {
                btnH.background = rounded(color(R.color.accent), 999)
                btnH.setTextColor(onAccent())
                btnV.background = null
                btnV.setTextColor(color(R.color.muted))
            }
            contentHost.removeAllViews()
            val cardWrap = FrameLayout(this).apply {
                background = rounded(color(R.color.panel), 14, dp(1), color(R.color.border))
            }
            val inner = if (isVert) buildVerticalTableView(table, st) else buildHorizontalTableView(table, st, inFullscreen = true)
            cardWrap.addView(inner, FrameLayout.LayoutParams(-1, -2))
            contentHost.addView(cardWrap, FrameLayout.LayoutParams(-1, -2))
        }
        btnH.setOnClickListener { if (vertical) applyMode(false) }
        btnV.setOnClickListener { if (!vertical) applyMode(true) }
        applyMode(vertical)

        scrim.addView(root, FrameLayout.LayoutParams(-1, -1))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        fadeIn(root, 12f)
    }

    /** Markdown 链接点击：http(s)/mailto 用浏览器打开，其它（本地文件路径）复制到剪贴板。 */
    private fun openMdLink(url: String) {
        val u = url.trim()
        if (u.startsWith("http://", true) || u.startsWith("https://", true) || u.startsWith("mailto:", true)) {
            try {
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u)))
                return
            } catch (_: Exception) { }
        }
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("link", u))
            android.widget.Toast.makeText(this, "已复制：$u", android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Exception) { }
    }

    private fun clearStreaming() {
        // 流式期间是节流渲染的：收尾前用完整原始文本再渲染一次，保证最终样式齐全
        thinkText?.let { tv ->
            val buf = tv.tag as? StringBuilder
            if (buf != null && tv.visibility == View.VISIBLE) tv.text = buf.toString()
        }
        textBubble?.let { tv -> if (textRaw.isNotEmpty()) renderTextBubble(tv) }
        textRaw.setLength(0)
        textBubble = null
        thinkText = null
        thinkRow = null
        thinkLastRender = 0L
    }


    private fun addSystem(s: String, err: Boolean = false) {
        if (s.isEmpty()) return
        endToolGroup()
        val tv = text(s, 12f, if (err) color(R.color.err) else color(R.color.muted)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        msgContainer().addView(tv, lp(top = 8, bottom = 4, width = -1))
        fadeIn(tv, 6f)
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

    private fun addToolUse(id: String, name: String, summary: String, input: String = ""): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.panel), 11, dp(1), color(R.color.border))
            setPadding(dp(2), dp(1), dp(2), dp(1))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = rippleBg(Color.TRANSPARENT, 9)
            isClickable = true; isFocusable = true
        }
        head.addView(icon(toolIcon(name), 15, color(R.color.muted)), lp(end = 8, width = 15, height = 15))
        val headText = TextView(this).apply {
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
        head.addView(headText, LinearLayout.LayoutParams(0, -2, 1f))
        val arrow = icon(R.drawable.ic_chevron_down, 13, color(R.color.extra_muted))
        head.addView(arrow, lp(start = 6, width = 13, height = 13))

        // 展开区容器（默认空且隐藏，点开时才由 ToolRow.ensureBody() 懒创建内部输入/输出视图）
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(8), 0, dp(8), dp(8)) }
        row.addView(head, lp(width = -1))
        row.addView(body, lp(width = -1))

        val tr = ToolRow(id, row, head, arrow, body)
        tr.input = input
        tr.toolName = name
        if (id.isNotEmpty()) toolViews[id] = tr
        lastToolId = id
        head.setOnClickListener { tr.applyExpanded(!tr.expanded) }
        // 连续的工具调用收进同一个折叠组（组头一行）；中间出现正文/思考/用户消息时会开新组
        val g = toolGroup ?: openToolGroup()
        g.add(tr)
        scrollBottom()
        return row
    }

    private fun addToolResult(toolUseId: String, isError: Boolean, preview: String, truncated: Boolean, full: String = "") {
        val tr = toolViews[toolUseId] ?: toolViews[lastToolId]
        if (tr != null) {
            tr.isError = isError
            tr.hasResult = true
            tr.result = if (full.isNotEmpty()) full else preview
            tr.refresh()
            if (isError) tr.group?.onError()
        } else if (showToolResult || isError) {
            endToolGroup()
            addSystem((if (isError) "✗ " else "✓ ") + preview.replace("\n", " ").take(240) + if (truncated) " …" else "", isError)
        }
        scrollBottom()
    }

    /** 用户消息气泡（可带附件小卡片）。长按弹出 Fork / 回退 / 编辑 / 复制 操作面板。 */
    private fun addUserMessage(s: String, atts: JSONArray?, msgId: String = "") {
        endToolGroup()
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        if (atts != null && atts.length() > 0) {
            val row = FlowLayout(this)
            for (i in 0 until atts.length()) {
                val a = atts.optJSONObject(i) ?: continue
                val isImg = a.optString("kind") == "image"
                val attId = a.optString("id", "")
                val nm = a.optString("name")
                if (isImg && attId.isNotEmpty()) {
                    // 图片附件：缩略图（按 id 向后端取一次）+ 文件名，点开看大图
                    val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
                    val iv = ImageView(this).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        background = rounded(color(R.color.surface3), 10)
                        layoutParams = LinearLayout.LayoutParams(dp(92), dp(92))
                    }
                    iv.isClickable = true; iv.isFocusable = true
                    iv.setOnClickListener { openAttachmentImage(attId, nm) }
                    card.addView(iv)
                    attachImageSlot(attId, iv, card)
                    card.addView(closeable(text(if (nm.length > 10) nm.take(8) + "…" else nm, 11.5f, color(R.color.muted))).apply {
                        gravity = Gravity.CENTER; maxWidth = dp(92)
                    }, lp(top = 3))
                    row.addView(card, lp(end = 8, bottom = 6))
                } else {
                    val c = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        background = rounded(color(R.color.surface2), 8, dp(1), color(R.color.border))
                    }
                    c.addView(icon(if (isImg) R.drawable.ic_image else R.drawable.ic_file, 13, color(R.color.muted)), lp(end = 6, width = 13, height = 13))
                    c.addView(closeable(text(if (nm.length > 18) nm.take(16) + "…" else nm, 12f, color(R.color.muted))))
                    row.addView(c, lp(end = 6, bottom = 4))
                }
            }
            wrap.addView(row, lp(width = -2))
        }
        if (s.isNotEmpty()) {
            val tv = text(s, 15.5f, color(R.color.text), selectable = false).apply {
                setPadding(dp(16), dp(11), dp(16), dp(11))
                background = roundedCorners(color(R.color.surface3), 22, 6, 22, 22, dp(1), tintAlpha(color(R.color.accent), 56))
                elevation = dpf(1f)
                setLineSpacing(dpf(3.5f), 1f)
                setOnLongClickListener { showMessageActions(msgId, s); true }
            }
            tv.maxWidth = ((dp(chatW) - dp(40)) * 0.86f).toInt()
            // 必须显式 WRAP_CONTENT：竖向 LinearLayout 默认给 MATCH_PARENT，父容器是 wrap_content 时
            // 会先按附件行宽度二次测量，导致气泡被压成一行的宽度并把文字裁掉
            wrap.addView(tv, LinearLayout.LayoutParams(-2, -2))
        }
        val p = lp(top = 14, bottom = 8)
        p.gravity = Gravity.END
        msgContainer().addView(wrap, p)
        fadeIn(wrap, 10f)
        scrollBottom()
    }

    // ---------------------------------------------------------------- 用户消息长按操作（Fork / 回退 / 编辑 / 复制）
    /** 底部弹层：长按用户消息后选择操作。Fork / 回退 / 编辑都会在手机端从这条消息处派生一个手机分支。 */
    private fun showMessageActions(msgId: String, text: String) {
        hideOverlay()
        val canAct = msgId.isNotEmpty()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true; setOnClickListener { hideOverlay() }
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(18))
            background = roundedCorners(color(R.color.panel), 28, 28, 0, 0, dp(1), color(R.color.border))
            elevation = dpf(14f)
            isClickable = true; setOnClickListener { }
        }
        val handle = FrameLayout(this).apply {
            addView(View(this@MainActivity).apply { background = rounded(color(R.color.border_accent), 999) }, FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER))
        }
        sheet.addView(handle, lp(top = 4, bottom = 10, width = -1))
        sheet.addView(closeable(text("这条消息", 12f, color(R.color.muted), medium = true)), lp(start = 12, bottom = 6))
        val preview = text(text.replace("\n", " "), 13f, color(R.color.text)).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(color(R.color.surface2), 14, dp(1), color(R.color.border))
        }
        sheet.addView(preview, lp(start = 4, end = 4, bottom = 8, width = -1))
        fun row(iconRes: Int, title: String, sub: String, enabled: Boolean, onClick: () -> Unit) {
            val fg = if (enabled) color(R.color.text) else color(R.color.extra_muted)
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = if (enabled) rippleBg(Color.TRANSPARENT, 14) else rounded(Color.TRANSPARENT, 14)
                isClickable = enabled; isFocusable = enabled
                if (enabled) setOnClickListener { hideOverlay(); onClick() }
            }
            r.addView(icon(iconRes, 18, if (enabled) color(R.color.accent_bright) else color(R.color.extra_muted)), lp(end = 14, width = 18, height = 18))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(closeable(text(title, 14.5f, fg, medium = true)))
            col.addView(closeable(text(sub, 11.5f, color(R.color.muted))), lp(top = 2))
            r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            sheet.addView(r, lp(width = -1))
        }
        row(R.drawable.ic_git_branch, "从此处 Fork", "分出一个独立的新对话（保留到这里为止的上下文）；原对话不受影响", canAct) {
            send(JSONObject().put("type", "message_action").put("op", "fork").put("message_id", msgId))
        }
        row(R.drawable.ic_restore, "回退到这里", "回到这条消息之前，并把原文填回输入框", canAct) {
            send(JSONObject().put("type", "message_action").put("op", "rewind").put("message_id", msgId).put("text", text))
        }
        row(R.drawable.ic_pencil, "编辑并发送", "修改这条消息后重新发送", canAct) { showEditMessageDialog(msgId, text) }
        row(R.drawable.ic_copy, "复制", "复制这条消息的全文", text.isNotEmpty()) {
            try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("message", text))
                android.widget.Toast.makeText(this, "已复制", android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: Exception) { }
        }
        if (activeKind == "live" || activeKind == "mirror" || activeKind == "waiting") {
            val hint = if (activeKind == "live") "真同步会话：Fork 会分出一个独立的新对话（手机端控制），原对话不受影响；回退 / 编辑会改写当前对话。"
            else if (activeKind == "waiting") "桌面端刚回退了会话、还没继续：Fork / 回退 / 编辑会从这条消息处派生一个由手机控制的新分支；桌面端原会话不受影响。"
            else "只读镜像会话：Fork 会分出一个独立的新对话（手机端控制），原对话不受影响；回退 / 编辑会改写当前对话。"
            sheet.addView(closeable(text(hint, 11f, color(R.color.extra_muted))), lp(start = 12, top = 8, end = 12, width = -1))
        }
        if (!canAct) sheet.addView(closeable(text("这条消息缺少定位信息（旧缓存），请重新进入会话后再试；目前只能复制", 11f, color(R.color.extra_muted))), lp(start = 12, top = 8, end = 12, width = -1))
        scrim.addView(sheet, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        slideUpIn(sheet)
    }

    /** 编辑并发送：修改后从这条消息处派生分支并立即发送。 */
    private fun showEditMessageDialog(msgId: String, text: String) {
        hideOverlay()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(if (palette.light) 0x66000000 else 0x99000000.toInt())
            isClickable = true; setOnClickListener { hideOverlay() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border_accent))
            isClickable = true; setOnClickListener { }
        }
        card.addView(text("编辑并发送", 17f, color(R.color.text), medium = true), lp(width = -1))
        card.addView(closeable(text("会从这条消息处分出新对话，并把修改后的内容发给 Claude", 11f, color(R.color.muted))), lp(top = 4, width = -1))
        val edit = EditText(this).apply {
            setText(text); setSelection(text.length)
            setTextColor(color(R.color.text)); setHintTextColor(color(R.color.extra_muted)); hint = "消息内容"
            textSize = 15f; minLines = 3; maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(color(R.color.surface2), 12, dp(1), Color.TRANSPARENT)
            setOnFocusChangeListener { _, has -> background = rounded(color(R.color.surface2), 12, dp(1), if (has) color(R.color.border_focus) else Color.TRANSPARENT) }
            tintInput(this)
        }
        card.addView(edit, lp(top = 12, width = -1))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        actions.addView(text("取消", 14f, color(R.color.text), medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); background = rippleBg(color(R.color.surface2), 12)
            isClickable = true; isFocusable = true; setOnClickListener { hideOverlay() }
        }, lp(height = 38, width = -2))
        actions.addView(text("发送", 14f, onAccent(), medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(18), 0, dp(18), 0); background = rippleBg(color(R.color.accent), 12)
            isClickable = true; isFocusable = true
            setOnClickListener {
                val t = edit.text.toString().trim(); if (t.isEmpty()) return@setOnClickListener
                hideOverlay()
                send(JSONObject().put("type", "message_action").put("op", "edit").put("message_id", msgId).put("text", t))
            }
        }, lp(start = 8, height = 38, width = -2))
        card.addView(actions, lp(top = 14, width = -1))
        scrim.addView(card, FrameLayout.LayoutParams(minOf(screenW - dp(40), dp(440)), -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
        edit.requestFocus()
        edit.post { (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun addBubble(s: String, user: Boolean) {
        if (user) addUserMessage(s, null)
        else {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                tag = HashMap<Int, Boolean>()
            }
            renderMarkdownInto(box, s, 15f)
            msgContainer().addView(box, lp(top = 6, width = -1))
            fadeIn(box, 8f)
            scrollBottom()
        }
    }

    // ---------------------------------------------------------------- 权限审批卡片（Material 3 卡片样式）
    private fun newPermCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(color(R.color.panel), 22, dp(1), color(R.color.border_accent))
        elevation = dpf(4f)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    /** M3 胶囊操作按钮：primary 用主题强调色实心填充，次要按钮用 tonal surface + 细描边。 */
    private fun permBtn(label: String, iconRes: Int, primary: Boolean, onClick: () -> Unit): LinearLayout {
        val fg = if (primary) onAccent() else color(R.color.text)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(18), 0)
            background = if (primary) rippleBg(color(R.color.accent), 999) else rippleBg(color(R.color.surface2), 999, dp(1), color(R.color.border_accent))
            elevation = if (primary) dpf(2f) else 0f
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        addPressScale(row, 0.95f)
        row.addView(icon(iconRes, 15, fg))
        row.addView(closeable(text(label, 14f, fg, medium = true)), lp(start = 7))
        return row
    }

    private fun detailBox(detail: String): TextView = text(detail, 12f, color(R.color.muted), mono = true, selectable = true).apply {
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = rounded(color(R.color.surface2), 9, dp(1), color(R.color.border))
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
        endToolGroup()
        msgContainer().addView(card, lp(top = 12, bottom = 8, width = -1))
        fadeIn(card, 14f)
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
                val q = questions.optJSONObject(i) ?: continue
                qList.add(q); sel.add(HashSet()); other.add("")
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
                val o = opts.optJSONObject(oi) ?: continue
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
                val label = opts.optJSONObject(oi)?.optString("label", "") ?: continue
                // body 子 View 顺序：0 = 问题文本，1..n = 选项行，n+1 = 其他回答输入框
                val row = body.getChildAt(1 + oi) as? LinearLayout ?: continue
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
        val statusColor = when {
            interrupted || released || expired -> color(R.color.muted)
            allow -> color(R.color.ok)
            else -> color(R.color.err)
        }
        val label = text(
            when {
                interrupted -> "已中断"
                released -> "已转交桌面端处理"
                expired -> "已过期（进程退出）"
                allow -> "✓ 已允许"
                else -> "✗ 已拒绝"
            },
            13f, statusColor, medium = true
        )
        val idx = card.indexOfChild(actions)
        if (idx >= 0) {
            card.removeView(actions)
            card.addView(label, idx, lp(top = 10))
            permActions.remove(id)
        }
    }

    private fun onTurnEnd(ev: JSONObject) {
        endToolGroup()
        if (!showMeta) {
            if (ev.optBoolean("is_error")) {
                val r = ev.optString("result")
                addSystem(if (r.isNotEmpty()) "错误: " + r.take(300) else "本轮出错", err = true)
            }
            return
        }
        val parts = ArrayList<String>()
        if (!ev.isNull("duration_ms")) parts.add("用时 ${String.format("%.1fs", ev.optDouble("duration_ms") / 1000.0)}")
        val hasTok = !ev.isNull("input_tokens") || !ev.isNull("output_tokens")
        if (hasTok) {
            val inTok = ev.optLong("input_tokens", 0)
            val outTok = ev.optLong("output_tokens", 0)
            val crTok = ev.optLong("cache_read_tokens", 0)
            val tokText = buildString {
                append("输入 ${fmtTokens(inTok)} / 输出 ${fmtTokens(outTok)}")
                if (crTok > 0) append(" / 缓存读 ${fmtTokens(crTok)}")
            }
            parts.add(tokText)
        }
        if (parts.isEmpty() && !ev.optBoolean("is_error")) parts.add("本轮结束")
        if (ev.optBoolean("is_error")) {
            parts.add("错误")
            val r = ev.optString("result")
            if (r.isNotEmpty()) addSystem("错误: " + r.take(300), err = true)
        }
        // 本轮结束后顺手刷新上下文用量与 git（chips / 面板显示最新值）
        if (ev.optString("subtype") == "success") {
            send(JSONObject().put("type", "get_context_usage"))
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, dp(6)) }
        row.addView(icon(R.drawable.ic_spark, 13, if (ev.optBoolean("is_error")) color(R.color.err) else color(R.color.accent_bright)), lp(end = 6, width = 13, height = 13))
        row.addView(closeable(text(parts.joinToString(" · "), 12f, if (ev.optBoolean("is_error")) color(R.color.err) else color(R.color.extra_muted))))
        row.addView(View(this).apply { setBackgroundColor(color(R.color.border)) }, LinearLayout.LayoutParams(0, dp(1), 1f).apply { leftMargin = dp(10) })
        msgContainer().addView(row, lp(width = -1))
        scrollBottom()
    }

    // ---------------------------------------------------------------- 会话列表（按桌面端分组）
    /** 主列表：置顶 / 桌面端手建分组 / 未分组 / 已归档（归档默认折叠，顶栏按钮打开）。 */
    /** 一组会话里按 fork 父子关系排成树：父行带展开箭头，子行缩进；父不在本组时子行按普通行显示。 */
    private data class ThreadRow(val item: JSONObject, val depth: Int, val hasKids: Boolean, val expanded: Boolean, val toggleKey: String)
    private fun threadRows(list: List<JSONObject>): List<ThreadRow> {
        val ids = list.map { it.optString("session_id") }.toSet()
        val children = HashMap<String, ArrayList<JSONObject>>()
        for (x in list) {
            val p = x.optString("forked_from", "")
            if (p.isNotEmpty() && p != x.optString("session_id") && ids.contains(p)) children.getOrPut(p) { ArrayList() }.add(x)
        }
        val out = ArrayList<ThreadRow>()
        fun walk(x: JSONObject, depth: Int) {
            val kids = children[x.optString("session_id")] ?: emptyList()
            val key = "k:" + x.optString("session_id")
            val isC = kids.isNotEmpty() && rowCollapsed.contains(key)
            out.add(ThreadRow(x, depth, kids.isNotEmpty(), kids.isNotEmpty() && !isC, key))
            if (!isC) for (k in kids) walk(k, depth + 1)
        }
        for (x in list) {
            val p = x.optString("forked_from", "")
            if (p.isEmpty() || p == x.optString("session_id") || !ids.contains(p)) walk(x, 0)
        }
        return out
    }

    /** 把未归入手建分组的会话按桌面端 savedEnvironment 规则分桶（已保存环境 / 文件夹 / This computer）；不适用时返回 null 走「未分组」。 */
    private data class FolderBucket(val key: String, val name: String, val list: List<JSONObject>)
    private fun folderBuckets(list: List<JSONObject>): List<FolderBucket>? {
        if (lastSessionsGroupBy != "savedEnvironment") return null
        if (list.none { it.optString("folder_key").isNotEmpty() }) return null
        val buckets = LinkedHashMap<String, FolderBucket>()
        for (x in list) {
            val fk = x.optString("folder_key", "none:default")
            val fn = x.optString("folder_name", "This computer")
            val cur = buckets[fk]
            if (cur == null) buckets[fk] = FolderBucket(fk, fn, arrayListOf(x))
            else (cur.list as ArrayList<JSONObject>).add(x)
        }
        val order = mapOf("env" to 0, "folder" to 1, "none" to 2)
        return buckets.values.sortedWith(compareBy<FolderBucket> { order[it.key.substringBefore(':')] ?: 9 }.thenBy { it.name.lowercase() })
    }

    private fun bucketIcon(key: String): Int = when {
        key.startsWith("env:") -> R.drawable.ic_server
        key.startsWith("folder:") -> R.drawable.ic_folder
        else -> R.drawable.ic_clock
    }

    private fun dirIconRes(iconName: String): Int = when (iconName) {
        "spark" -> R.drawable.ic_spark
        "pin" -> R.drawable.ic_pin
        "server" -> R.drawable.ic_server
        "folder" -> R.drawable.ic_folder
        "archive" -> R.drawable.ic_archive
        else -> R.drawable.ic_clock
    }

    /** 首屏轻量目录骨架渲染：先只展示目录名，待后台 sessions 到达后再无缝填充各目录里的会话。 */
    private fun renderSessionDirs(dirs: JSONArray?) {
        sessionsBox.removeAllViews()
        if (dirs == null || dirs.length() == 0) {
            sessionsBox.addView(text("加载中…", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        for (i in 0 until dirs.length()) {
            val d = dirs.optJSONObject(i) ?: continue
            val key = d.optString("key")
            val title = d.optString("name")
            if (key.isEmpty() || title.isEmpty()) continue
            val accent = d.optBoolean("accent", false)
            val isRunning = d.optBoolean("running", false)
            val isBusy = isRunning && d.optBoolean("busy", false)
            val isCollapsed = listCollapsed.contains(key)
            val gh = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(14), dp(6), dp(6))
                background = rippleBg(Color.TRANSPARENT, 8)
                isClickable = true; isFocusable = true
                setOnClickListener { if (isCollapsed) listCollapsed.remove(key) else listCollapsed.add(key); renderSessionDirs(lastSessionDirs) }
            }
            gh.addView(icon(if (isCollapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, 12, if (isRunning) color(R.color.dot_running) else color(R.color.extra_muted)), lp(end = if (isRunning) 6 else 4, width = 12, height = 12))
            if (isRunning) {
                gh.addView(View(this).apply { background = oval(color(if (isBusy) R.color.dot_running else R.color.dot_success)) }, lp(end = 6, width = 8, height = 8))
            } else {
                gh.addView(icon(dirIconRes(d.optString("icon")), 14, if (accent) color(R.color.accent_bright) else color(R.color.muted)), lp(end = 6, width = 14, height = 14))
            }
            gh.addView(closeable(text(title, 13f, if (isRunning) color(R.color.dot_running) else color(R.color.muted), medium = true)))
            gh.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            gh.addView(closeable(text("…", 12f, if (isRunning) color(R.color.dot_running) else color(R.color.extra_muted))))
            sessionsBox.addView(gh, lp(width = -1))
        }
    }

    private fun renderSessions(items: JSONArray?, dirsOnly: Boolean = false) {
        sessionsBox.removeAllViews()
        if (items == null) {
            if (lastSessionDirs != null && lastSessionDirs!!.length() > 0) { renderSessionDirs(lastSessionDirs); return }
            sessionsBox.addView(text("加载中…", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        if (items.length() == 0) {
            sessionsBox.addView(text("没有找到会话", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        val hasQuery = listFilter.trim().isNotEmpty()
        val includeArchived = hasQuery || showArchived
        val raw = ArrayList<JSONObject>()
        for (i in 0 until items.length()) raw.add(items.getJSONObject(i))
        val all = filterSessions(raw, listFilter)
        if (all.isEmpty()) {
            sessionsBox.addView(text(if (hasQuery) "没有匹配的会话" else "没有找到会话", 14f, color(R.color.muted)).apply { gravity = Gravity.CENTER }, lp(top = 48, width = -1))
            return
        }
        val running = all.filter { it.optBoolean("live") && !it.optBoolean("archived") }
        val pinned = all.filter { it.optBoolean("pinned") && !it.optBoolean("archived") }
        val archived = all.filter { it.optBoolean("archived") }
        val sections = ArrayList<Pair<String, String>>()
        lastSections?.let { sec -> for (i in 0 until sec.length()) { val s = sec.getJSONObject(i); if (s.optString("kind") == "manual" && s.optString("name").isNotEmpty()) sections.add(s.optString("id") to s.optString("name")) } }
        if (sections.isEmpty()) lastGroups?.let { grp -> for (i in 0 until grp.length()) { val g = grp.getJSONObject(i); sections.add(g.optString("id") to g.optString("name")) } }
        val groupedIds = sections.map { it.first }.toSet()
        val ungrouped = all.filter { !it.optBoolean("archived") && !it.optBoolean("pinned") && (it.optString("group_id").isEmpty() || !groupedIds.contains(it.optString("group_id"))) }
        fun sorted(list: List<JSONObject>) = list.sortedWith(compareByDescending<JSONObject> { it.optBoolean("live") }.thenByDescending { it.optLong("updated_at", 0) })
        fun sortedRunning(list: List<JSONObject>) = list.sortedWith(compareByDescending<JSONObject> { it.optString("status") == "busy" }.thenByDescending { it.optLong("updated_at", 0) })
        fun addGroup(key: String, title: String, iconRes: Int, list: List<JSONObject>, count: Int = list.size, forceCollapsed: Boolean = false, accent: Boolean = false) {
            if (list.isEmpty() && !forceCollapsed) return
            val isCollapsed = !hasQuery && listCollapsed.contains(key)
            val gh = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(14), dp(6), dp(6))
                background = rippleBg(Color.TRANSPARENT, 8)
                isClickable = true; isFocusable = true
                setOnClickListener { if (isCollapsed) listCollapsed.remove(key) else listCollapsed.add(key); renderSessions(lastSessionsItems) }
            }
            gh.addView(icon(if (isCollapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, 12, color(R.color.extra_muted)), lp(end = 4, width = 12, height = 12))
            gh.addView(icon(iconRes, 14, if (accent) color(R.color.accent_bright) else color(R.color.muted)), lp(end = 6, width = 14, height = 14))
            gh.addView(closeable(text(title, 13f, color(R.color.muted), medium = true)))
            gh.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            gh.addView(closeable(text(if (dirsOnly) "…" else "$count", 12f, color(R.color.extra_muted))))
            sessionsBox.addView(gh, lp(width = -1))
            if (dirsOnly || isCollapsed) return
            var animIdx = 0
            for (rt in threadRows(sorted(list))) {
                val r = buildSessionRow(rt.item, rt.depth, rt.hasKids, rt.expanded) { if (rowCollapsed.contains(rt.toggleKey)) rowCollapsed.remove(rt.toggleKey) else rowCollapsed.add(rt.toggleKey); renderSessions(lastSessionsItems) }
                sessionsBox.addView(r, lp(bottom = 4, width = -1))
                if (animIdx < 12) fadeIn(r, 10f, delay = animIdx * 24L)
                animIdx++
            }
        }
        var runningSeparatorIdx = -1
        if (running.isNotEmpty()) {
            val isCollapsed = !hasQuery && listCollapsed.contains("running")
            val hasBusy = running.any { it.optString("status") == "busy" }
            val gh = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(10), dp(6), dp(6))
                background = rippleBg(Color.TRANSPARENT, 8)
                isClickable = true; isFocusable = true
                setOnClickListener { if (isCollapsed) listCollapsed.remove("running") else listCollapsed.add("running"); renderSessions(lastSessionsItems) }
            }
            gh.addView(icon(if (isCollapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, 12, color(R.color.dot_running)), lp(end = 6, width = 12, height = 12))
            gh.addView(View(this).apply { background = oval(if (hasBusy) color(R.color.dot_running) else color(R.color.dot_success)) }, lp(end = 6, width = 8, height = 8))
            gh.addView(closeable(text("运行中", 13f, color(R.color.dot_running), medium = true)))
            gh.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            gh.addView(closeable(text(if (dirsOnly) "…" else "${running.size}", 12f, color(R.color.dot_running), medium = true)))
            sessionsBox.addView(gh, lp(width = -1))
            if (!dirsOnly && !isCollapsed) {
                var animIdx = 0
                for (rt in threadRows(sortedRunning(running))) {
                    val r = buildSessionRow(rt.item, rt.depth, rt.hasKids, rt.expanded) { if (rowCollapsed.contains(rt.toggleKey)) rowCollapsed.remove(rt.toggleKey) else rowCollapsed.add(rt.toggleKey); renderSessions(lastSessionsItems) }
                    sessionsBox.addView(r, lp(bottom = 4, width = -1))
                    if (animIdx < 12) fadeIn(r, 10f, delay = animIdx * 24L)
                    animIdx++
                }
            }
            sessionsBox.addView(divider(), lp(start = 6, end = 6, top = 6, bottom = 2, width = -1, height = 1))
            runningSeparatorIdx = sessionsBox.childCount - 1
        }
        addGroup("pinned", "置顶", R.drawable.ic_pin, pinned, accent = true)
        for ((gid, name) in sections) {
            val list = all.filter { !it.optBoolean("archived") && !it.optBoolean("pinned") && it.optString("group_id") == gid }
            addGroup("g:" + gid, name, R.drawable.ic_folder, list)
        }
        val buckets = folderBuckets(ungrouped)
        if (buckets != null) {
            for (b in buckets) addGroup("f:" + b.key, b.name, bucketIcon(b.key), b.list)
        } else {
            addGroup("sessions", "未分组", R.drawable.ic_clock, ungrouped)
        }
        if (archived.isNotEmpty() && includeArchived) addGroup("archived", "已归档", R.drawable.ic_archive, archived, forceCollapsed = false)
        // 归档平时折叠隐藏，点顶栏归档按钮或输入搜索词时自动显示
        if (runningSeparatorIdx == sessionsBox.childCount - 1) sessionsBox.removeViewAt(runningSeparatorIdx)
    }

    private fun buildSessionRow(it: JSONObject, depth: Int = 0, hasKids: Boolean = false, expanded: Boolean = true, onToggle: (() -> Unit)? = null): View {
        val sid = it.optString("session_id")
        val rowName = it.optString("name").ifEmpty { "会话 " + sid.take(8) }
        val owner = it.optString("owner", "history")
        val live = it.optBoolean("live", false)
        val status = it.optString("status", "")
        val busy = status == "busy"
        val isRemote = owner == "remote"
        val isActive = activeSid.isNotEmpty() && activeSid == sid
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // fork 子行：左侧缩进让到父行展开箭头（26dp+2dp）之后，再按层级每层缩进 22dp，和桌面端侧栏的层级一致
            val indentDp = if (depth > 0) 12 + 28 + depth * 22 else 12
            setPadding(dp(indentDp), dp(12), dp(6), dp(12))
            background = if (isActive) rippleBg(tintAlpha(color(R.color.accent), 34), 18, dp(1), tintAlpha(color(R.color.accent), 90)) else rippleBg(color(R.color.panel), 18, dp(1), color(R.color.border))
            isClickable = true; isFocusable = true
            setOnClickListener {
                if (drawerScrim != null) closeDrawer(instant = true)
                val needLoading = sid != activeSid || screen != "chat"
                if (needLoading) prepareOpenSession(sid, rowName)
                if (!send(attachRequest(sid)) && needLoading) {
                    cancelChatLoading()
                    android.widget.Toast.makeText(this@MainActivity, "连接已断开，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        // 父行左侧的展开箭头（有 fork 子行才显示）
        if (hasKids) {
            val chev = FrameLayout(this).apply {
                background = rippleCircle(Color.TRANSPARENT)
                isClickable = true; isFocusable = true
                setOnClickListener { onToggle?.invoke() }
                addView(icon(if (expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right, 14, color(R.color.muted)), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
            }
            row.addView(chev, lp(end = 2, width = 26, height = 26))
        }
        // M3 圆角方形图标 + 在线角标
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
        glyph.addView(icon(glyphRes, 19, glyphTint), FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
        if (live) {
            val dotColor = when { busy -> color(R.color.dot_running); isRemote -> color(R.color.accent_bright); else -> color(R.color.dot_success) }
            glyph.addView(View(this).apply { background = oval(dotColor, dp(2), color(R.color.panel)) }, FrameLayout.LayoutParams(dp(11), dp(11), Gravity.BOTTOM or Gravity.END))
        }
        val glyphBg = if (isRemote || busy) tintAlpha(color(R.color.accent), 34) else color(R.color.surface2)
        val glyphWrap = FrameLayout(this).apply {
            background = rounded(glyphBg, 14)
            addView(glyph, FrameLayout.LayoutParams(-1, -1))
        }
        row.addView(glyphWrap, lp(width = 40, height = 40))

        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val name = it.optString("name", "")
        val env = it.optString("env", "")
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (it.optBoolean("pinned")) nameRow.addView(icon(R.drawable.ic_pin, 11, color(R.color.accent_bright)), lp(end = 4, width = 11, height = 11))
        nameRow.addView(closeable(text(if (name.isNotEmpty()) name else "会话 " + sid.take(8), 14.5f, if (it.optBoolean("archived")) color(R.color.muted) else color(R.color.text))).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (env.isNotEmpty()) {
            nameRow.addView(text(env, 10.5f, color(R.color.accent_bright), medium = true).apply {
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = rounded(color(R.color.surface2), 6, dp(1), color(R.color.border_accent))
            }, lp(start = 6, width = -2))
        }
        if (it.optBoolean("waiting_perm", false) && !it.optBoolean("archived")) {
            nameRow.addView(text("待审批", 10.5f, color(R.color.warn), medium = true).apply {
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = rounded(color(R.color.warn_bg), 6, dp(1), color(R.color.warn))
            }, lp(start = 6, width = -2))
        }
        main.addView(nameRow, lp(width = -1))
        val subParts = ArrayList<String>()
        val eff = it.optString("effort", "")
        val proj = it.optString("project", "")
        subParts.add(if (proj.isNotEmpty()) proj else shortCwd(it.optString("cwd", "")))
        if (eff.isNotEmpty()) subParts.add(effortLabels[eff] ?: eff)
        if (!live && it.optLong("updated_at", 0) > 0) subParts.add(ago(it.optLong("updated_at", 0)))
        if (live) subParts.add(if (isRemote) (if (busy) "手机控制中 · 运行" else "手机控制中") else (if (busy) "运行中" else "空闲"))
        main.addView(closeable(text(subParts.joinToString(" · "), 12f, color(R.color.muted))).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, lp(top = 2, width = -1))
        row.addView(main, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })

        // 「⋯」操作菜单（重命名/置顶/归档/分组/Fork/删除）
        val item = it
        val dismissDrawer = drawerScrim != null
        val more = FrameLayout(this).apply {
            background = rippleCircle(Color.TRANSPARENT)
            isClickable = true; isFocusable = true
            setOnClickListener { showRowMenu(item) }
            addView(icon(R.drawable.ic_more, 16, color(R.color.extra_muted)), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }
        row.addView(more, lp(width = 32, height = 32))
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
        card.addView(text("新建对话", 17f, color(R.color.text), medium = true), lp(width = -1))
        card.addView(closeable(text("选择项目目录，启动一个由手机控制的新会话", 12f, color(R.color.muted))), lp(top = 4, width = -1))
        val edit = EditText(this).apply {
            hint = "工作目录，例如 E:\\project 或 /home/zzx/project"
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
        card.addView(edit, lp(top = 12, width = -1))

        // 项目列表（最近用过的目录，来自桌面端记录 + 历史 + 运行中 + 本机/ WSL 家目录）
        val projList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fillProjects() {
            projList.removeAllViews()
            val arr = projects ?: return
            if (arr.length() == 0) return
            projList.addView(closeable(text("最近的项目", 12f, color(R.color.muted), medium = true)), lp(start = 4, top = 12, bottom = 4))
            val shown = minOf(arr.length(), 12)
            for (i in 0 until shown) {
                val p = arr.getJSONObject(i)
                val cwd = p.optString("cwd")
                val name = p.optString("name", cwd)
                val env = p.optString("env", "")
                val count = p.optInt("count", 0)
                val live = p.optInt("live", 0)
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                    background = rippleBg(Color.TRANSPARENT, 10)
                    isClickable = true; isFocusable = true
                    setOnClickListener { edit.setText(cwd); edit.setSelection(edit.text.length) }
                }
                r.addView(icon(if (env.isNotEmpty()) R.drawable.ic_terminal else R.drawable.ic_folder, 16, color(R.color.muted)), lp(end = 10, width = 16, height = 16))
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val nr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                nr.addView(closeable(text(name, 14f, color(R.color.text), medium = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
                if (live > 0) nr.addView(closeable(text("● 运行", 10.5f, color(R.color.dot_success), medium = true)), lp(start = 6))
                if (env.isNotEmpty()) nr.addView(closeable(text(env, 10.5f, color(R.color.accent_bright), medium = true)), lp(start = 6))
                nr.addView(closeable(text("$count", 11f, color(R.color.extra_muted))), lp(start = 6))
                col.addView(nr, lp(width = -1))
                col.addView(closeable(text(shortCwd(cwd), 11.5f, color(R.color.muted), mono = true)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.START }, lp(top = 2, width = -1))
                r.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
                projList.addView(r, lp(width = -1))
            }
        }
        fillProjects()
        if (projects == null) {
            projList.addView(closeable(text("读取项目列表…", 12f, color(R.color.extra_muted))), lp(start = 4, top = 10))
            send(JSONObject().put("type", "list_projects"))
        }
        val pv = tidyScroll(ScrollView(this).apply { isFillViewport = false })
        pv.addView(projList, ViewGroup.LayoutParams(-1, -2))
        card.addView(pv, LinearLayout.LayoutParams(-1, dp(216)).apply { topMargin = dp(4) })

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
                showChatLoading("新建对话")
                if (!send(JSONObject().put("type", "new_session").put("cwd", cwd).put("effort", defaultEffort).put("model", defaultModel))) {
                    cancelChatLoading()
                    android.widget.Toast.makeText(this@MainActivity, "连接已断开，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        actions.addView(cancel, lp(height = 38, width = -2))
        actions.addView(ok, lp(start = 8, height = 38, width = -2))
        card.addView(actions, lp(top = 12, width = -1))

        val cardW = minOf(screenW - dp(32), dp(440))
        scrim.addView(card, FrameLayout.LayoutParams(cardW, -2, Gravity.CENTER))
        rootHost.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay = scrim
        popIn(card)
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
        // 从设置里切主题会整套重建视图：聊天页是新建的空视图，先用本地缓存铺回来，再带 resume_fp 续接
        if (settingsReturnScreen == "chat" && activeSid.isNotEmpty() && authed) openSessionFromCache(activeSid, sessionName)
    }

    private fun settingsCard(title: String, build: (LinearLayout) -> Unit): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(closeable(text(title, 12.5f, color(R.color.accent_bright), medium = true)), lp(start = 12, bottom = 8))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.panel), 22, dp(1), color(R.color.border))
            elevation = dpf(1f)
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        build(card)
        col.addView(card, lp(width = -1))
        return col
    }

    private fun divider(): View = View(this).apply { setBackgroundColor(color(R.color.border)) }

    /** Material 3 标准开关尺寸：52×32 胶囊轨道，滑块打开放大为 24dp、关闭缩小为 16dp（弹性缩放）。 */
    private val SW_W = 52
    private val SW_H = 32
    private val SW_THUMB = 24
    private val SW_PAD = 4

    /** Material 3 开关（只画外观，不带点击）：开=强调色实心轨+大圆滑块，关=描边浅轨+小圆滑块。 */
    private fun switchView(checked: Boolean): FrameLayout {
        val thumb = View(this@MainActivity).apply {
            background = oval(thumbColor(checked))
            elevation = dpf(2f)
            if (checked) {
                translationX = dpf((SW_W - SW_THUMB - SW_PAD * 2).toFloat())
                scaleX = 1f; scaleY = 1f
            } else {
                scaleX = 0.67f; scaleY = 0.67f
            }
        }
        val sw = FrameLayout(this).apply {
            background = RippleDrawable(ColorStateList.valueOf(hiLight()), switchTrack(checked), null)
            clipToOutline = false
            addView(thumb, FrameLayout.LayoutParams(dp(SW_THUMB), dp(SW_THUMB), Gravity.CENTER_VERTICAL).apply { leftMargin = dp(SW_PAD) })
        }
        return sw
    }

    private fun switchTrack(on: Boolean): GradientDrawable =
        if (on) rounded(color(R.color.accent), SW_H / 2)
        else rounded(color(R.color.surface2), SW_H / 2, dp(2), color(R.color.border_accent))

    /** Material 3 开关动效：滑块弹性位移 + 尺寸缩放 + 轨道换色。 */
    private fun animateSwitch(sw: FrameLayout, toOn: Boolean, done: () -> Unit) {
        val thumb = sw.getChildAt(0)
        val targetX = if (toOn) dpf((SW_W - SW_THUMB - SW_PAD * 2).toFloat()) else 0f
        val targetScale = if (toOn) 1f else 0.67f
        sw.background = switchTrack(toOn)
        thumb.background = oval(thumbColor(toOn))
        thumb.animate().translationX(targetX).scaleX(targetScale).scaleY(targetScale).setDuration(220).setInterpolator(m3Spring).withEndAction { done() }.start()
    }

    private fun thumbColor(on: Boolean): Int = if (on) onAccent() else color(R.color.muted)

    private fun toggleRow(label: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = rippleBg(Color.TRANSPARENT, 14)
            isClickable = true; isFocusable = true
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(closeable(text(label, 15f, color(R.color.text), medium = true)))
        if (hint.isNotEmpty()) col.addView(closeable(text(hint, 12f, color(R.color.muted))), lp(top = 3))
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) })
        val sw = switchView(checked)
        var busy = false
        val toggle = {
            if (!busy) {
                busy = true
                animateSwitch(sw, !checked) { busy = false; onChange(!checked) }
            }
        }
        row.addView(sw, lp(width = SW_W, height = SW_H))
        row.setOnClickListener { toggle() }
        return row
    }

    /** Material 3 胶囊分段选择器：一组互斥选项（如 完整 / 折叠 / 隐藏）。 */
    private fun segmented(label: String, hint: String, options: List<Pair<String, String>>, current: String, onSelect: (String) -> Unit): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(14), dp(12), dp(14)) }
        col.addView(closeable(text(label, 15f, color(R.color.text), medium = true)))
        if (hint.isNotEmpty()) col.addView(closeable(text(hint, 12f, color(R.color.muted))), lp(top = 3))
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(color(R.color.surface2), 999, dp(1), color(R.color.border))
        }
        for ((value, textLabel) in options) {
            val active = value == current
            val b = text(textLabel, 13f, if (active) color(R.color.accent_bright) else color(R.color.muted), medium = active).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = if (active) rounded(tintAlpha(color(R.color.accent), 38), 999) else rippleBg(Color.TRANSPARENT, 999)
                isClickable = true; isFocusable = true
                setOnClickListener { onSelect(value) }
            }
            seg.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (value != options.first().first) leftMargin = dp(4) })
        }
        col.addView(seg, lp(top = 12, width = -1))
        return col
    }

    /** 主题选择磁贴：两列网格，M3 圆角与高亮选中边框。 */
    private fun themeTile(t: ThemePalette): LinearLayout {
        val selected = t.id == palette.id
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = if (selected) rounded(tintAlpha(color(R.color.accent), 28), 16, dp(2), color(R.color.accent)) else rippleBg(Color.TRANSPARENT, 16, dp(1), color(R.color.border))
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
            card.addView(toggleRow("工具调用默认展开", "关闭时：连续的工具调用合并收成一行，点一下展开整组；组内每个工具再点看输入/输出", toolDefaultExpanded) { v ->
                toolDefaultExpanded = v
                sp.edit().putBoolean(Prefs.TOOL_EXPANDED, v).apply()
                renderSettings()
            }, lp(width = -1))
            card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
            card.addView(toggleRow("显示工具结果摘要", "展开工具调用时显示输出内容", showToolResult) { v ->
                showToolResult = v
                sp.edit().putBoolean(Prefs.SHOW_TOOL_RESULT, v).apply()
                renderSettings()
            }, lp(width = -1))
            card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
            card.addView(toggleRow("显示每轮用时与 token", "回复结束时显示本轮用时与 token 消耗", showMeta) { v ->
                showMeta = v
                sp.edit().putBoolean(Prefs.SHOW_META, v).apply()
                renderSettings()
            }, lp(width = -1))
            card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
            card.addView(toggleRow("显示「续接副本」条", "只读镜像 / 真同步时在输入框上方显示续接副本按钮（默认关闭）", showForkButton) { v ->
                showForkButton = v
                sp.edit().putBoolean(Prefs.SHOW_FORK_BUTTON, v).apply()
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
            card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
            card.addView(toggleRow("启动时自动连接上次主机", "关闭后每次打开软件可先选择已保存的主机", autoConnect) { v ->
                autoConnect = v
                sp.edit().putBoolean(Prefs.AUTO_CONNECT, v).apply()
                renderSettings()
            }, lp(width = -1))
            if (authed) {
                card.addView(divider(), lp(top = 2, bottom = 2, width = -1, height = 1))
                val backRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    background = rippleBg(Color.TRANSPARENT, 8)
                    isClickable = true; isFocusable = true
                    setOnClickListener { disconnectToLogin() }
                }
                backRow.addView(icon(R.drawable.ic_power, 16, color(R.color.err)), lp(end = 10, width = 16, height = 16))
                backRow.addView(closeable(text("断开连接并返回主机选择页", 14f, color(R.color.err), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(backRow, lp(width = -1))
            }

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
            ab.addView(closeable(text("Claude 远程 v0.6.5", 15f, color(R.color.text), medium = true)))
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
        if (screen != "login") showScreen("login")
        startConnect()
    }

    private fun disconnectToLogin() {
        wantConnected = false
        reconnectRunnable?.let { main.removeCallbacks(it) }
        reconnectRunnable = null
        ws?.close(1000, "switch_host")
        ws = null
        authed = false
        connectBtn.isEnabled = true
        connectBtn.text = "连接到主机"
        loginErr.text = ""
        showScreen("login")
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
    private fun applyComposerState(readonly: Boolean, live: Boolean, writable: Boolean, canInterrupt: Boolean, canSetMode: Boolean, waiting: Boolean = false) {
        readonlyMode = readonly
        liveMode = live
        waitingMode = waiting
        writableMode = writable
        canInterruptMode = canInterrupt
        canSetModeMode = canSetMode
        input.isEnabled = writable
        sendBtn.isEnabled = writable
        sendBtn.background = rippleCircle(if (writable) color(R.color.accent) else color(R.color.surface2))
        sendIcon.setColorFilter(if (writable) onAccent() else color(R.color.extra_muted))
        refreshInputHint()
        modeBtn.visibility = if (canSetMode) View.VISIBLE else View.GONE
        // 「续接副本」条默认隐藏（没什么用）；只有设置里打开开关才显示（需求 7）
        roBar.visibility = if ((readonly || live || waiting) && showForkButton) View.VISIBLE else View.GONE
        if (waiting) {
            roBarText.text = "等待桌面端继续 · 桌面端发下一条消息后自动同步"
            roBarBtn.text = "Fork 副本（从这里继续）"
        } else if (readonly) {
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
        // 新建会话时服务端会先发 starting（等待首条消息前 CLI 不会发 init），此时并未生成回复，不应显示停止按钮
        val showStop = state == "busy" && canInterruptMode
        intBtn.animate().cancel()
        if (showStop) {
            if (intBtn.visibility != View.VISIBLE) {
                intBtn.visibility = View.VISIBLE
                intBtn.alpha = 0f
                intBtn.scaleX = 0.6f; intBtn.scaleY = 0.6f
                intBtn.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(m3Spring).start()
            }
        } else if (intBtn.visibility == View.VISIBLE) {
            intBtn.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(150).setInterpolator(m3EmphasizedAccel).withEndAction {
                if (lastStatus != "busy" || !canInterruptMode) {
                    intBtn.visibility = View.GONE
                    intBtn.alpha = 1f; intBtn.scaleX = 1f; intBtn.scaleY = 1f
                }
            }.start()
        } else {
            intBtn.visibility = View.GONE
        }
    }

    /** 在消息顶部维护「加载更早的对话」按钮（支持新版服务端分页和旧版服务端本地分批）。 */
    private fun updateLoadMoreBanner() {
        historyLoadMoreRow?.let { old -> (old.parent as? ViewGroup)?.removeView(old) }
        historyLoadMoreRow = null
        val localCount = localOlderHistory.size
        val canLoadLocal = localCount > 0
        val canLoadRemote = !canLoadLocal && historyHasMore && !historyLocalTruncated && historyBeforeSeq > 0L
        if (!canLoadLocal && !canLoadRemote) {
            if (historyLocalTruncated) {
                val hint = text("已显示最近 $MAX_LOCAL_HISTORY_EVENTS 条记录（更新/重启服务端后支持完整分页）", 12f, color(R.color.extra_muted)).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                msgBox.addView(hint, 0, lp(top = 4, bottom = 6, width = -1))
                historyLoadMoreRow = hint
            }
            return
        }
        val totalLeft = localCount + (if (historyHasMore) historyRemaining else 0)
        val label = when {
            historyLoading -> "正在加载更早的对话…"
            totalLeft > 0 -> "加载更早的对话（还有 $totalLeft 条）"
            else -> "加载更早的对话"
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(10))
        }
        val btn = text(label, 12.5f, color(R.color.accent_bright), medium = true).apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = rippleBg(color(R.color.surface2), 999, dp(1), color(R.color.border))
            isClickable = !historyLoading
            isFocusable = !historyLoading
            alpha = if (historyLoading) 0.6f else 1f
            setOnClickListener {
                if (historyLoading) return@setOnClickListener
                if (localOlderHistory.isNotEmpty()) {
                    var split = maxOf(0, localOlderHistory.size - INITIAL_RENDER_EVENTS)
                    var back = 0
                    while (split > 0 && back < 30 && localOlderHistory[split].optString("type") == "tool_result") {
                        split--
                        back++
                    }
                    val chunk = ArrayList<JSONObject>(localOlderHistory.subList(split, localOlderHistory.size))
                    localOlderHistory.subList(split, localOlderHistory.size).clear()
                    prependHistoryItems(chunk)
                    updateLoadMoreBanner()
                } else if (historyHasMore && historyBeforeSeq > 0L) {
                    historyLoading = true
                    updateLoadMoreBanner()
                    val req = JSONObject().put("type", "load_history").put("before_seq", historyBeforeSeq).put("limit", INITIAL_RENDER_EVENTS)
                    // 用缓存最早一条的内容指纹定位页边界：本地 seq 可能是旧一次转录的编号（服务端重启/重建后重排）
                    if (cacheLoadedSid == activeSid && cacheEvents.isNotEmpty()) {
                        val f = cacheEvents.first().optString("fp", "")
                        if (f.isNotEmpty() && f != "null") req.put("before_fp", f)
                    }
                    send(req)
                }
            }
        }
        wrap.addView(btn, lp(width = -2))
        msgBox.addView(wrap, 0, lp(width = -1))
        historyLoadMoreRow = wrap
    }

    /** 把更早一页历史插入消息区顶部，同时保持当前可见位置不跳动。 */
    private fun prependHistoryItems(items: List<JSONObject>) {
        if (items.isEmpty()) return
        val savedBubble = textBubble
        val savedRaw = textRaw.toString()
        val savedThink = thinkText
        val savedThinkRow = thinkRow
        val savedGroup = toolGroup
        val savedLastTool = lastToolId

        textBubble = null
        textRaw.setLength(0)
        thinkText = null
        thinkRow = null
        toolGroup = null
        lastToolId = ""

        val chunkBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        msgTargetBox = chunkBox
        bulkReplay = true
        try {
            for (it in items) renderHistoryItem(it)
            clearStreaming()
            endToolGroup()
        } finally {
            bulkReplay = false
            msgTargetBox = null
            textBubble = savedBubble
            textRaw.setLength(0)
            textRaw.append(savedRaw)
            thinkText = savedThink
            thinkRow = savedThinkRow
            toolGroup = savedGroup
            lastToolId = savedLastTool
        }
        if (chunkBox.childCount == 0) return

        val oldH = msgBox.height
        val oldY = msgScroll.scrollY
        val insertIdx = if (historyLoadMoreRow != null && historyLoadMoreRow?.parent === msgBox) 1 else 0
        msgBox.addView(chunkBox, insertIdx, lp(width = -1))
        msgBox.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                msgBox.viewTreeObserver.removeOnGlobalLayoutListener(this)
                val delta = msgBox.height - oldH
                if (delta > 0) msgScroll.scrollTo(0, oldY + delta)
            }
        })
    }

    // ---------------- 本地历史缓存：每个会话的已同步事件 + 内容指纹，持久化到 filesDir/chatcache/<sid>.json ----------------
    private fun cacheDir(): java.io.File = java.io.File(filesDir, "chatcache").apply { if (!exists()) mkdirs() }
    private fun cacheFile(sid: String): java.io.File? {
        if (sid.isEmpty() || sid.contains('/') || sid.contains('\\') || sid.contains("..")) return null
        return java.io.File(cacheDir(), sid + ".json")
    }
    /** 把当前会话已同步的历史事件与指纹写盘（节流：1 秒内多次写入只落一次）。 */
    private fun scheduleCacheSave() {
        cacheDirty = true
        if (cacheSaveRunnable != null) return
        val r = Runnable {
            cacheSaveRunnable = null
            saveCacheNow()
        }
        cacheSaveRunnable = r
        main.postDelayed(r, 1200)
    }
    private fun saveCacheNow() {
        if (!cacheDirty) return
        cacheDirty = false
        val sid = cacheLoadedSid
        val f = cacheFile(sid) ?: return
        if (cacheEvents.isEmpty()) return
        // 在主线程做轻量快照，磁盘序列化与写盘放到后台 ioExec，避免主线程卡顿/ANR
        val snapEvents = ArrayList(cacheEvents)
        val snapFp = cacheFp
        val snapSeq = cacheSeq
        val snapHasMore = cacheHasMore
        val snapBeforeSeq = cacheBeforeSeq
        val snapRemaining = cacheRemaining
        try {
            ioExec.execute {
                try {
                    val arr = JSONArray()
                    for (e in snapEvents) arr.put(e)
                    val out = JSONObject().put("v", 2).put("sid", sid).put("fp", snapFp).put("seq", snapSeq)
                        .put("has_more", snapHasMore).put("before_seq", snapBeforeSeq).put("remaining", snapRemaining)
                        .put("events", arr)
                    val tmp = java.io.File(f.parentFile, f.name + ".tmp")
                    tmp.writeText(out.toString())
                    if (!tmp.renameTo(f)) {
                        f.delete()
                        tmp.renameTo(f)
                    }
                    val meta = java.io.File(f.parentFile, sid + ".meta")
                    val metaTmp = java.io.File(f.parentFile, sid + ".meta.tmp")
                    metaTmp.writeText(JSONObject().put("fp", snapFp).put("seq", snapSeq).toString())
                    if (!metaTmp.renameTo(meta)) { meta.delete(); metaTmp.renameTo(meta) }
                    // 控制缓存目录总会话数，淘汰最久未用的旧会话缓存（保留最近 30 个）
                    val dir = f.parentFile
                    val jsonFiles = dir?.listFiles { x -> x.isFile && x.name.endsWith(".json") }
                    if (jsonFiles != null && jsonFiles.size > 30) {
                        jsonFiles.sortByDescending { it.lastModified() }
                        for (old in jsonFiles.drop(30)) {
                            old.delete()
                            java.io.File(dir, old.name.removeSuffix(".json") + ".meta").delete()
                        }
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }
    /** 读某会话缓存的小元数据（只需 fp 便于续传）；没有返回 null。 */
    private fun loadCacheMeta(sid: String): JSONObject? {
        val f = cacheFile(sid) ?: return null
        val meta = java.io.File(f.parentFile, sid + ".meta")
        if (!meta.exists()) return null
        return try { JSONObject(meta.readText()) } catch (_: Throwable) { null }
    }
    /** 打开某会话的 attach_session 请求：界面上已经用本地缓存铺好了该会话时才带 resume_fp，
     *  让服务端只补增量 / 确认没变；否则要求整页下发，避免空白聊天页。 */
    private fun attachRequest(sid: String): JSONObject {
        val req = JSONObject().put("type", "attach_session").put("session_id", sid)
        if (cacheLoadedSid == sid && cacheFp.isNotEmpty() && ::msgBox.isInitialized && msgBox.childCount > 0) {
            req.put("resume_sid", sid).put("resume_fp", cacheFp)
        }
        return req
    }
    /** 给「非列表点击」的 attach（通知跳转/旋转重建/关设置/断线重连）用：先按缓存铺屏，再带 resume_fp 发请求。 */
    private fun openSessionFromCache(sid: String, title: String = ""): Boolean {
        if (sid.isEmpty()) return false
        prepareOpenSession(sid, title.ifEmpty { "会话 " + sid.take(8) })
        return send(attachRequest(sid))
    }
    /** 打开会话前准备聊天页：先用本地缓存直接铺出来（若有），没有才挂加载遮罩。 */
    private fun prepareOpenSession(sid: String, title: String) {
        showScreen("chat")
        if (::titleText.isInitialized) titleText.text = title.ifEmpty { "加载中…" }
        if (::meta.isInitialized) meta.text = "正在加载对话…"
        clearMessages()
        hidePlan()
        resetBgTasks()
        val shown = renderCacheFor(sid)
        val lv = chatLoadingView ?: return
        lv.animate().cancel()
        if (shown) { lv.visibility = View.GONE; lv.alpha = 1f; return }
        lv.alpha = 0f
        lv.visibility = View.VISIBLE
        lv.animate().alpha(1f).setDuration(160).setInterpolator(m3Standard).start()
    }
    /** 读本地缓存（同步返回）；没有/损坏返回 null。 */
    private fun loadCache(sid: String): JSONObject? {
        val f = cacheFile(sid) ?: return null
        if (!f.exists() || f.length() <= 0) return null
        return try { JSONObject(f.readText()) } catch (_: Throwable) { null }
    }
    /** 切换到某会话时，用本地缓存先铺出界面（若存在），返回是否已用缓存渲染。 */
    private fun renderCacheFor(sid: String): Boolean {
        val c = loadCache(sid) ?: return false
        // v1 旧缓存没记 delta 的 start_seq，流式分片无法正确合并 → 丢弃，按整页 history 重建并在写盘时升级为 v2
        if (c.optInt("v", 1) < 2) return false
        val arr = c.optJSONArray("events") ?: return false
        if (arr.length() == 0) return false
        val all = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val t = it.optString("type")
            if (t == "permission_request" || t == "permission_resolved" || t == "status" || t == "hello" || t == "history") continue
            all.add(it)
        }
        if (all.isEmpty()) return false
        cacheLoadedSid = sid
        cacheFp = c.optString("fp", "")
        cacheSeq = c.optLong("seq", 0L)
        cacheHasMore = c.optBoolean("has_more", false)
        cacheBeforeSeq = c.optLong("before_seq", 0L)
        cacheRemaining = c.optInt("remaining", 0)
        cacheEvents.clear()
        for (e in all) if (keepHistoryEvent(e)) cacheEvents.add(e)
        lastEventSeq = all.maxOfOrNull { it.optLong("seq", 0L) } ?: cacheSeq
        localOlderHistory.clear()
        historyLoading = false
        historyHasMore = cacheHasMore; historyBeforeSeq = cacheBeforeSeq; historyRemaining = cacheRemaining
        var start = maxOf(0, all.size - INITIAL_RENDER_EVENTS)
        var back = 0
        while (start > 0 && back < 30 && all[start].optString("type") == "tool_result") { start--; back++ }
        if (start > 0) for (i in 0 until start) localOlderHistory.add(all[i])
        bulkReplay = true
        try {
            for (i in start until all.size) renderHistoryItem(all[i])
            clearStreaming()
            endToolGroup()
        } finally { bulkReplay = false }
        updateLoadMoreBanner()
        if (all.size > start) scrollBottom(force = true)
        return true
    }
    /** 缓存保存的事件类别：与历史回放一致；瞬时说明（notice）不进缓存——它们不进内容指纹，缺失也不影响续传。 */
    private fun keepHistoryEvent(ev: JSONObject): Boolean {
        return when (ev.optString("type")) {
            "user", "delta", "tool_use", "tool_result", "turn_end", "session" -> true
            else -> false
        }
    }
    /** 内容指纹命中后把本地缓存的 seq 轴重挂到服务端当前转录的编号：缓存最后一条事件现在的 seq = anchorSeq。
     *  服务端重启/重建转录后 seq 会重新编号；不重挂的话 history_delta 的新 seq 会与旧缓存 seq 混在一起插错位置。 */
    private fun rebaseCacheSeqs(anchorSeq: Long) {
        if (anchorSeq <= 0L || cacheEvents.isEmpty()) return
        val offset = anchorSeq - cacheSeq
        if (offset == 0L) return
        // cacheEvents 与 localOlderHistory 可能持有同一批 JSONObject 引用：按对象身份去重，避免同一条被加两次
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<JSONObject, Boolean>())
        for (e in cacheEvents) {
            if (!seen.add(e)) continue
            val s = e.optLong("seq", 0L)
            if (s > 0) e.put("seq", s + offset)
            if (e.has("start_seq") && !e.isNull("start_seq")) e.put("start_seq", e.optLong("start_seq", 0L) + offset)
        }
        for (e in localOlderHistory) {
            if (!seen.add(e)) continue
            val s = e.optLong("seq", 0L)
            if (s > 0) e.put("seq", s + offset)
            if (e.has("start_seq") && !e.isNull("start_seq")) e.put("start_seq", e.optLong("start_seq", 0L) + offset)
        }
        cacheSeq = anchorSeq
        if (cacheHasMore) cacheBeforeSeq = cacheEvents.first().optLong("seq", 0L)
        if (anchorSeq > lastEventSeq) lastEventSeq = anchorSeq
        cacheDirty = true
        scheduleCacheSave()
    }
    private fun trimCacheHead() {
        if (cacheEvents.size <= CACHE_MAX_EVENTS) return
        val drop = cacheEvents.size - CACHE_MAX_EVENTS
        repeat(drop) { cacheEvents.removeAt(0) }
        cacheHasMore = true
        cacheBeforeSeq = cacheEvents.first().optLong("seq", 0L)
        cacheRemaining += drop
    }
    /** 合并一批事件到 cacheEvents：chunk=true 的流式分片按 start_seq 追加到同一段正文，
     *  不带 chunk 的 delta 是累积全文（回放/转录合并后的事件），同 start_seq 直接替换。其余按 seq 有序覆盖/追加。 */
    private fun cacheAppendEvents(events: List<JSONObject>) {
        for (e in events) {
            if (!keepHistoryEvent(e)) continue
            val seq = e.optLong("seq", 0L)
            if (seq <= 0) continue
            val last = cacheEvents.lastOrNull()
            if (e.optString("type") == "delta" && last != null && last.optString("type") == "delta") {
                val lastStart = last.optLong("start_seq", last.optLong("seq", 0L))
                val curStart = e.optLong("start_seq", seq)
                if (last.optString("kind") == e.optString("kind") && lastStart == curStart) {
                    if (e.optBoolean("chunk", false)) last.put("text", last.optString("text") + e.optString("text"))
                    else last.put("text", e.optString("text"))
                    last.put("seq", seq)
                    last.put("start_seq", lastStart)
                    if (e.has("fp") && !e.isNull("fp")) last.put("fp", e.optString("fp"))
                    if (seq > cacheSeq) cacheSeq = seq
                    continue
                }
            }
            if (cacheEvents.isNotEmpty() && seq <= cacheSeq) {
                val idx = cacheEvents.indexOfFirst { it.optLong("seq", 0L) >= seq }
                if (idx >= 0) cacheEvents[idx] = e else cacheEvents.add(e)
            } else {
                cacheEvents.add(e)
                if (seq > cacheSeq) cacheSeq = seq
            }
        }
        trimCacheHead()
        cacheDirty = true
        scheduleCacheSave()
    }
    /** history_more 出来的更早一页：按 seq 升序插到缓存开头。 */
    private fun cachePrependEvents(events: List<JSONObject>) {
        val add = ArrayList<JSONObject>()
        for (e in events) if (keepHistoryEvent(e)) add.add(e)
        if (add.isEmpty()) return
        val firstSeq = cacheEvents.firstOrNull()?.optLong("seq", 0L) ?: Long.MAX_VALUE
        val before = add.filter { it.optLong("seq", 0L) < firstSeq }
        if (before.isEmpty()) return
        java.util.Collections.sort(before) { a, b -> a.optLong("seq", 0L).compareTo(b.optLong("seq", 0L)) }
        cacheEvents.addAll(0, before)
        trimCacheHead()
        cacheDirty = true
    }
    /** 实时事件也同步进本地缓存：下次打开同一会话可直接铺出最新画面，并保持尾部指纹最新。
     *  历史回放/缓存重绘期间（bulkReplay）不走这里，避免把旧事件的 fp 覆盖成尾部指纹。 */
    private fun cacheLiveEvent(ev: JSONObject) {
        if (bulkReplay) return
        if (activeSid.isEmpty() || activeSid != cacheLoadedSid) return
        if (ev.has("fp") && !ev.isNull("fp")) ev.optString("fp", "").let { if (it.isNotEmpty()) cacheFp = it }
        if (!keepHistoryEvent(ev)) return
        cacheAppendEvents(listOf(ev))
    }
    /** 切会话/全量重载前把脏缓存立即落盘并清空内存状态（clearMessages 调用）。 */
    private fun flushAndResetCache() {
        cacheSaveRunnable?.let { main.removeCallbacks(it) }
        cacheSaveRunnable = null
        if (cacheDirty && cacheLoadedSid.isNotEmpty()) saveCacheNow()
        cacheDirty = false
        cacheLoadedSid = ""
        cacheFp = ""
        cacheEvents.clear()
        cacheSeq = 0L
        cacheHasMore = false
        cacheBeforeSeq = 0L
        cacheRemaining = 0
    }

    private fun clearMessages() {
        flushAndResetCache()
        clearTransientViewMaps()
        msgBox.removeAllViews()
        toolViews.clear()
        lastToolId = ""
        toolGroup = null
        permCards.clear()
        permActions.clear()
        historyHasMore = false
        historyBeforeSeq = 0L
        historyRemaining = 0
        historyLoading = false
        historyLoadMoreRow = null
        localOlderHistory.clear()
        historyLocalTruncated = false
        hasUnreadBelow = false
        scrollDownBtn?.visibility = View.GONE
        clearStreaming()
        // 新会话/切换前先收起活动状态行；随后的 attached 会带上服务端当前的活动状态
        activityOn = false
        main.removeCallbacks(activityTick)
        stopActivityAnim()
        activityRow?.visibility = View.GONE
    }

    private fun stopDotAnim() {
        try { dotAnim?.cancel() } catch (_: Exception) {}
        dotAnim = null
        if (::dot.isInitialized) { dot.alpha = 1f; dot.scaleX = 1f; dot.scaleY = 1f }
    }

    private fun updateStatusDot(state: String) {
        val c = when (state) {
            "ready" -> color(R.color.dot_success)
            "busy", "starting" -> color(R.color.dot_running)
            else -> color(R.color.extra_muted)
        }
        dot.background = oval(c)
        if (state == "busy") {
            if (dotAnim == null) {
                val aAlpha = android.animation.ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.42f).apply {
                    duration = 850L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
                }
                val aSx = android.animation.ObjectAnimator.ofFloat(dot, "scaleX", 1f, 1.25f).apply {
                    duration = 850L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
                }
                val aSy = android.animation.ObjectAnimator.ofFloat(dot, "scaleY", 1f, 1.25f).apply {
                    duration = 850L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
                }
                dotAnim = android.animation.AnimatorSet().apply {
                    playTogether(aAlpha, aSx, aSy)
                    interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            stopDotAnim()
        }
    }

    private fun refreshInputHint() {
        input.hint = when {
            waitingMode -> "等待桌面端继续…（桌面端发出下一条消息后自动同步）"
            readonlyMode -> "只读镜像：点右上「⋯」→ Fork 副本后在手机输入"
            liveMode && serverMode == "bypassPermissions" -> "桌面端为绕过权限模式：跨会话消息会被扣留，请先切模式或 Fork 副本"
            liveMode -> "输入消息…（真同步到桌面端原会话）"
            else -> "输入消息…"
        }
    }

    private fun updateModeLabel(mode: String) {
        val i = modes.indexOf(mode)
        modeLabel.text = if (i >= 0) modeLabels[i] else mode
        refreshInputHint()
    }

    private fun isAtMsgBottom(): Boolean {
        val child = msgScroll.getChildAt(0) ?: return true
        if (msgScroll.height <= 0) return true // 还没完成布局（页面不可见）：按在底部处理
        val target = maxOf(0, child.height - msgScroll.height)
        return (target - msgScroll.scrollY) <= dp(48)
    }

    private fun updateScrollDownBtn() {
        val btn = scrollDownBtn ?: return
        val lbl = scrollDownLabel
        val ic = scrollDownIcon
        val atBottom = isAtMsgBottom()
        if (atBottom) {
            hasUnreadBelow = false
            if (btn.visibility != View.GONE) btn.visibility = View.GONE
            return
        }
        if (hasUnreadBelow) {
            btn.background = rippleBg(color(R.color.accent), 999)
            ic?.setColorFilter(onAccent())
            lbl?.setTextColor(onAccent())
            lbl?.visibility = View.VISIBLE
        } else {
            btn.background = rippleBg(color(R.color.panel), 999, dp(1), color(R.color.border_accent))
            ic?.setColorFilter(color(R.color.text))
            lbl?.visibility = View.GONE
        }
        if (btn.visibility != View.VISIBLE) btn.visibility = View.VISIBLE
    }

    private fun scrollBottom(force: Boolean = false) {
        if (bulkReplay) return
        // 新消息布局前先判断：用户若本来就在底部，就继续自动跟随滚到底；不在底部则不抢滚动，只亮起「新消息 ↓」按钮
        val wasAtBottom = force || isAtMsgBottom()
        hasUnreadBelow = false
        msgScroll.post {
            val child = msgScroll.getChildAt(0) ?: return@post
            if (!wasAtBottom) {
                if (!isAtMsgBottom()) {
                    hasUnreadBelow = true
                    updateScrollDownBtn()
                }
                return@post
            }
            val target = maxOf(0, child.height - msgScroll.height)
            val dist = kotlin.math.abs(target - msgScroll.scrollY)
            if (dist > 0) {
                if (dist < dp(600)) msgScroll.smoothScrollTo(0, target) else msgScroll.scrollTo(0, target)
            }
            scrollDownBtn?.visibility = View.GONE
        }
    }

    // ---------------------------------------------------------------- 活动状态行
    private fun fmtElapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s < 60) "${s}s" else "${s / 60}m ${s % 60}s"
    }

    private fun stopActivityAnim() {
        for (a in activityAnims) { try { a.cancel() } catch (_: Exception) {} }
        activityAnims = emptyList()
    }

    private fun startActivityAnim() {
        if (activityAnims.isNotEmpty()) return
        val anims = ArrayList<android.animation.Animator>()
        val bounceDy = -dpf(4.5f)
        for ((i, dv) in activityDots.withIndex()) {
            dv.alpha = 0.35f
            dv.translationY = 0f
            val aAlpha = android.animation.ObjectAnimator.ofFloat(dv, "alpha", 0.35f, 1f).apply {
                duration = 460L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
            }
            val aDy = android.animation.ObjectAnimator.ofFloat(dv, "translationY", 0f, bounceDy).apply {
                duration = 460L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
            }
            val aSx = android.animation.ObjectAnimator.ofFloat(dv, "scaleX", 0.85f, 1.2f).apply {
                duration = 460L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
            }
            val aSy = android.animation.ObjectAnimator.ofFloat(dv, "scaleY", 0.85f, 1.2f).apply {
                duration = 460L; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE
            }
            val set = android.animation.AnimatorSet().apply {
                playTogether(aAlpha, aDy, aSx, aSy)
                startDelay = i * 150L
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                start()
            }
            anims.add(set)
        }
        activityAnims = anims
    }

    private fun handleActivity(ev: JSONObject) {
        val active = ev.optBoolean("active", false)
        val row = activityRow ?: return
        if (!active) {
            activityOn = false
            main.removeCallbacks(activityTick)
            stopActivityAnim()
            if (row.visibility == View.VISIBLE) {
                row.animate().cancel()
                row.animate().alpha(0f).translationY(dpf(6f)).setDuration(160).setInterpolator(m3EmphasizedAccel).withEndAction {
                    if (!activityOn) { row.visibility = View.GONE; row.alpha = 1f; row.translationY = 0f }
                }.start()
            } else {
                row.visibility = View.GONE
            }
            return
        }
        val kind = ev.optString("kind", "thinking")
        val label = ev.optString("label", "Thinking")
        activityLabel?.text = label
        val base = ev.optLong("elapsed_ms", 0L)
        activityBaseMs = base
        activityAt = android.os.SystemClock.uptimeMillis()
        activityElapsed?.text = fmtElapsed(base)
        if (row.visibility != View.VISIBLE) {
            row.animate().cancel()
            row.visibility = View.VISIBLE
            fadeIn(row, 6f)
        }
        if (!activityOn) {
            activityOn = true
            main.removeCallbacks(activityTick)
            main.postDelayed(activityTick, 1000L)
            startActivityAnim()
        }
        // 颜色：思考/正文用 muted，工具执行用 warn（橙色脉冲点）
        activityLabel?.setTextColor(if (kind == "tool") color(R.color.text) else color(R.color.muted))
    }

    // ---------------------------------------------------------------- 计划表（桌面端 pinned task list）
    private fun hidePlan() {
        try { planPulse?.cancel() } catch (_: Exception) {}
        planPulse = null
        val card = planCard ?: return
        card.animate().cancel()
        card.visibility = View.GONE
        card.alpha = 1f
        card.translationY = 0f
    }

    private fun applyPlan(ev: JSONObject?) {
        val card = planCard ?: return
        val arr = if (ev != null && ev.optBoolean("active", false)) ev.optJSONArray("steps") else null
        if (arr == null || arr.length() == 0) { hidePlan(); return }
        val steps = ArrayList<Pair<String, String>>() // content to status
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val content = s.optString("content", "")
            if (content.isEmpty()) continue
            val st = s.optString("status", "pending").let { if (it == "completed" || it == "in_progress") it else "pending" }
            steps.add(content to st)
        }
        if (steps.isEmpty()) { hidePlan(); return }
        val done = steps.count { it.second == "completed" }
        val allDone = done == steps.size
        planTitle?.text = ev?.optString("intro", "")?.ifEmpty { "计划" } ?: "计划"
        planCount?.text = "$done/${steps.size}"
        planCount?.setTextColor(if (allDone) color(R.color.ok) else color(R.color.muted))
        planCount?.background = rounded(if (allDone) tintAlpha(color(R.color.ok), 40) else color(R.color.surface2), 999)
        try { planPulse?.cancel() } catch (_: Exception) {}
        planPulse = null
        val box = planStepsBox ?: return
        box.removeAllViews()
        for ((idx, s) in steps.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            val mark = FrameLayout(this)
            when (s.second) {
                "completed" -> mark.addView(icon(R.drawable.ic_check, 13, color(R.color.ok)), FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER))
                "in_progress" -> {
                    val dot = View(this).apply { background = oval(color(R.color.accent_bright)) }
                    mark.addView(dot, FrameLayout.LayoutParams(dp(7), dp(7), Gravity.CENTER))
                    planPulse = android.animation.ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.3f).apply {
                        duration = 620L
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        repeatMode = android.animation.ValueAnimator.REVERSE
                        start()
                    }
                }
                else -> {
                    // 待办：虚线空心圆（与桌面端 pinned 计划表的 dashed 待办图标一致）
                    val ring = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(maxOf(1, dpf(1.3f).toInt()), color(R.color.extra_muted), dpf(2f), dpf(2f))
                    }
                    val dot = View(this).apply { background = ring }
                    mark.addView(dot, FrameLayout.LayoutParams(dp(9), dp(9), Gravity.CENTER))
                }
            }
            row.addView(mark, lp(top = 1, end = 7, width = 14, height = 14))
            val tv = text(
                s.first, 12.5f,
                if (s.second == "completed") color(R.color.extra_muted) else if (s.second == "in_progress") color(R.color.text) else color(R.color.muted),
                medium = s.second == "in_progress",
            )
            tv.setLineSpacing(dpf(1.5f), 1f)
            row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(row, lp(top = if (idx == 0) 0 else 4, width = -1))
        }
        box.visibility = if (planOpen) View.VISIBLE else View.GONE
        planChev?.rotation = if (planOpen) 0f else 270f
        if (card.visibility != View.VISIBLE) {
            card.animate().cancel()
            card.visibility = View.VISIBLE
            fadeIn(card, 6f)
        }
    }

    // ---------------------------------------------------------------- 后台任务（子代理 / 工作流 / 后台脚本 / Monitor）
    private fun bgKindIcon(kind: String): Int = when (kind) {
        "agent" -> R.drawable.ic_spark
        "workflow" -> R.drawable.ic_git_branch
        "monitor" -> R.drawable.ic_clock
        "bash" -> R.drawable.ic_terminal
        else -> R.drawable.ic_wrench
    }

    private fun bgKindLabel(kind: String): String = when (kind) {
        "agent" -> "子代理"
        "workflow" -> "工作流"
        "monitor" -> "Monitor"
        "bash" -> "后台脚本"
        else -> "后台任务"
    }

    private fun bgStateLabel(st: String): String = when (st) {
        "done" -> "完成"
        "error" -> "失败"
        "stopped" -> "已停止"
        else -> "运行中"
    }

    private fun bgElapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }

    private fun resetBgTasks() {
        bgTasksData = null
        taskTickOn = false; main.removeCallbacks(taskTick)
        if (rightTab == "tasks" && rightScrim != null) renderRightPanel()
    }

    /** 后台任务表：{ active, tasks: [{ id, kind, title, detail, note, status, started_at, ended_at }] }。只存数据，「任务」页打开时即时重绘。 */
    private fun applyBgTasks(ev: JSONObject?) {
        val arr = if (ev != null && ev.optBoolean("active", false)) ev.optJSONArray("tasks") else null
        val tasks = ArrayList<JSONObject>()
        if (arr != null) for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("id", "").isEmpty()) continue
            tasks.add(t)
        }
        bgTasksData = if (tasks.isEmpty()) null else JSONArray(tasks)
        if (rightTab == "tasks" && rightScrim != null) renderRightPanel()
    }

    private fun renderTasksTab(body: LinearLayout) {
        val arr = bgTasksData
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(4), dp(2), dp(6)) }
        head.addView(icon(R.drawable.ic_spark, 15, color(R.color.accent_bright)), lp(end = 8, width = 15, height = 15))
        val total = arr?.length() ?: 0
        if (total == 0) {
            head.addView(closeable(text("后台任务", 14f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
            body.addView(head, lp(width = -1))
            body.addView(closeable(text("当前没有后台任务。子代理、工作流、后台脚本和 Monitor 运行时会显示在这里。", 13f, color(R.color.muted))), lp(top = 2))
            taskTickOn = false; main.removeCallbacks(taskTick)
            return
        }
        var running = 0
        for (i in 0 until total) if (arr!!.optJSONObject(i)?.optString("status", "running") == "running") running++
        head.addView(closeable(text("后台任务 ($total)", 14f, color(R.color.text), medium = true)), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(closeable(text(if (running > 0) "$running 运行中" else "全部已结束", 11.5f, color(R.color.muted), medium = true, mono = true)))
        body.addView(head, lp(width = -1))
        val nowWall = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        var viewIdx = 0
        for (i in 0 until total) {
            val t = arr!!.optJSONObject(i) ?: continue
            val st = t.optString("status", "running").let { if (it in listOf("running", "done", "error", "stopped")) it else "running" }
            val kind = t.optString("kind", "task")
            val title = t.optString("title", "").ifEmpty { "后台任务" }
            val detail = t.optString("detail", "")
            val note = t.optString("note", "")
            val id = t.optString("id", "")
            val started = t.optLong("started_at", 0L)
            val ended = t.optLong("ended_at", 0L)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(10), dp(11), dp(10))
                background = rounded(color(R.color.panel), 16, dp(1), color(R.color.border))
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP }
            val icTint = when (st) {
                "running" -> color(R.color.accent_bright)
                "done" -> color(R.color.ok)
                "error" -> color(R.color.err)
                else -> color(R.color.extra_muted)
            }
            val icBg = when (st) {
                "running" -> tintAlpha(color(R.color.accent), 38)
                "done" -> tintAlpha(color(R.color.ok), 40)
                "error" -> tintAlpha(color(R.color.err), 40)
                else -> color(R.color.surface2)
            }
            val icRes = when (st) {
                "done" -> R.drawable.ic_check
                "error" -> R.drawable.ic_x
                "stopped" -> R.drawable.ic_stop
                else -> bgKindIcon(kind)
            }
            val icBox = FrameLayout(this).apply { background = rounded(icBg, 10); addView(icon(icRes, 15, icTint), FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)) }
            row.addView(icBox, lp(end = 10, width = 30, height = 30))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val titleTv = text(title, 13.5f, color(R.color.text), medium = true).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }
            col.addView(titleTv, lp(width = -1))
            val dur = if (st == "running") {
                if (started > 0) bgElapsed(nowWall - started) else "—"
            } else if (ended > started && started > 0) bgElapsed(ended - started) else ""
            val metaTv = closeable(text(bgKindLabel(kind) + (if (dur.isNotEmpty()) "  ·  $dur" else ""), 11.5f, color(R.color.muted)))
            col.addView(metaTv, lp(top = 3))
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            val stateTv = closeable(text(bgStateLabel(st), 11f, if (st == "running") color(R.color.accent_bright) else if (st == "done") color(R.color.ok) else if (st == "error") color(R.color.err) else color(R.color.muted), medium = true).apply {
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(if (st == "running") tintAlpha(color(R.color.accent), 38) else if (st == "done") tintAlpha(color(R.color.ok), 40) else if (st == "error") tintAlpha(color(R.color.err), 40) else color(R.color.surface2), 999)
            })
            row.addView(stateTv, lp(start = 8, width = -2))
            card.addView(row, lp(width = -1))
            if (detail.isNotEmpty()) {
                val dv = text(detail, 12f, color(R.color.muted), selectable = true).apply {
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(dp(9), dp(7), dp(9), dp(7))
                    background = rounded(color(R.color.bg), 9, dp(1), color(R.color.border))
                }
                card.addView(dv, lp(top = 8, width = -1))
            }
            if (note.isNotEmpty()) {
                val notePrefix = if (st == "error") "失败原因  " else if (st == "stopped") "结束  " else "结果  "
                val nv = text(notePrefix + note, 12f, color(R.color.muted), selectable = true).apply { setLineSpacing(dp(2).toFloat(), 1f) }
                card.addView(nv, lp(top = 7, width = -1))
            }
            if (id.isNotEmpty()) {
                card.addView(closeable(text("ID " + id, 11f, color(R.color.extra_muted), mono = true, selectable = false)), lp(top = 6, width = -1))
            }
            // 运行中的卡片：tag 数组给秒表 Runnable 找时长文本与启动时刻（elapsedRealtime）
            if (st == "running") {
                val sinceStart = (nowWall - started).coerceAtLeast(0)
                card.tag = arrayOf("running", metaTv, "task", kind, nowElapsed - sinceStart)
            }
            body.addView(card, lp(top = if (viewIdx == 0) 2 else 8, width = -1))
            viewIdx++
        }
        if (running > 0) {
            taskTickOn = true; main.removeCallbacks(taskTick); main.postDelayed(taskTick, 1000L)
        } else {
            taskTickOn = false; main.removeCallbacks(taskTick)
        }
    }
}
