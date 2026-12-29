package com.Harbinger.Spore.Client;

import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.Win32DeathOverlayBridge;
import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.world.entity.player.Player;
import org.lwjgl.glfw.GLFWNativeWin32;

import java.io.InputStream;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Client-only helper that captures the Minecraft HWND, vanilla DeathScreen
 * localized labels, guiScale settings, and disabled stone button pixel slice
 * from minecraft:textures/gui/widgets.png for the Win32 offscreen death overlay.
 */
public final class Win32DeathOverlayClientCapture {
    private static final int VANILLA_WIDGETS_BASE_W = 256;
    private static final int VANILLA_WIDGETS_BASE_H = 256;
    private static final int VANILLA_DISABLED_BTN_U = 0;
    private static final int VANILLA_DISABLED_BTN_V = 46;
    private static final int VANILLA_BTN_W = 200;
    private static final int VANILLA_BTN_H = 20;

    private Win32DeathOverlayClientCapture() {
    }

    public static final class Snapshot {
        public final long targetHwnd;
        public final int initialGuiScale;
        public final int configuredScale;
        public final boolean forceUnicodeFont;
        public final String title;
        public final String causeOfDeath;
        public final String scorePrefix;
        public final String scoreValue;
        public final String respawnButtonText;
        public final String titleButtonText;
        public final int[] buttonTexArgb;
        public final int buttonTexW;
        public final int buttonTexH;

        public Snapshot(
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
            this.targetHwnd = targetHwnd;
            this.initialGuiScale = initialGuiScale;
            this.configuredScale = configuredScale;
            this.forceUnicodeFont = forceUnicodeFont;
            this.title = title;
            this.causeOfDeath = causeOfDeath;
            this.scorePrefix = scorePrefix;
            this.scoreValue = scoreValue;
            this.respawnButtonText = respawnButtonText;
            this.titleButtonText = titleButtonText;
            this.buttonTexArgb = buttonTexArgb;
            this.buttonTexW = buttonTexW;
            this.buttonTexH = buttonTexH;
        }
    }

    public static boolean isLocalClientPlayer(Player player) {
        if (player == null) {
            return false;
        }
        Minecraft mc;
        try {
            mc = Minecraft.getInstance();
        } catch (Throwable ignored) {
            return false;
        }
        if (mc == null) {
            return false;
        }
        if (player instanceof LocalPlayer) {
            return mc.player == null || mc.player == player || Objects.equals(mc.player.uuid, player.uuid);
        }
        UUID targetUuid = player.uuid;
        if (targetUuid == null) {
            return false;
        }
        if (mc.player != null && Objects.equals(mc.player.uuid, targetUuid)) {
            return true;
        }
        try {
            if (mc.hasSingleplayerServer()) {
                User user = mc.getUser();
                if (user != null) {
                    GameProfile profile = user.getGameProfile();
                    if (profile != null && Objects.equals(profile.getId(), targetUuid)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static boolean captureAndArm(Player player) {
        Snapshot snapshot = capture(player);
        return Win32DeathOverlayBridge.armPermanentDeathOverlay(
                snapshot.targetHwnd,
                snapshot.initialGuiScale,
                snapshot.configuredScale,
                snapshot.forceUnicodeFont,
                snapshot.title,
                snapshot.causeOfDeath,
                snapshot.scorePrefix,
                snapshot.scoreValue,
                snapshot.respawnButtonText,
                snapshot.titleButtonText,
                snapshot.buttonTexArgb,
                snapshot.buttonTexW,
                snapshot.buttonTexH
        );
    }

    public static Snapshot capture(Player player) {
        Minecraft mc = null;
        try {
            mc = Minecraft.getInstance();
        } catch (Throwable ignored) {
        }

        long hwnd = 0L;
        int initialGuiScale = 0;
        int configuredScale = 0;
        boolean forceUnicode = false;
        boolean hardcore = false;

        if (mc != null) {
            try {
                Window window = mc.getWindow();
                if (window != null) {
                    long glfwWindow = window.getWindow();
                    if (glfwWindow != 0L) {
                        hwnd = GLFWNativeWin32.glfwGetWin32Window(glfwWindow);
                    }
                    initialGuiScale = (int) Math.round(window.getGuiScale());
                }
            } catch (Throwable t) {
                LogUtil.errorf("Failed to resolve Minecraft Win32 HWND via GLFW: %s", t.getMessage());
            }

            try {
                if (mc.options != null) {
                    Integer scaleOpt = mc.options.guiScale().get();
                    if (scaleOpt != null) {
                        configuredScale = scaleOpt;
                    }
                    Boolean unicodeOpt = mc.options.forceUnicodeFont().get();
                    if (unicodeOpt != null) {
                        forceUnicode = unicodeOpt;
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                if (mc.level != null && mc.level.getLevelData() != null) {
                    hardcore = mc.level.getLevelData().isHardcore();
                }
            } catch (Throwable ignored) {
            }
        }

        String title = translateOrFallback(
                hardcore ? "deathScreen.title.hardcore" : "deathScreen.title",
                hardcore ? "Game over!" : "You Died!"
        );
        String causeOfDeath = extractCauseOfDeath(player, mc);
        String scoreLabel = translateOrFallback("deathScreen.score", "Score");
        String scorePrefix = scoreLabel + ": ";
        int score = extractScore(player, mc);
        String scoreValue = Integer.toString(score);
        String respawnText = translateOrFallback(
                hardcore ? "deathScreen.spectate" : "deathScreen.respawn",
                hardcore ? "Spectate world" : "Respawn"
        );
        String titleBtnText = translateOrFallback("deathScreen.titleScreen", "Title Screen");

        int[] buttonTexArgb = extractVanillaDisabledButtonPixels(mc);
        int buttonTexW = buttonTexArgb != null ? VANILLA_BTN_W : 0;
        int buttonTexH = buttonTexArgb != null ? VANILLA_BTN_H : 0;

        return new Snapshot(
                hwnd,
                initialGuiScale,
                configuredScale,
                forceUnicode,
                title,
                causeOfDeath,
                scorePrefix,
                scoreValue,
                respawnText,
                titleBtnText,
                buttonTexArgb,
                buttonTexW,
                buttonTexH
        );
    }

    private static String translateOrFallback(String key, String fallback) {
        try {
            String translated = Component.translatable(key).getString();
            if (translated != null && !translated.isEmpty() && !translated.equals(key)) {
                return translated;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static String extractCauseOfDeath(Player player, Minecraft mc) {
        Player source = player != null ? player : (mc != null ? mc.player : null);
        if (source == null) {
            return "";
        }
        try {
            Component deathMsg = source.getCombatTracker().getDeathMessage();
            if (deathMsg != null) {
                String text = deathMsg.getString();
                if (text != null) {
                    return text;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static int extractScore(Player player, Minecraft mc) {
        try {
            if (player != null) {
                return player.getScore();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (mc != null && mc.player != null) {
                return mc.player.getScore();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int[] extractVanillaDisabledButtonPixels(Minecraft mc) {
        if (mc == null) {
            return null;
        }
        try {
            if (mc.getResourceManager() == null) {
                return null;
            }
            Optional<Resource> resOpt = mc.getResourceManager().getResource(AbstractWidget.WIDGETS_LOCATION);
            if (resOpt.isEmpty()) {
                return null;
            }
            try (InputStream in = resOpt.get().open();
                 NativeImage image = NativeImage.read(in)) {
                int imgW = image.getWidth();
                int imgH = image.getHeight();
                if (imgW < VANILLA_BTN_W || imgH < VANILLA_DISABLED_BTN_V + VANILLA_BTN_H) {
                    return null;
                }
                int[] argb = new int[VANILLA_BTN_W * VANILLA_BTN_H];
                for (int y = 0; y < VANILLA_BTN_H; ++y) {
                    int srcY = Math.min(imgH - 1, (int) (((long) (VANILLA_DISABLED_BTN_V + y) * imgH) / VANILLA_WIDGETS_BASE_H));
                    for (int x = 0; x < VANILLA_BTN_W; ++x) {
                        int srcX = Math.min(imgW - 1, (int) (((long) (VANILLA_DISABLED_BTN_U + x) * imgW) / VANILLA_WIDGETS_BASE_W));
                        int abgr = image.getPixelRGBA(srcX, srcY);
                        int a = (abgr >>> 24) & 0xFF;
                        int b = (abgr >>> 16) & 0xFF;
                        int g = (abgr >>> 8) & 0xFF;
                        int r = abgr & 0xFF;
                        argb[y * VANILLA_BTN_W + x] = (a << 24) | (r << 16) | (g << 8) | b;
                    }
                }
                return argb;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }
}
