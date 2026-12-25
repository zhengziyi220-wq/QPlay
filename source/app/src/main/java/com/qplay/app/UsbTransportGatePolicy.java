package com.qplay.app;

/**
 * ICCOA USB（AOA）有线检测的档位门：纯判定，可单测。
 *
 * <p><b>背景（0.12.0 复核审计 #1）</b>：{@code IccoaManager.enableUsbTransport()} 原先无条件
 * {@code enableUsbDeviceDetection(true)}。无线档下 AOA 守护恢复、手动连接（resumeLink）、
 * USB 会话断开三条路径都会把 USB 检测重新打开 —— 手机一插线就被 AOA 抢走，无线会话被顶掉，
 * 用户选的「无线」等于白选；HiCar Tab 下同理会抢 HiCar 的有线连接。
 *
 * <p>判定口径与广播侧的 {@code usbLinkActive()} 对称：<b>只有生效的有线档</b>（用户选了有线
 * 且 libusbio 本机可加载）<b>且当前不在 HiCar Tab</b>时才允许开 USB 检测。其余情况一律
 * <b>主动关</b>（而不是「跳过不开启」）：SDK 内部记着 {@code mIsEnabledUsbScanningByUser}，
 * 用户确认等内部路径会按这个记忆值自行重开扫描 —— 只跳过开启、记忆值仍是 true，门等于没关。
 */
final class UsbTransportGatePolicy {

    enum Decision {
        /** 生效的有线档且不在 HiCar Tab：允许开启 USB 检测。 */
        ENABLE,
        /** 无线档：关 USB 检测，插线不抢无线会话。 */
        DISABLE_WIRELESS,
        /** 当前在 HiCar Tab：关 USB 检测，AOA 不抢 HiCar 的有线连接。 */
        DISABLE_HICAR_TAB,
        /** 选了有线但 libusbio 本机不可加载：有线物理不可行，关检测并回退无线语义。 */
        DISABLE_USBIO_BROKEN,
        /** 当前协议不是 CarLink（CarPlay/CarLife/HiCar）：ICCOA 不许开 AOA 抢 USB。 */
        DISABLE_NOT_CARLINK,
        /** 已停机（paused，用户断开/切走协议）：异步回调不许把检测重开。 */
        DISABLE_PAUSED,
    }

    /** USB 有线会话断开（拔线）后的去向。 */
    enum UnplugAction {
        /** 有线档等插回：清 paused 残留、重开 USB 检测、界面回「等待插入数据线」。 */
        AWAIT_REPLUG,
        /** 无线语义（含 libusbio 坏掉的有线偏好）：恢复广播，不等插线。 */
        RESUME_WIRELESS,
        /** HiCar Tab 下 CarLink 本就不该起链：保持停机，不广播、不开 USB 检测。 */
        STAY_STOPPED,
    }

    private UsbTransportGatePolicy() { }

    /**
     * @param usbLinkPreferred 用户档位偏好（true = USB 有线，{@code Settings.usbLinkPreferred}）
     * @param usbioBroken      libusbio 本机加载失败（有线物理不可用）
     * @param hiCarTab         首页当前选中的是 HiCar Tab（{@code WirelessPreferences.homeHiCarTab}）
     */
    static Decision decide(boolean usbLinkPreferred, boolean usbioBroken, boolean hiCarTab) {
        return decide(usbLinkPreferred, usbioBroken, hiCarTab, true, false);
    }

    /**
     * 全门判定：协议 + paused + 档位。异步 init/AOA 守护回调回来时协议可能
     * 已经切到 CarPlay/CarLife、或链路已被停机（paused），只看档位会把
     * AOA 检测在新协议下重开抢 USB——回调必须过这道全门。
     *
     * @param carLinkProtocol 当前协议是不是 CarLink（见 {@link #isCarLinkProtocol}）
     * @param paused          链路是否已停机（等用户点「连接」）
     */
    static Decision decide(boolean usbLinkPreferred, boolean usbioBroken, boolean hiCarTab,
                           boolean carLinkProtocol, boolean paused) {
        if (paused) return Decision.DISABLE_PAUSED;
        // HiCar Tab 优先于档位：哪怕 CarLink 档位停在有线，当前屏上是 HiCar，AOA 就不能抢。
        if (hiCarTab) return Decision.DISABLE_HICAR_TAB;
        if (!carLinkProtocol) return Decision.DISABLE_NOT_CARLINK;
        if (!usbLinkPreferred) return Decision.DISABLE_WIRELESS;
        if (usbioBroken) return Decision.DISABLE_USBIO_BROKEN;
        return Decision.ENABLE;
    }

    /**
     * 当前协议是不是 CarLink：HiCar Tab 选中优先（它不在 ProjectionMode 里）；
     * 模式名认不出/没存过按 CarLink（与 ProjectionMode.fromName 一致），
     * 但存量 CARLIFE 是真切走过，必须挡（不能借 ProjectionMode.current
     * 把 CARLIFE 回落 CarLink 的读法，那会让切 CarLife 后 ICCOA 照常起链）。
     */
    static boolean isCarLinkProtocol(boolean hiCarTab, String projectionModeName) {
        if (hiCarTab) return false;
        return !"CARPLAY".equals(projectionModeName) && !"CARLIFE".equals(projectionModeName);
    }

    /** 拔线后怎么收尾：与 {@link #decide} 同一口径，避免「门关着却等插回」的死等。 */
    static UnplugAction afterUsbUnplug(boolean usbLinkPreferred, boolean usbioBroken,
                                       boolean hiCarTab) {
        return afterUsbUnplug(usbLinkPreferred, usbioBroken, hiCarTab, true);
    }

    /** 拔线收尾全门口径：协议已切走（CarPlay/CarLife/HiCar）就保持停机，不恢复广播/等插回。 */
    static UnplugAction afterUsbUnplug(boolean usbLinkPreferred, boolean usbioBroken,
                                       boolean hiCarTab, boolean carLinkProtocol) {
        switch (decide(usbLinkPreferred, usbioBroken, hiCarTab, carLinkProtocol, false)) {
            case ENABLE:
                return UnplugAction.AWAIT_REPLUG;
            case DISABLE_HICAR_TAB:
            case DISABLE_NOT_CARLINK:
            case DISABLE_PAUSED:
                return UnplugAction.STAY_STOPPED;
            default:
                // DISABLE_WIRELESS / DISABLE_USBIO_BROKEN：广播侧本就按无线语义运行
                //（usbLinkActive() 为假），拔线后恢复广播才是与档位一致的收尾。
                return UnplugAction.RESUME_WIRELESS;
        }
    }
}
