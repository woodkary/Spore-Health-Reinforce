package com.Harbinger.Spore.Core.utils.RenderKlasses.levelRenderer;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.FogRenderer;

public final class RenderSky implements Runnable {
    private final Camera p_109604_;
    private final float f;
    private final boolean flag1;
    private final float p_109601_;

    public RenderSky(Camera p109604, float f, boolean flag1, float p109601) {
        p_109604_ = p109604;
        this.f = f;
        this.flag1 = flag1;
        p_109601_ = p109601;
    }

    @Override
    public void run() {
        FogRenderer.setupFog(p_109604_, FogRenderer.FogMode.FOG_SKY, f, flag1, p_109601_);
    }
}
