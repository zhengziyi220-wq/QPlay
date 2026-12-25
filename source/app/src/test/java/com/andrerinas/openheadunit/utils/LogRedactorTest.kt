package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 原始日志分享前脱敏：pinCode/token 抹值保行，普通行不动。 */
class LogRedactorTest {

    @Test
    fun redactsPinCodeAndTokenValues() {
        assertEquals(
            "★ onPinCode pinCode=[redacted] carDeviceName=X",
            LogRedactor.redactLine("★ onPinCode pinCode=123456 carDeviceName=X"),
        )
        assertEquals(
            "Home: 配对码显示 → [redacted]",
            LogRedactor.redactLine("Home: 配对码显示 → 654321"),
        )
        assertEquals(
            "Home: 配对码隐藏（上一枚 [redacted]）",
            LogRedactor.redactLine("Home: 配对码隐藏（上一枚 654321）"),
        )
        assertEquals(
            "WebDisplay: http://192.168.1.2:18080/?token=[redacted] fps=15",
            LogRedactor.redactLine("WebDisplay: http://192.168.1.2:18080/?token=abc123 fps=15"),
        )
        assertEquals(
            "GET /stream?token=[redacted]&x=1",
            LogRedactor.redactLine("GET /stream?token=abc123&x=1"),
        )
        assertEquals(
            "Authorization: Bearer [redacted]",
            LogRedactor.redactLine("Authorization: Bearer abc123"),
        )
        assertEquals(
            "X-Token: [redacted]",
            LogRedactor.redactLine("X-Token: abc123"),
        )
    }

    @Test
    fun keepsOrdinaryLinesIntact() {
        val lines = listOf(
            "会话结束 → 重新广播（等待手机再次连接，届时下发新的配对码）",
            "★ 已停掉 SDK 连接码刷新定时器（配对期间码固定）",
            "WebDisplay: listening port=18080 fps=15 quality=75 (address in settings)",
            "TCP forward conn=3 -> 127.0.0.1:40001 (peer port 50000)",
        )
        for (line in lines) {
            assertEquals(line, LogRedactor.redactLine(line))
            assertFalse(LogRedactor.redactLine(line).contains("[redacted]"))
        }
    }

    @Test
    fun redactsJsonForms() {
        assertEquals(
            """{"token":"[redacted]","fps":15}""",
            LogRedactor.redactLine("""{"token":"abc12345","fps":15}"""),
        )
        assertEquals(
            """{"pin_code": [redacted], "ok": true}""",
            LogRedactor.redactLine("""{"pin_code": 123456, "ok": true}"""),
        )
        assertEquals(
            "{'password': '[redacted]'}",
            LogRedactor.redactLine("{'password': 'hunter2x'}"),
        )
        assertEquals(
            """{\"token\":\"[redacted]\"}""",
            LogRedactor.redactLine("""{\"token\":\"abc12345\"}"""),
        )
        assertEquals(
            """{"ssid":"[redacted]","channel":6}""",
            LogRedactor.redactLine("""{"ssid":"MyCarHotspot","channel":6}"""),
        )
    }

    @Test
    fun redactsNoSeparatorAndSpaceForms() {
        // 无分隔符拼接（值含数字）。
        assertEquals(
            "connect pinCode[redacted] retry=2",
            LogRedactor.redactLine("connect pinCode123456 retry=2"),
        )
        assertEquals(
            "auth token[redacted] status=401",
            LogRedactor.redactLine("auth tokenAbc12345 status=401"),
        )
        // 空格分隔。
        assertEquals(
            "auth token [redacted] status=401",
            LogRedactor.redactLine("auth token abc12345 status=401"),
        )
        assertEquals(
            "wifi password [redacted] retry=1",
            LogRedactor.redactLine("wifi password hunter2x retry=1"),
        )
        assertEquals(
            "pairing code [redacted] shown",
            LogRedactor.redactLine("pairing code 654321 shown"),
        )
        // 裸 Bearer / Basic。
        assertEquals(
            "header Bearer [redacted] end",
            LogRedactor.redactLine("header Bearer abc12345 end"),
        )
        assertEquals(
            "Authorization: Basic [redacted]",
            LogRedactor.redactLine("Authorization: Basic dXNlcjpwYXNz"),
        )
        // payload 空格字节串整串抹掉，行尾字段保留。
        assertEquals(
            "payload=[redacted] status=ok",
            LogRedactor.redactLine("payload=01 02 03 ff status=ok"),
        )
        assertEquals(
            "hex: [redacted] len=4",
            LogRedactor.redactLine("hex: de ad be ef len=4"),
        )
    }

    @Test
    fun keepsOrdinaryNarrativeIntact() {
        val lines = listOf(
            "token required for /stream",
            "password saved=false",
            "tokens refreshed count=3",
            "tokenRequired flag on",
            "hex dump skipped len=0",
            "payload size=128 type=video",
        )
        for (line in lines) {
            assertEquals(line, LogRedactor.redactLine(line))
        }
    }
}
