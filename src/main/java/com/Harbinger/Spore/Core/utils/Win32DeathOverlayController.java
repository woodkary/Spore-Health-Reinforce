package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Client.Win32DeathOverlayClientCapture;
import com.Harbinger.Spore.Core.SConfig;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-way irreversible controller for the Windows offscreen GDI layered death screen.
 * Triggered on the first execution of LivingEntityHealthLifecycleWrapperUtil.slayPlayer
 * for the local client player. Once armed, stays latched for the entire process lifetime.
 */
public final class Win32DeathOverlayController implements IWin32DeathOverlayController {
    public static final IWin32DeathOverlayController INSTANCE;

    private final AtomicBoolean localPermanentDeathLatched = new AtomicBoolean(false);
    private final AtomicBoolean overlayArmed = new AtomicBoolean(false);

    public Win32DeathOverlayController() {
    }

    @Override
    public boolean isLocallyPermanentlyDead() {
        return localPermanentDeathLatched.get() || Win32DeathOverlayBridge.isPermanentDeathArmed();
    }

    @Override
    public boolean isLocalClientPlayerDead(Player player) {
        if (player == null || !isLocallyPermanentlyDead() || !isPhysicalClient()) {
            return false;
        }
        try {
            return Win32DeathOverlayClientCapture.isLocalClientPlayer(player);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean isOverlayConfigEnabled() {
        try {
            if (SConfig.DATAGEN_SPEC != null && SConfig.DATAGEN_SPEC.isLoaded()) {
                return Boolean.TRUE.equals(SConfig.DATAGEN.win32_death_overlay.get());
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    @Override
    public boolean onPlayerSlain(Player player) {
        if (player == null || !isPhysicalClient()) {
            return false;
        }
        try {
            if (!Win32DeathOverlayClientCapture.isLocalClientPlayer(player)) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }

        // Permanently mark local player dead for the remainder of the process lifetime.
        localPermanentDeathLatched.set(true);

        if (!isOverlayConfigEnabled() || !Win32DeathOverlayBridge.isWindows()) {
            return false;
        }
        if (overlayArmed.get() || Win32DeathOverlayBridge.isPermanentDeathArmed()) {
            overlayArmed.set(true);
            return true;
        }
        if (!overlayArmed.compareAndSet(false, true)) {
            return true;
        }

        try {
            boolean armed = Win32DeathOverlayClientCapture.captureAndArm(player);
            if (!armed) {
                // Allow a subsequent retry if DLL/window was not ready yet on first call.
                overlayArmed.set(false);
            }
            return armed;
        } catch (Throwable t) {
            overlayArmed.set(false);
            LogUtil.errorf("Failed to trigger Win32 death overlay: %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return false;
        }
    }

    private static boolean isPhysicalClient() {
        try {
            return FMLEnvironment.dist == Dist.CLIENT;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static {
        if (ClassUtil.isHiddenOrFallbackCopy(Win32DeathOverlayController.class)) {
            INSTANCE = new Win32DeathOverlayController();
        } else {
            @SuppressWarnings("unchecked")
            Class<? extends IWin32DeathOverlayController>[] holder =
                    (Class<? extends IWin32DeathOverlayController>[]) new Class<?>[1];
            INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
                    holder,
                    IWin32DeathOverlayController.class,
                    Win32DeathOverlayController.class,
                    new Class<?>[0]
            );
            if (holder[0] != null) {
                ClassReflectionUtil.removeCachedReflectionData(holder[0]);
            }
            ClassReflectionUtil.removeCachedReflectionData(Win32DeathOverlayController.class);
        }
    }
}
