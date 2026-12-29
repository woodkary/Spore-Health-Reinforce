package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.agents.transformers.SporeNativeBridge;

import java.util.Locale;

/**
 * Non-hidden JNI bridge for the native Win32 GDI offscreen layered death screen.
 * Intentionally exposes only one-way arming and read-only diagnostic snapshots
 * (no disarm/hide/close native entry points).
 */
public final class Win32DeathOverlayBridge {
    public static final int METRICS_LENGTH = 10;
    public static final int METRIC_ARMED = 0;
    public static final int METRIC_OVERLAY_CREATED = 1;
    public static final int METRIC_OVERLAY_VISIBLE = 2;
    public static final int METRIC_WIDTH = 3;
    public static final int METRIC_HEIGHT = 4;
    public static final int METRIC_RENDER_COUNT = 5;
    public static final int METRIC_FALLBACK_DIRECT_DC = 6;
    public static final int METRIC_SAMPLE_TOP_ARGB = 7;
    public static final int METRIC_SAMPLE_BOTTOM_ARGB = 8;
    public static final int METRIC_SAMPLE_BUTTON_ARGB = 9;

    private static volatile boolean nativeUnavailable;

    private Win32DeathOverlayBridge() {
    }

    public static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    private static boolean ensureBridgeLoaded() {
        if (!isWindows() || nativeUnavailable) {
            return false;
        }
        try {
            SporeNativeBridge.INSTANCE.load();
            return true;
        } catch (Throwable t) {
            nativeUnavailable = true;
            LogUtil.errorf("Failed to load SporeNativeBridge for Win32 death overlay: %s", t.getMessage());
            return false;
        }
    }

    public static boolean isNativeOverlayAvailable() {
        if (!ensureBridgeLoaded()) {
            return false;
        }
        try {
            return isNativeOverlayAvailable0();
        } catch (Throwable t) {
            nativeUnavailable = true;
            LogUtil.errorf("Win32 death overlay native backend unavailable: %s", t.getMessage());
            return false;
        }
    }

    public static boolean armPermanentDeathOverlay(
            long targetHwnd,
            int initialGuiScale,
            int configuredScale,
            boolean forceUnicodeFont,
            String title,
            String causeOfDeath,
            String scorePrefix,
            String scoreValue,
            String respawnButtonText,
            String titleButtonText,
            int[] buttonTexArgb,
            int buttonTexW,
            int buttonTexH
    ) {
        if (!ensureBridgeLoaded()) {
            return false;
        }
        try {
            return armPermanentDeathOverlay0(
                    targetHwnd,
                    initialGuiScale,
                    configuredScale,
                    forceUnicodeFont,
                    title,
                    causeOfDeath,
                    scorePrefix,
                    scoreValue,
                    respawnButtonText,
                    titleButtonText,
                    buttonTexArgb,
                    buttonTexW,
                    buttonTexH
            );
        } catch (Throwable t) {
            nativeUnavailable = true;
            LogUtil.errorf("Failed to arm Win32 permanent death overlay: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    public static boolean isPermanentDeathArmed() {
        if (!isWindows() || nativeUnavailable) {
            return false;
        }
        try {
            return isPermanentDeathArmed0();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static long getOverlayHwnd() {
        if (!isWindows() || nativeUnavailable) {
            return 0L;
        }
        try {
            return getOverlayHwnd0();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static int getOverlayStateSnapshot(int[] outMetrics) {
        if (!isWindows() || nativeUnavailable || outMetrics == null || outMetrics.length < METRICS_LENGTH) {
            return 0;
        }
        try {
            return getOverlayStateSnapshot0(outMetrics);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static native boolean isNativeOverlayAvailable0();

    private static native boolean armPermanentDeathOverlay0(
            long targetHwnd,
            int initialGuiScale,
            int configuredScale,
            boolean forceUnicodeFont,
            String title,
            String causeOfDeath,
            String scorePrefix,
            String scoreValue,
            String respawnButtonText,
            String titleButtonText,
            int[] buttonTexArgb,
            int buttonTexW,
            int buttonTexH
    );

    private static native boolean isPermanentDeathArmed0();

    private static native long getOverlayHwnd0();

    private static native int getOverlayStateSnapshot0(int[] outMetrics);
}
