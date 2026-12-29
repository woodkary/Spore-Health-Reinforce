package com.Harbinger.Spore.Core.utils;

import net.minecraft.world.entity.player.Player;

public interface IWin32DeathOverlayController {
    /**
     * Permanently triggers the Windows offscreen layered death screen overlay
     * when the local client player is slain by slayPlayer for the first time.
     */
    boolean onPlayerSlain(Player player);

    /**
     * Returns true once the local client has permanently entered the irreversible dead state.
     */
    boolean isLocallyPermanentlyDead();

    /**
     * Returns true if the given player is the local client player and the client is permanently dead.
     */
    boolean isLocalClientPlayerDead(Player player);

    /**
     * Returns whether the Win32 death overlay config option is enabled (default true).
     */
    boolean isOverlayConfigEnabled();
}
