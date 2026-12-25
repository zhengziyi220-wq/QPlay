package com.andrerinas.openheadunit.utils

/**
 * 诊断报表/日志期刊的行内脱敏：保结构、不整行丢弃。
 *
 * 此前命中敏感键（password/token/pinCode/payload/hex/ssid= 等）整行
 * 返回 null 丢弃——报表里恰好把「连上→出事」关键行挖掉，排查时只剩
 * 上下文没有现场。现在复用 [LogRedactor] 抹值保行（分隔符/JSON/
 * 无分隔符/空格形态全覆盖），再叠加存量 SSID/密码字面值与
 * MAC/IP/IPv6 地址脱敏。返回值保留可空签名兼容调用方，实际不再丢行。
 */
internal object DiagnosticReportRedactor {
    private val mac = Regex("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")
    private val ip = Regex("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])")
    private val ipv6 = Regex("(?i)(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::[0-9a-f:]*(?:%[a-z0-9_.-]+)?|(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}")

    fun redact(line: String, ssid: String, password: String): String? {
        // 先按形态抹值，再抹存量字面值：顺序反了会把 password=[saved value]
        // 的后半截留在行里。存量值可能以裸形态出现（无键名），靠字面替换兜底。
        var value = LogRedactor.redactLine(line)
        for (saved in listOf(ssid, password).filter { it.isNotEmpty() }) {
            value = value.replace(saved, "[saved value]")
        }
        return value.replace(mac, "[address]").replace(ip, "[ip]").replace(ipv6, "[ip]").take(1000)
    }
}
