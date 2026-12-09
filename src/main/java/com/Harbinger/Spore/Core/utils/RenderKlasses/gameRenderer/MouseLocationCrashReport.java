package com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer;

import net.minecraft.CrashReportDetail;
import net.minecraft.client.Minecraft;

import java.util.Locale;

public final class MouseLocationCrashReport implements CrashReportDetail<String> {
    private final int i;
    private final int j;
    private final Minecraft minecraft;

    public MouseLocationCrashReport(int i, int j, Minecraft minecraft) {
        this.i = i;
        this.j = j;
        this.minecraft = minecraft;
    }

    @Override
    public String call() throws Exception {
        return String.format(Locale.ROOT, "Scaled: (%d, %d). Absolute: (%f, %f)", i, j, this.minecraft.mouseHandler.xpos(), this.minecraft.mouseHandler.ypos());
    }
}
