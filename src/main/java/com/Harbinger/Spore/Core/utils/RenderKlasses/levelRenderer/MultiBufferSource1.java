package com.Harbinger.Spore.Core.utils.RenderKlasses.levelRenderer;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

public final class MultiBufferSource1 implements MultiBufferSource {
    private final MultiBufferSource.BufferSource multibuffersource$buffersource;
    private final VertexConsumer vertexconsumer;

    public MultiBufferSource1(BufferSource multibuffersource$buffersource, VertexConsumer vertexconsumer) {
        this.multibuffersource$buffersource = multibuffersource$buffersource;
        this.vertexconsumer = vertexconsumer;
    }

    @Override
    public VertexConsumer getBuffer(RenderType renderType) {
        VertexConsumer vertexconsumer3 = multibuffersource$buffersource.getBuffer(renderType);
        return renderType.affectsCrumbling() ? VertexMultiConsumer.create(vertexconsumer, vertexconsumer3) : vertexconsumer3;
    };
}
