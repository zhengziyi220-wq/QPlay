package com.qplay.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * carId 存量刷新判定（0.12.0 审计 #13）：假值必换、疑似随机有可信自动地址就换、
 * 像真地址的存量只被更高可信渠道纠正、没自动地址时保稳定身份。
 */
public class CarIdPolicyTest {

    private static byte[] mac(int... bytes) {
        byte[] out = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) out[i] = (byte) bytes[i];
        return out;
    }

    private static final byte[] ANDROID_FAKE = mac(0x02, 0, 0, 0, 0, 0);
    /** 首字节 0x84：组播/本地管理位均为 0，像出厂地址。 */
    private static final byte[] REAL = mac(0x84, 0xBB, 0xCC, 0xDD, 0xEE, 0x01);
    private static final byte[] REAL2 = mac(0x10, 0x20, 0x30, 0x40, 0x50, 0x60);
    /** 首字节 0x03：组播+本地管理位都为 1，随机字节的典型长相。 */
    private static final byte[] SUSPECT = mac(0x03, 0x11, 0x22, 0x33, 0x44, 0x55);

    @Test
    public void classifyFakeSuspectPlausible() {
        assertEquals(CarIdPolicy.AddressClass.FAKE, CarIdPolicy.classify(ANDROID_FAKE));
        assertEquals(CarIdPolicy.AddressClass.FAKE, CarIdPolicy.classify(mac(0, 0, 0, 0, 0, 0)));
        assertEquals(CarIdPolicy.AddressClass.FAKE,
                CarIdPolicy.classify(mac(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)));
        assertEquals(CarIdPolicy.AddressClass.SUSPECT_RANDOM, CarIdPolicy.classify(SUSPECT));
        // 本地管理位单独为 1（0x02 开头但不是 Android 假地址）同样疑似随机。
        assertEquals(CarIdPolicy.AddressClass.SUSPECT_RANDOM,
                CarIdPolicy.classify(mac(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)));
        assertEquals(CarIdPolicy.AddressClass.PLAUSIBLE, CarIdPolicy.classify(REAL));
        assertEquals(CarIdPolicy.AddressClass.INVALID, CarIdPolicy.classify(null));
        assertEquals(CarIdPolicy.AddressClass.INVALID, CarIdPolicy.classify(mac(1, 2, 3)));
    }

    @Test
    public void fakeCacheReplacedByAuto() {
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                ANDROID_FAKE, CarIdPolicy.Source.LEGACY, REAL, CarIdPolicy.Source.VENDOR_PROPERTY));
    }

    @Test
    public void fakeCacheWithoutAutoRegeneratesRandom() {
        assertEquals(CarIdPolicy.Action.GENERATE_RANDOM, CarIdPolicy.decide(
                ANDROID_FAKE, CarIdPolicy.Source.LEGACY, null, CarIdPolicy.Source.NONE));
    }

    @Test
    public void noCacheUsesAutoElseRandom() {
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                null, CarIdPolicy.Source.NONE, REAL, CarIdPolicy.Source.ADAPTER));
        assertEquals(CarIdPolicy.Action.GENERATE_RANDOM, CarIdPolicy.decide(
                null, CarIdPolicy.Source.NONE, null, CarIdPolicy.Source.NONE));
    }

    @Test
    public void suspectCacheReplacedByPlausibleAuto() {
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                SUSPECT, CarIdPolicy.Source.LEGACY, REAL, CarIdPolicy.Source.ADAPTER));
        // 标源 RANDOM 的存量在真实地址出现后同样刷新。
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                SUSPECT, CarIdPolicy.Source.RANDOM, REAL, CarIdPolicy.Source.SECURE_SETTING));
    }

    @Test
    public void suspectCacheKeptWithoutBetterAuto() {
        // 没有自动地址：稳定身份优先，不每次开机换随机。
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                SUSPECT, CarIdPolicy.Source.RANDOM, null, CarIdPolicy.Source.NONE));
        // 适配器给的疑似地址不比存量可信，换了只是白白重配对。
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                SUSPECT, CarIdPolicy.Source.LEGACY,
                mac(0x03, 0x66, 0x77, 0x88, 0x99, 0xAA), CarIdPolicy.Source.ADAPTER));
    }

    @Test
    public void knownRandomPlausibleCacheRefreshedByAnyPlausibleAuto() {
        // 随机字节约 1/4 概率首字节两 bit 为 0、撞成 PLAUSIBLE 长相；
        // 来源已标 RANDOM 就确定不是真身份，适配器渠道的像真地址也刷新，
        // 不能因为长得像就永久化（此前要等属性级渠道，永远等不到就一直随机）。
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.RANDOM, REAL2, CarIdPolicy.Source.ADAPTER));
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.RANDOM, REAL2, CarIdPolicy.Source.VENDOR_PROPERTY));
        // 没有自动地址时仍保稳定，不反复随机。
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.RANDOM, null, CarIdPolicy.Source.NONE));
        // 适配器给的疑似地址不比已知随机更可信，不换。
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.RANDOM, SUSPECT, CarIdPolicy.Source.ADAPTER));
        // 属性级渠道给的疑似地址（本地管理位真地址）可刷新已知随机。
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.RANDOM, SUSPECT, CarIdPolicy.Source.SYSTEM_PROPERTY));
    }

    @Test
    public void plausibleLegacyCorrectedOnlyByPropertyGradeAuto() {
        // 属性级渠道给出不同地址：存量多半是随机撞的像真地址，换。
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.LEGACY, REAL2, CarIdPolicy.Source.SYSTEM_PROPERTY));
        // 适配器地址自己漂移（随机化）：不换身份。
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.LEGACY, REAL2, CarIdPolicy.Source.ADAPTER));
    }

    @Test
    public void higherTrustCacheNotOverwrittenByLowerChannel() {
        // 已用系统设置地址定身份，某次只剩厂商属性可读时不横跳。
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.SECURE_SETTING, REAL2, CarIdPolicy.Source.VENDOR_PROPERTY));
        // 反过来更高渠道出现时纠正。
        assertEquals(CarIdPolicy.Action.USE_AUTO, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.VENDOR_PROPERTY, REAL2, CarIdPolicy.Source.SECURE_SETTING));
    }

    @Test
    public void sameAutoKeepsCache() {
        assertEquals(CarIdPolicy.Action.KEEP_CACHED, CarIdPolicy.decide(
                REAL, CarIdPolicy.Source.LEGACY, REAL.clone(), CarIdPolicy.Source.SECURE_SETTING));
    }

    @Test
    public void sourceParseFallsBackToLegacy() {
        assertEquals(CarIdPolicy.Source.VENDOR_PROPERTY,
                CarIdPolicy.Source.parse("VENDOR_PROPERTY"));
        assertEquals(CarIdPolicy.Source.LEGACY, CarIdPolicy.Source.parse(null));
        assertEquals(CarIdPolicy.Source.LEGACY, CarIdPolicy.Source.parse("garbage"));
    }
}
