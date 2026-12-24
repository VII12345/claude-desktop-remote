package com.example.clauderemote

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 运行时主题：深色为主 + 浅色。强调色不再使用绿色：默认「石墨蓝」，另有锌灰 / 午夜蓝 / Claude 暖橙 / 浅色（暖橙强调）。
 * MainActivity 里的 color(R.color.x) 会先查当前主题的映射表，所以切换主题只需重建界面。
 */
class ThemePalette(
    val id: String,
    val label: String,
    val light: Boolean,
    val surface0: Int, val surface1: Int, val surface2: Int, val surface3: Int, val sidebar: Int,
    val foreground: Int, val foregroundMuted: Int, val foregroundExtraMuted: Int,
    val accent: Int, val accentBright: Int, val accentForeground: Int, val destructive: Int,
    val ok: Int, val warn: Int, val err: Int,
    val dotSuccess: Int, val dotWarn: Int, val dotRunning: Int,
    val border: Int, val borderAccent: Int, val borderFocus: Int,
) {
    companion object {
        private fun h(hex: Int): Int = (0xFF000000.toInt() or hex)

        // 状态色（只用在状态点/提示，不当作主题强调色）
        private const val OK_D = 0x6CB17B; private const val WARN_D = 0xC09664; private const val ERR_D = 0xE0857B
        private const val DOT_OK_D = 0x35C264; private const val DOT_WARN_D = 0xDB932E; private const val DOT_RUN_D = 0x5CAAF6

        /** 默认：石墨蓝（冷调深色 + 钴蓝强调）。 */
        val INK = ThemePalette(
            "ink", "石墨蓝", false,
            h(0x12151A), h(0x181C23), h(0x20252E), h(0x3A4250), h(0x0D1015),
            h(0xF7F8FA), h(0x9BA3B0), h(0x687080),
            h(0x4E7CF6), h(0x93B4FF), h(0xFFFFFF), h(0xD14F4F),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x232936), h(0x2C3443), h(0x3A4250),
        )
        val ZINC = ThemePalette(
            "zinc", "锌灰", false,
            h(0x18181B), h(0x1F1F22), h(0x27272A), h(0x3F3F46), h(0x131316),
            h(0xFAFAFA), h(0xA1A1AA), h(0x71717A),
            h(0xE4E4E7), h(0xFAFAFA), h(0x18181B), h(0xC44A4A),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x212124), h(0x2B2B2F), h(0x3F3F46),
        )
        val MIDNIGHT = ThemePalette(
            "midnight", "午夜蓝", false,
            h(0x161820), h(0x1C1E27), h(0x252731), h(0x3C3E4C), h(0x121420),
            h(0xFAFAFC), h(0x9A9DB0), h(0x6B6E82),
            h(0x3B6FCF), h(0x7EAAEB), h(0xFFFFFF), h(0xC44A52),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x1D202B), h(0x252936), h(0x333748),
        )
        val CLAUDE = ThemePalette(
            "claude", "Claude 暖橙", false,
            h(0x1F1F1E), h(0x262523), h(0x2F2D2B), h(0x4A4745), h(0x1A1918),
            h(0xFAF9F6), h(0xADA9A5), h(0x78746F),
            h(0xD97757), h(0xE89A7F), h(0x1F1F1E), h(0xCF513E),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x292826), h(0x32302E), h(0x4A4745),
        )
        val LIGHT = ThemePalette(
            "light", "浅色", true,
            h(0xFFFFFF), h(0xFAFAFA), h(0xF2F3F5), h(0xE2E5EA), h(0xF4F5F7),
            h(0x1A1A1E), h(0x6E7480), h(0x9AA0AA),
            h(0xD97757), h(0xE8926F), h(0xFFFFFF), h(0xB04138),
            h(0x3E8E52), h(0x9A6B1F), h(0xB04138),
            h(0x2FA653), h(0xD08A1E), h(0x3B82F6),
            h(0xE8EAEE), h(0xE2E5EA), h(0xC6CAD2),
        )

        val ALL: List<ThemePalette> = listOf(INK, ZINC, MIDNIGHT, CLAUDE, LIGHT)
        fun byId(id: String?): ThemePalette = ALL.firstOrNull { it.id == id } ?: INK
    }
}

/** 设置项（SharedPreferences "settings"）与已保存的主机列表（SharedPreferences "hosts"）。 */
object Prefs {
    const val SETTINGS = "settings"
    const val HOSTS = "hosts"

    const val THEME = "theme"                 // 主题 id
    const val THINKING = "thinking"           // full | collapsed | hidden
    const val SHOW_META = "show_meta"         // 每轮用时 / 费用
    const val SHOW_TOOL_RESULT = "show_tool_result" // 工具结果摘要（已展开时的内容）
    const val SHOW_FORK_BUTTON = "show_fork_button" // 输入框上方「续接副本」条（默认关闭）
    const val TOOL_EXPANDED = "tool_expanded" // 工具调用默认展开

    fun settings(ctx: Context): SharedPreferences = ctx.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)

    fun loadHosts(ctx: Context): JSONArray {
        val raw = ctx.getSharedPreferences(HOSTS, Context.MODE_PRIVATE).getString("list", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (e: Exception) { JSONArray() }
    }

    fun saveHosts(ctx: Context, arr: JSONArray) {
        ctx.getSharedPreferences(HOSTS, Context.MODE_PRIVATE).edit().putString("list", arr.toString()).apply()
    }

    /** 记住一个连接过的桥接主机（按 url+token 去重），方便在设置里切换（比如 Windows 本机 + Debian 主机）。 */
    fun rememberHost(ctx: Context, url: String, token: String) {
        if (url.isEmpty() || token.isEmpty()) return
        val arr = loadHosts(ctx)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("url") == url && o.optString("token") == token) return
        }
        val host = try { java.net.URI(url).host ?: url } catch (e: Exception) { url }
        val name = when (host) {
            "127.0.0.1", "localhost", "10.0.2.2" -> "本机"
            else -> host
        }
        arr.put(JSONObject().put("name", name).put("url", url).put("token", token))
        saveHosts(ctx, arr)
    }
}
