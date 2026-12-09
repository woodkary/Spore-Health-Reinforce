package com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer;

import net.minecraft.CrashReportDetail;
import net.minecraft.client.Minecraft;

public final class OverlayNameReport implements CrashReportDetail<String> {
    private final Minecraft minecraft;

    public OverlayNameReport(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    @Override
    public String call() throws Exception {
        return this.minecraft.getOverlay().getClass().getCanonicalName();
    }
}
