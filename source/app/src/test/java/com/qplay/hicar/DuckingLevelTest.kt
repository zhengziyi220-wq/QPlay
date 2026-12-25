package com.qplay.hicar

import org.junit.Assert.assertEquals
import org.junit.Test

class DuckingLevelTest {

    @Test
    fun `档位与 CarPlay 对齐 安静12 标准65 响亮40`() {
        assertEquals(0.12f, DuckingLevel.QUIET.gain)
        assertEquals(0.65f, DuckingLevel.STANDARD.gain)
        assertEquals(0.40f, DuckingLevel.LOUD.gain)
        assertEquals(12, DuckingLevel.QUIET.percent)
        assertEquals(65, DuckingLevel.STANDARD.percent)
        assertEquals(40, DuckingLevel.LOUD.percent)
    }

    @Test
    fun `存储值与 CarPlay 一致`() {
        assertEquals("quiet", DuckingLevel.QUIET.storageValue)
        assertEquals("standard_65", DuckingLevel.STANDARD.storageValue)
        assertEquals("loud", DuckingLevel.LOUD.storageValue)
        for (level in DuckingLevel.entries) {
            assertEquals(level, DuckingLevel.parse(level.storageValue))
        }
    }

    @Test
    fun `没存过或旧值无效时默认标准档65`() {
        // HiCar 此前没有这个设置（本地压低写死剩 30%），无旧存储值可保留，一律新默认。
        assertEquals(DuckingLevel.STANDARD, DuckingLevel.parse(null))
        assertEquals(DuckingLevel.STANDARD, DuckingLevel.parse(""))
        assertEquals(DuckingLevel.STANDARD, DuckingLevel.parse("30"))
        assertEquals(DuckingLevel.STANDARD, DuckingLevel.parse("ducked"))
        assertEquals(DuckingLevel.STANDARD, DuckingLevel.DEFAULT)
    }

    @Test
    fun `只有压低档被换成所选档位 正常与静音原样`() {
        assertEquals(0.65f, DuckingLevel.mapVolume(0.3f, DuckingLevel.STANDARD))
        assertEquals(0.12f, DuckingLevel.mapVolume(0.3f, DuckingLevel.QUIET))
        assertEquals(0.40f, DuckingLevel.mapVolume(0.3f, DuckingLevel.LOUD))
        assertEquals(1f, DuckingLevel.mapVolume(1f, DuckingLevel.QUIET))
        assertEquals(0f, DuckingLevel.mapVolume(0f, DuckingLevel.STANDARD))
    }
}
