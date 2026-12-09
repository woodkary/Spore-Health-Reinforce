package com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer;

import net.minecraft.CrashReportDetail;
import net.minecraft.client.Minecraft;

import java.util.Locale;

public final class ScreenSizeCrashReport implements CrashReportDetail<String> {
    private final Minecraft minecraft;

    public ScreenSizeCrashReport(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    @Override
    public String call() throws Exception {
        return String.format(Locale.ROOT, "Scaled: (%d, %d). Absolute: (%d, %d). Scale factor of %f", this.minecraft.getWindow().getGuiScaledWidth(), this.minecraft.getWindow().getGuiScaledHeight(), this.minecraft.getWindow().getWidth(), this.minecraft.getWindow().getHeight(), this.minecraft.getWindow().getGuiScale());
    }
}
