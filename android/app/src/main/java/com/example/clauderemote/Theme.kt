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

        /** 默认：Google 深色（Material Design 3 Tonal Blue Dark）。 */
        val GOOGLE_DARK = ThemePalette(
            "google_dark", "Google 深色", false,
            h(0x111318), h(0x1B1F27), h(0x252B37), h(0x323A4B), h(0x151820),
            h(0xE6E9F0), h(0xA4ACB9), h(0x757D8C),
            h(0x8AB4F8), h(0xAECBFA), h(0x0B234A), h(0xF28B82),
            h(0x81C995), h(0xFDD663), h(0xF28B82),
            h(0x34A853), h(0xFBBC04), h(0x669DF6),
            h(0x282F3D), h(0x374154), h(0x8AB4F8),
        )
        /** Google 浅色（Material Design 3 Tonal Blue Light）。 */
        val GOOGLE_LIGHT = ThemePalette(
            "google_light", "Google 浅色", true,
            h(0xF8F9FA), h(0xFFFFFF), h(0xEFF3FA), h(0xD3E3FD), h(0xF3F6FC),
            h(0x1F1F1F), h(0x5F6368), h(0x80868B),
            h(0x1A73E8), h(0x174EA6), h(0xFFFFFF), h(0xD93025),
            h(0x1E8E3E), h(0xE37400), h(0xD93025),
            h(0x34A853), h(0xF9AB00), h(0x1A73E8),
            h(0xE1E5EE), h(0xC7D0E0), h(0x1A73E8),
        )
        /** Material 青翠（Material You Sage Dark）。 */
        val SAGE = ThemePalette(
            "sage", "Material 青翠", false,
            h(0x111513), h(0x19201C), h(0x232D28), h(0x2E3B34), h(0x141916),
            h(0xE5ECE7), h(0x9FAEA4), h(0x6F7E74),
            h(0x81C995), h(0xA8DAB5), h(0x0B2B17), h(0xF28B82),
            h(0x81C995), h(0xFDD663), h(0xF28B82),
            h(0x34A853), h(0xFBBC04), h(0x669DF6),
            h(0x26322B), h(0x34453B), h(0x81C995),
        )
        /** 石墨蓝（冷调深色 + 钴蓝强调，与 Web 端同步）。 */
        val INK = ThemePalette(
            "ink", "石墨蓝", false,
            h(0x101319), h(0x161B23), h(0x1E2430), h(0x2E3646), h(0x0C0F14),
            h(0xF5F7FA), h(0x9AA3B2), h(0x677082),
            h(0x4E7CF6), h(0x93B4FF), h(0xFFFFFF), h(0xD85656),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x222938), h(0x2D3648), h(0x4E7CF6),
        )
        val ZINC = ThemePalette(
            "zinc", "锌灰", false,
            h(0x141417), h(0x1B1B1F), h(0x242429), h(0x383840), h(0x101013),
            h(0xFAFAFA), h(0xA1A1AA), h(0x71717A),
            h(0xE4E4E7), h(0xFAFAFA), h(0x141417), h(0xD45252),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x25252A), h(0x32323A), h(0xA1A1AA),
        )
        val MIDNIGHT = ThemePalette(
            "midnight", "午夜蓝", false,
            h(0x121520), h(0x181C2A), h(0x212638), h(0x343B52), h(0x0E111B),
            h(0xF8F9FC), h(0x989DB2), h(0x696E85),
            h(0x4275D8), h(0x8BB5F6), h(0xFFFFFF), h(0xD4545C),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x202536), h(0x2C3349), h(0x4275D8),
        )
        val CLAUDE = ThemePalette(
            "claude", "Claude 暖橙", false,
            h(0x1C1B19), h(0x242220), h(0x2D2B28), h(0x44403C), h(0x161514),
            h(0xFAF9F6), h(0xADA9A3), h(0x7B7670),
            h(0xD97757), h(0xF0A68B), h(0x1C1B19), h(0xD95745),
            h(OK_D), h(WARN_D), h(ERR_D),
            h(DOT_OK_D), h(DOT_WARN_D), h(DOT_RUN_D),
            h(0x2C2A27), h(0x3A3632), h(0xD97757),
        )
        val LIGHT = ThemePalette(
            "light", "暖橙浅色", true,
            h(0xF7F8FA), h(0xFFFFFF), h(0xEEF0F5), h(0xDCE0EA), h(0xF2F4F8),
            h(0x171A21), h(0x5A6270), h(0x7A8291),
            h(0xD46B48), h(0xB8502E), h(0xFFFFFF), h(0xC24138),
            h(0x2E8547), h(0x9E6A18), h(0xC24138),
            h(0x29A34E), h(0xD08819), h(0x3B82F6),
            h(0xE2E6EE), h(0xCFD5E2), h(0xD46B48),
        )

        val ALL: List<ThemePalette> = listOf(GOOGLE_DARK, GOOGLE_LIGHT, SAGE, INK, ZINC, MIDNIGHT, CLAUDE, LIGHT)
        fun byId(id: String?): ThemePalette = ALL.firstOrNull { it.id == id } ?: GOOGLE_DARK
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
    const val AUTO_CONNECT = "auto_connect"   // 启动时自动连接上次主机（默认关闭，先在连接页选择主机）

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
