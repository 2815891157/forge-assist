package com.forge.assist

/**
 * 纯逻辑（不依赖 Android，便于在 JVM 上直接跑用例验证）。
 * 解析 Settings.Secure 的 enabled_accessibility_services。
 */
object A11yParser {

    sealed interface Match {
        object NotFound : Match
        data class Hit(val entry: String) : Match
    }

    /**
     * 各 ROM 实测出现过的写法都要覆盖：
     *  - 完整类名   pkg/pkg.Cls
     *  - 简写类名   pkg/.Cls
     *  - 多条服务用 ':' 分隔、顺序不定、可能带尾随 ':'
     *  - 空串 / 只有分隔符 / 首尾空格
     */
    fun parse(raw: String?, pkg: String, cls: String): Match {
        if (raw.isNullOrBlank()) return Match.NotFound
        for (e in raw.split(':')) {
            val entry = e.trim()
            if (entry.isEmpty()) continue
            val slash = entry.indexOf('/')
            if (slash <= 0 || slash == entry.length - 1) continue
            val p = entry.substring(0, slash).trim()
            val c = entry.substring(slash + 1).trim()
            val full = if (c.startsWith(".")) p + c else c
            if (p == pkg && (full == cls || full == "." + cls.substringAfterLast('.'))) {
                return Match.Hit(entry)
            }
        }
        return Match.NotFound
    }

    /** 给 UI 展示用的"我读到的原始值" */
    fun preview(raw: String?): String {
        if (raw.isNullOrBlank()) return "(空)"
        return raw.split(':').filter { it.isNotBlank() }.joinToString("  ||  ") { it.trim() }
    }
}
