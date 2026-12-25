package com.qplay.app;

import java.util.Arrays;

/**
 * CarLink 车机 ID（carId，6 字节）的来源判定：纯函数，可单测。
 *
 * <p><b>背景（0.12.0 复核审计 #13）</b>：旧 {@code generateCarId()} 只读
 * {@code BluetoothAdapter.getAddress()} 并把结果永久缓存。Android 6.0 起普通应用读到的
 * 是假地址 {@code 02:00:00:00:00:00} —— 于是绝大多数车机的 carId 是同一个假值；
 * 适配器读不到时则随机一个同样永久缓存。carId 进广播字段与 PIN 派生，假值/随机值
 * 都不该当身份用一辈子。
 *
 * <p>修法：复用 HiCar 的 {@code BluetoothAddressPolicy} 四级渠道
 * （Settings.Secure → 已知系统属性 → 厂商属性 → 适配器，假地址由其 normalize 过滤）
 * 自动获取真实蓝牙地址当 carId；存量缓存按本类判定刷新。判定原则：
 * <ul>
 *   <li><b>假值</b>（全 0 / 全 F / {@code 02:00:00:00:00:00}）绝不保留：有自动地址就换，
 *       没有就随机一个并标来源，之后自动地址一出现再换（身份会变、需重新配对，日志明说）；</li>
 *   <li><b>疑似随机</b>（首字节本地管理位或组播位为 1 —— 蓝牙芯片出厂地址两 bit 恒 0，
 *       随机字节约 3/4 会露馅）：有可信自动地址就换；</li>
 *   <li><b>已知随机</b>（来源标 RANDOM，哪怕随机字节恰好两 bit 为 0 撞成
 *       PLAUSIBLE 长相，约 1/4 概率）：与疑似随机同等对待，有可信自动地址
 *       就换——不能因为「长得像真地址」就让已知随机身份永久化，适配器
 *       渠道（rank 1）给出的像真地址也足以刷新它；</li>
 *   <li><b>像真地址的存量</b>：只在更高可信渠道（系统设置/属性，rank≥2）给出不同地址时才换
 *       —— 旧代码读到的真适配器地址与自动渠道本应一致，不一致说明存量多半是随机撞的；
 *       适配器渠道自己变了（随机化）不换，保身份稳定、防渠道时有时无来回横跳重配对；</li>
 *   <li>没有自动地址时保留任何非假存量：稳定身份比「每次开机换一个随机」重要。</li>
 * </ul>
 */
final class CarIdPolicy {

    /** 一个 6 字节地址像不像蓝牙芯片出厂地址。 */
    enum AddressClass {
        /** null 或长度 ≠6。 */
        INVALID,
        /** 全 0 / 全 F / 02:00:00:00:00:00：系统给普通应用的占位假地址。 */
        FAKE,
        /** 首字节本地管理位/组播位为 1：软件编的或随机撞的，不会是出厂地址。 */
        SUSPECT_RANDOM,
        /** 两 bit 均为 0 且非假值：像真地址。 */
        PLAUSIBLE,
    }

    /** carId 的来源。rank 越高越可信；与 HiCar {@code BluetoothAutoChannel} 优先级同序。 */
    enum Source {
        NONE(0),
        /** 旧版本缓存、无来源标记（可能是真适配器地址，也可能是随机值）。 */
        LEGACY(0),
        /** 本机实在读不到地址时随机生成的（标了来源，自动地址出现后会被刷新）。 */
        RANDOM(0),
        ADAPTER(1),
        VENDOR_PROPERTY(2),
        SYSTEM_PROPERTY(3),
        SECURE_SETTING(4);

        final int rank;

        Source(int rank) { this.rank = rank; }

        /** 偏好里存的来源名 → 枚举；认不出（旧数据/手改）按 LEGACY 处理。 */
        static Source parse(String name) {
            if (name == null) return LEGACY;
            try {
                return valueOf(name);
            } catch (IllegalArgumentException e) {
                return LEGACY;
            }
        }
    }

    enum Action {
        /** 保留缓存 carId（身份不变，手机端配对记录继续有效）。 */
        KEEP_CACHED,
        /** 换成自动获取的蓝牙地址（身份变化，手机端需重新配对）。 */
        USE_AUTO,
        /** 无缓存可用且读不到自动地址：随机生成并缓存标源。 */
        GENERATE_RANDOM,
    }

    private CarIdPolicy() { }

    static AddressClass classify(byte[] id) {
        if (id == null || id.length != 6) return AddressClass.INVALID;
        boolean allZero = true, allFf = true;
        for (byte b : id) {
            if (b != 0) allZero = false;
            if (b != (byte) 0xFF) allFf = false;
        }
        // 02:00:00:00:00:00 是 Android 给普通应用的固定假地址（与 HiCar
        // BluetoothAddress.UNAVAILABLE 同值），单独点名，不能只靠下面的 bit 判定
        // —— 它首字节 0x02 本来就会落进 SUSPECT，但语义是「确定假」而非「疑似随机」。
        boolean androidFake = id[0] == 0x02 && id[1] == 0 && id[2] == 0
                && id[3] == 0 && id[4] == 0 && id[5] == 0;
        if (allZero || allFf || androidFake) return AddressClass.FAKE;
        // bit0 组播 / bit1 本地管理：出厂单播地址恒为 0。
        if ((id[0] & 0x03) != 0) return AddressClass.SUSPECT_RANDOM;
        return AddressClass.PLAUSIBLE;
    }

    /**
     * @param cached       缓存的 carId（null = 从未缓存）
     * @param cachedSource 缓存来源（无标记的旧缓存传 {@link Source#LEGACY}）
     * @param auto         四级渠道自动获取到的地址（null = 没读到；已过滤假地址）
     * @param autoSource   自动地址命中的渠道
     */
    static Action decide(byte[] cached, Source cachedSource, byte[] auto, Source autoSource) {
        AddressClass cachedClass = classify(cached);
        AddressClass autoClass = classify(auto);
        boolean autoUsable = autoClass == AddressClass.PLAUSIBLE
                || autoClass == AddressClass.SUSPECT_RANDOM;

        if (cachedClass == AddressClass.INVALID || cachedClass == AddressClass.FAKE) {
            // 假身份一天都不能多用：有自动地址换自动地址，没有先随机顶上并标源，
            // 下次自动地址出现时走下面 SUSPECT 分支再换。
            return autoUsable ? Action.USE_AUTO : Action.GENERATE_RANDOM;
        }
        if (!autoUsable || Arrays.equals(cached, auto)) return Action.KEEP_CACHED;

        if (cachedClass == AddressClass.SUSPECT_RANDOM
                || cachedSource == Source.RANDOM) {
            // 疑似随机存量、或已知随机存量（标源 RANDOM 但字节恰好撞成
            // PLAUSIBLE）：可信自动地址（像真地址，或属性/系统设置给的）
            // 直接换，适配器渠道的像真地址也够格——存量确定不是真身份，
            // 不必等属性级渠道纠正。适配器给的疑似地址不比存量可信多少，
            // 换了只是白白重配对。
            if (autoClass == AddressClass.PLAUSIBLE) return Action.USE_AUTO;
            if (autoSource.rank >= 2 && cachedSource.rank < 2) return Action.USE_AUTO;
            return Action.KEEP_CACHED;
        }
        // cached PLAUSIBLE 且与自动地址不同：只认更高可信渠道的纠正，且至少是
        // 属性级（rank≥2）。适配器地址自己漂移（随机化/换模块）不换身份；
        // 高渠道暂时读不到、只剩低渠道时也不换，防渠道时有时无导致身份横跳。
        if (autoClass == AddressClass.PLAUSIBLE
                && autoSource.rank >= 2 && autoSource.rank > cachedSource.rank) {
            return Action.USE_AUTO;
        }
        return Action.KEEP_CACHED;
    }
}
