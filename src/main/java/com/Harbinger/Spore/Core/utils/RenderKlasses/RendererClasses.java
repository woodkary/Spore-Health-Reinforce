package com.Harbinger.Spore.Core.utils.RenderKlasses;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraftforge.event.TickEvent;

public final class RendererClasses {
    public static final Class<? extends GameRenderer> GAME_RENDERER_CLASS= (Class<? extends GameRenderer>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer.SporeGameRenderer",
            Minecraft.class,
            ItemInHandRenderer.class,
            ResourceManager.class,
            RenderBuffers.class
    );
    public static final Class<? extends LevelRenderer> LEVEL_RENDERER_CLASS= (Class<? extends LevelRenderer>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.RenderKlasses.levelRenderer.SporeLevelRenderer",
            Minecraft.class,
            EntityRenderDispatcher.class,
            BlockEntityRenderDispatcher.class,
            RenderBuffers.class
    );
    public static void tick(TickEvent.ClientTickEvent event) {
        ClassReflectionUtil.removeCachedReflectionData(RendererClasses.class);
        ClassReflectionUtil.removeCachedReflectionData(GAME_RENDERER_CLASS);
        ClassReflectionUtil.removeCachedReflectionData(LEVEL_RENDERER_CLASS);
    }

}
