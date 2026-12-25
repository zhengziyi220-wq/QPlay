package com.andrerinas.openheadunit.utils

/**
 * 原始日志分享前的行内脱敏（纯函数，可单测）。
 *
 * 原始日志文件是整份分享给开发者的，丢行会毁掉上下文，所以这里只抹掉
 * 敏感值、保留行结构。覆盖形态（此前只认 `key=value`/`key: value`，
 * 无分隔符与 JSON 形态会漏）：
 * - `pinCode=123456` / `token: abc`（含 URL `?token=...&...`）；
 * - JSON：`{"token":"abc"}`、`"pin_code": 123456`、`'password': 'x'`、
 *   转义引号 `\"token\":\"abc\"`；
 * - 空格分隔：`token abc123`、`password hunter2`（值须像密钥，
 *   `token required`/`password saved=false` 这类普通叙述不误伤）；
 * - 无分隔符拼接：`pinCode123456`、`tokenAbc123`（值须含数字，
 *   `tokenRequired` 这类标识符不误伤）；
 * - `Authorization: Bearer/Basic ...`、裸 `Bearer ...`、`X-Token: ...`；
 * - 中文：配对码/连接码/密码后的码值；
 * - ssid/payload/hex 只认分隔符/JSON 形态（普通叙述里太常见）。
 *
 * 源头日志已不再写明文，这里是防旧日志文件与第三方 SDK 日志的第二道闸。
 * 诊断报表 [DiagnosticReportRedactor] 复用本类再叠加地址/存量值脱敏，
 * 同样保结构不整行丢弃。
 */
internal object LogRedactor {

    /** 强敏感键：所有形态（分隔符/JSON/空格/拼接）都脱敏。 */
    private const val STRONG_KEYS =
        """(?:pin[ _]?code|pairing[ _]?code|access_?token|refresh_?token|token|password|passphrase|psk|secret|api_?key|private_?key)"""

    /** 弱敏感键：只认分隔符/JSON 形态，避免误伤普通叙述。 */
    private const val WEAK_KEYS = """(?:bssid|ssid|payload|hex)"""

    /**
     * 值的字符集：停在空白与结构分隔符处，保住行尾其余字段。
     * 前置负向断言防二次脱敏：前一条规则已抹成 [redacted] 的值，
     * 后一条规则不能再把 "[redacted" 当值抹一遍留下多余的 ]。
     */
    private const val VALUE = """(?!\x5Bredacted\x5D)[^\s&"',;}\]]+"""

    private val patterns: List<Pair<Regex, String>> = listOf(
        // PEM 私钥头整行只留结构。
        Regex("""(?i)(-----BEGIN [A-Z ]*PRIVATE KEY-----).*""") to "$1[redacted]",
        // JSON / 引号键："token":"abc"、"pin_code": 123456、'password': 'x'、
        // 转义形态 \"token\":\"abc\"。保留引号与键，只抹值。
        Regex(
            """(?i)(\\?["'](?:$STRONG_KEYS|$WEAK_KEYS)\\?["']\s*:\s*\\?["']?)(?!\x5Bredacted\x5D)[^\s&"',;}\]\\]+(\\?["']?)""",
        ) to "$1[redacted]$2",
        // Authorization 头（含 Bearer/Basic 前缀）与 X-Token/X-Api-Key 头。
        Regex("""(?i)\b(authorization\s*:\s*(?:bearer|basic)\s+)$VALUE""") to "$1[redacted]",
        Regex("""(?i)\b((?:authorization|x-token|x-api-key)\s*:\s*)(?!(?:bearer|basic)\b)$VALUE""") to "$1[redacted]",
        // 裸 Bearer（无 Authorization 前缀的日志片段）。
        Regex("""(?i)\b(bearer\s+)$VALUE""") to "$1[redacted]",
        // payload/hex 的空格分隔字节串整串抹掉（只抹第一个字节等于没抹），
        // 停在下一个非十六进制字段前，保住行尾结构。
        Regex(
            """(?i)\b((?:payload|hex)\s*[=:]\s*)(?:0x)?[0-9A-Fa-f]{2,}(?:[\s,]+(?:0x)?[0-9A-Fa-f]{2,})*""",
        ) to "$1[redacted]",
        // 分隔符形态：pinCode=123456 / token: abc（含 URL query，停在 & 处）。
        Regex("""(?i)\b((?:$STRONG_KEYS|$WEAK_KEYS)\s*[=:]\s*)$VALUE""") to "$1[redacted]",
        // 空格分隔：token abc123。值须 ≥4 位密钥字符且不是普通叙述词。
        Regex(
            """(?i)\b($STRONG_KEYS\s+)(?!(?:required|saved|missing|invalid|expired|empty|null|true|false|changed|refreshed)\b)[A-Za-z0-9._\-+/=]{4,}""",
        ) to "$1[redacted]",
        // 无分隔符拼接：pinCode123456 / tokenAbc123。值须含数字，
        // 避免误伤 tokenRequired/pinCodeChanged 这类标识符叙述。
        Regex(
            """(?i)\b($STRONG_KEYS)(?=[0-9A-Za-z]*\d)[0-9A-Za-z]{4,}""",
        ) to "$1[redacted]",
        // 配对码显示 → 123456 / 配对码隐藏（上一枚 123456）/ 连接码：123456 /
        // 密码 hunter2。码值是紧跟中文说明的字母数字串；纯中文说明不误伤。
        Regex("""(配对码|连接码|密码)([^\dA-Za-z]{0,8}?)([0-9A-Za-z]{4,})""") to "$1$2[redacted]",
    )

    fun redactLine(line: String): String {
        var value = line
        for ((pattern, replacement) in patterns) {
            value = pattern.replace(value, replacement)
        }
        return value
    }
}
