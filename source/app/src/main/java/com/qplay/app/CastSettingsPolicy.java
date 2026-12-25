package com.qplay.app;

/**
 * CarLink 投屏帧率 / HEVC 设置的生效判定：纯函数，可单测。
 *
 * <p><b>背景（0.12.0 复核审计 #11）</b>：{@code cast_fps} / {@code cast_hevc} 只在
 * {@code IccoaManager.buildConfig()}（SDK init）时被读进 {@code UCarConfig}，运行期没有 API
 * 能改。旧行为是改完设置只写偏好、文案说「下次连接生效 / 重启应用后生效」，但
 * {@code start()} 在 SDK 已初始化时只走 reAdvertise、根本不重读 —— 不杀进程就永远不生效，
 * 是假设置。修法与方向/分辨率档同一套：记下 init 时真正灌进去的帧率与 HEVC 偏好，
 * 下一次起链/重播前发现偏好已漂移就 deInit + 重新 buildConfig/init（不杀进程）。
 * 本类只做判定，拆链动作在 {@code IccoaManager.renegotiateIfStale}。
 *
 * <p>HEVC 另有一道解码器门：旧行为默认开且不探测，无 HEVC 硬解的车机也向手机宣告
 * H.265，手机真推过来只能黑屏/卡顿。现在无硬解一律自动退 H.264（只有软解也不宣告：
 * ICCOA 是 2K/60 档位，软解 HEVC 在低端车机上会把 CPU 吃满拖垮音频，与 CarPlay 侧
 * 「软解也宣告」的口径不同，这是刻意的）。
 */
final class CastSettingsPolicy {

    /** HEVC 是否向 SDK 宣告的判定结果（日志与文案据此区分原因）。 */
    enum HevcDecision {
        /** 用户开 + 有硬解：宣告 HEVC。 */
        ENABLED_HARDWARE(true),
        /** 用户关：H.264。 */
        DISABLED_BY_USER(false),
        /** 用户开但只有软解：自动退 H.264（软解扛不住投屏档位）。 */
        DISABLED_SOFTWARE_ONLY(false),
        /** 用户开但探测不到任何 HEVC 解码器：自动退 H.264。 */
        DISABLED_NO_DECODER(false);

        final boolean enabled;

        HevcDecision(boolean enabled) { this.enabled = enabled; }
    }

    private CastSettingsPolicy() { }

    /** 帧率钳制到 SDK 硬校验范围 15..60（与 {@code UCarConfig.Builder.setFps} 一致）。 */
    static int clampFps(int fps) {
        return fps < 15 ? 15 : (fps > 60 ? 60 : fps);
    }

    /**
     * @param userEnabled       {@code cast_hevc} 偏好（默认开）
     * @param hardwareAvailable 探测到能解当前画布的 HEVC 硬解
     * @param softwareAvailable 探测到 HEVC 软解（仅用于区分日志原因，不足以宣告）
     */
    static HevcDecision hevcDecision(boolean userEnabled, boolean hardwareAvailable,
                                     boolean softwareAvailable) {
        if (!userEnabled) return HevcDecision.DISABLED_BY_USER;
        if (hardwareAvailable) return HevcDecision.ENABLED_HARDWARE;
        if (softwareAvailable) return HevcDecision.DISABLED_SOFTWARE_ONLY;
        return HevcDecision.DISABLED_NO_DECODER;
    }

    /**
     * init 时灌进 {@code UCarConfig} 的投屏设置与当前偏好是否已不一致（= 下次起链要重init）。
     *
     * <p>比的是<b>偏好值</b>而不是 HEVC 的最终宣告值：无硬解时宣告恒为 H.264，若拿宣告值
     * 比，用户把开关打开后每次起链都会误判漂移、反复拆 SDK。偏好没变就不重init，
     * 宣告值由每次 buildConfig 重新探测决定。
     *
     * @param initFps       init 时的帧率（≤0 = 从未 init，无所谓漂移，新链路自然读新值）
     * @param initHevcPref  init 时的 HEVC 偏好（-1 = 从未 init，0 = 关，1 = 开）
     * @param currentFps    当前 {@code cast_fps} 偏好（钳制后）
     * @param currentHevcPref 当前 {@code cast_hevc} 偏好
     */
    static boolean isStale(int initFps, int initHevcPref, int currentFps,
                           boolean currentHevcPref) {
        if (initFps <= 0 || initHevcPref < 0) return false;
        return clampFps(currentFps) != initFps
                || (currentHevcPref ? 1 : 0) != initHevcPref;
    }
}
