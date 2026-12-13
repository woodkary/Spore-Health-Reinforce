package com.Harbinger.Spore.Core.utils.RenderKlasses.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.GuiOverlayManager;
import net.minecraftforge.client.gui.overlay.IGuiOverlay;
import net.minecraftforge.client.gui.overlay.NamedGuiOverlay;
import net.minecraftforge.common.MinecraftForge;

public final class SporeGui extends ForgeGui {
    public SporeGui(Minecraft p_232355_) {
        super(p_232355_);
    }
    public void render(GuiGraphics guiGraphics, float partialTick) {
        this.screenWidth = this.minecraft.getWindow().getGuiScaledWidth();
        this.screenHeight = this.minecraft.getWindow().getGuiScaledHeight();
        this.rightHeight = 39;
        this.leftHeight = 39;
        this.font = this.minecraft.font;
        this.random.setSeed((long)this.tickCount * 312871L);
        for (NamedGuiOverlay entry : GuiOverlayManager.getOverlays()) {
            try {
                IGuiOverlay overlay = entry.overlay();

                overlay.render(this, guiGraphics, partialTick, this.screenWidth, this.screenHeight);
            } catch (Exception e) {
                LOGGER.error("Error rendering overlay '{}'", entry.id(), e);
            }
        }
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        //MinecraftForge.EVENT_BUS.post(new RenderGuiEvent.Post(this.minecraft.getWindow(), guiGraphics, partialTick));
    }
    public boolean pre(NamedGuiOverlay overlay, GuiGraphics guiGraphics) {
        return false;
    }
    public void post(NamedGuiOverlay overlay, GuiGraphics guiGraphics) {

    }
}
