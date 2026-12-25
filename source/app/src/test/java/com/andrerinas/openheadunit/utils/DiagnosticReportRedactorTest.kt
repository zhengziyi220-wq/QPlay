package com.andrerinas.openheadunit.utils

import org.junit.Assert.*
import org.junit.Test

class DiagnosticReportRedactorTest {
    @Test fun redactsValuesAndRetainsUsefulFailureDetails() {
        // 保结构不整行丢：敏感值抹掉，其余字段（失败原因/状态）保留。
        assertEquals(
            "SSID=[redacted], password=[redacted]",
            DiagnosticReportRedactor.redact("SSID=car, password=hunter2x", "car", "hunter2x"),
        )
        assertEquals(
            "payload=[redacted]",
            DiagnosticReportRedactor.redact("payload=010203", "", ""),
        )
        assertEquals(
            "★ onPinCode pinCode=[redacted] carDeviceName=X",
            DiagnosticReportRedactor.redact("★ onPinCode pinCode=123456 carDeviceName=X", "", ""),
        )
        assertEquals(
            "pin_code: [redacted]",
            DiagnosticReportRedactor.redact("pin_code: 123456", "", ""),
        )
        assertEquals(
            "WebDisplay: http://[ip]:18080/?token=[redacted]",
            DiagnosticReportRedactor.redact(
                "WebDisplay: http://192.168.1.2:18080/?token=abc12345", "", "",
            ),
        )
        assertEquals(
            "NativeAA: No usable BSSID; join failure status=-3",
            DiagnosticReportRedactor.redact(
                "NativeAA: No usable BSSID; join failure status=-3", "", "",
            ),
        )
        assertEquals(
            "Network [saved value] at [address] [ip]",
            DiagnosticReportRedactor.redact(
                "Network My Car at 4e:b1:c7:94:48:3f 192.168.46.1", "My Car", "hunter2x",
            ),
        )
    }

    @Test fun redactsJsonAndNoSeparatorFormsKeepingStructure() {
        assertEquals(
            """{"token":"[redacted]","fps":15}""",
            DiagnosticReportRedactor.redact("""{"token":"abc12345","fps":15}""", "", ""),
        )
        assertEquals(
            "connect pinCode[redacted] retry=2",
            DiagnosticReportRedactor.redact("connect pinCode123456 retry=2", "", ""),
        )
        assertEquals(
            "auth token [redacted] status=401",
            DiagnosticReportRedactor.redact("auth token abc12345 status=401", "", ""),
        )
    }
}
