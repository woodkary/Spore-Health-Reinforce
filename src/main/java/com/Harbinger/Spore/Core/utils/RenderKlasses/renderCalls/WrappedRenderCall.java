package com.Harbinger.Spore.Core.utils.RenderKlasses.renderCalls;

import com.Harbinger.Spore.Core.utils.StackTraceUtil;
import com.mojang.blaze3d.pipeline.RenderCall;

public final class WrappedRenderCall implements RenderCall {
    private final RenderCall delegate;
    private final boolean stop;
    public WrappedRenderCall(RenderCall delegate) {
        this.delegate = delegate;
        this.stop= StackTraceUtil.isBadModName(delegate.getClass().getName());
    }

    @Override
    public void execute() {
        if(stop) return;
        delegate.execute();
    }
}
