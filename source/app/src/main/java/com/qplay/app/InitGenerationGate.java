package com.qplay.app;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 异步 init 回调的世代门（纯逻辑，JVM 单测覆盖；接线见 IccoaManager.initSdk）。
 *
 * <p>SDK init 是异步的：init #1 还没回调，用户改了分辨率/方向触发拆 SDK 重
 * init #2，#1 的迟到回调若照常执行，会把 sdkReady/sdkInitialized 提前置真、
 * 拿新 adapter 去广播/AOA，或者 onInitFailed 误触发兜底广播。每次 init 领
 * 一个世代号，拆 SDK 时作废当前世代；回调回来先对号，对不上整段忽略。
 */
public final class InitGenerationGate {

    private final AtomicInteger generation = new AtomicInteger(0);

    /** 开始一次新 init，返回它领到的世代号（之前的世代同时作废）。 */
    public int next() {
        return generation.incrementAndGet();
    }

    /** 作废当前世代（拆 SDK 时调）：还没回来的 init 回调全部变旧。 */
    public void invalidate() {
        generation.incrementAndGet();
    }

    /** 这个世代的回调还是不是当前那次 init 的。 */
    public boolean isCurrent(int gen) {
        return gen == generation.get();
    }
}
