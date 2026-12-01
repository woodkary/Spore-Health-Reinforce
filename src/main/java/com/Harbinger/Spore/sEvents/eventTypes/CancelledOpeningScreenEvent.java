package com.Harbinger.Spore.sEvents.eventTypes;

import net.minecraft.client.gui.screens.Screen;
import net.minecraftforge.client.event.ScreenEvent;
import org.jetbrains.annotations.Nullable;

public final class CancelledOpeningScreenEvent extends ScreenEvent.Opening {
    public CancelledOpeningScreenEvent(@Nullable Screen currentScreen, Screen screen) {
        super(currentScreen, screen);
    }

    @Override
    public boolean isCanceled() {
        return true;
    }

    @Override
    public void setCanceled(boolean cancel) {
        super.setCanceled(true);
    }
}
