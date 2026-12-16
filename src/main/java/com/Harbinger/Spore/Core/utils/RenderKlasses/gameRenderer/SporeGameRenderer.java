package com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer;

import com.Harbinger.Spore.Core.asmHooks.MinecraftScreenHook;
import com.Harbinger.Spore.Core.utils.KlassPointerUtil;
import com.Harbinger.Spore.Core.utils.RenderKlasses.RendererClasses;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import net.minecraft.*;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.event.ViewportEvent;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

public final class SporeGameRenderer extends GameRenderer implements CrashReportDetail<String> {
    public SporeGameRenderer(Minecraft p_234219_, 
                             ItemInHandRenderer p_234220_, 
                             ResourceManager p_234221_, 
                             RenderBuffers p_234222_) {
        super(p_234219_, p_234220_, p_234221_, p_234222_);
    }
    public void render(float p_109094_, long p_109095_, boolean p_109096_) {
        if (!this.minecraft.isWindowActive() && this.minecraft.options.pauseOnLostFocus && (!(Boolean)this.minecraft.options.touchscreen().get() || !this.minecraft.mouseHandler.isRightPressed())) {
            if (Util.getMillis() - this.lastActiveTime > 500L) {
                this.minecraft.pauseGame(false);
            }
        } else {
            this.lastActiveTime = Util.getMillis();
        }

        if (!this.minecraft.noRender) {
            int i = (int)(this.minecraft.mouseHandler.xpos() * (double)this.minecraft.getWindow().getGuiScaledWidth() / (double)this.minecraft.getWindow().getScreenWidth());
            int j = (int)(this.minecraft.mouseHandler.ypos() * (double)this.minecraft.getWindow().getGuiScaledHeight() / (double)this.minecraft.getWindow().getScreenHeight());
            RenderSystem.viewport(0, 0, this.minecraft.getWindow().getWidth(), this.minecraft.getWindow().getHeight());
            if (p_109096_ && this.minecraft.level != null) {
                this.minecraft.getProfiler().push("level");
                this.renderLevel(p_109094_, p_109095_, new PoseStack());
                this.tryTakeScreenshotIfNeeded();
                this.minecraft.levelRenderer.doEntityOutline();
                if (this.postEffect != null && this.effectActive) {
                    RenderSystem.disableBlend();
                    RenderSystem.disableDepthTest();
                    RenderSystem.resetTextureMatrix();
                    this.postEffect.process(p_109094_);
                }

                this.minecraft.getMainRenderTarget().bindWrite(true);
            }

            Window window = this.minecraft.getWindow();
            RenderSystem.clear(256, Minecraft.ON_OSX);
            Matrix4f matrix4f = (new Matrix4f()).setOrtho(0.0F, (float)((double)window.getWidth() / window.getGuiScale()), (float)((double)window.getHeight() / window.getGuiScale()), 0.0F, 1000.0F, ForgeHooksClient.getGuiFarPlane());
            RenderSystem.setProjectionMatrix(matrix4f, VertexSorting.ORTHOGRAPHIC_Z);
            PoseStack posestack = RenderSystem.getModelViewStack();
            posestack.pushPose();
            posestack.setIdentity();
            posestack.translate(0.0F, 0.0F, (double)(1000.0F - ForgeHooksClient.getGuiFarPlane()));
            RenderSystem.applyModelViewMatrix();
            Lighting.setupFor3DItems();
            GuiGraphics guigraphics = new GuiGraphics(this.minecraft, this.renderBuffers.bufferSource());
            Screen screen = MinecraftScreenHook.INSTANCE.getScreenHook(this.minecraft.screen);
            if (p_109096_ && this.minecraft.level != null) {
                this.minecraft.getProfiler().popPush("gui");
                if (this.minecraft.player != null) {
                    float f = Mth.lerp(p_109094_, this.minecraft.player.oSpinningEffectIntensity, this.minecraft.player.spinningEffectIntensity);
                    float f1 = (this.minecraft.options.screenEffectScale().get()).floatValue();
                    if (f > 0.0F && this.minecraft.player.hasEffect(MobEffects.CONFUSION) && f1 < 1.0F) {
                        this.renderConfusionOverlay(guigraphics, f * (1.0F - f1));
                    }
                }
                if (!this.minecraft.options.hideGui || screen != null) {
                    this.renderItemActivationAnimation(this.minecraft.getWindow().getGuiScaledWidth(), this.minecraft.getWindow().getGuiScaledHeight(), p_109094_);
                    KlassPointerUtil.INSTANCE.replaceClass(this.minecraft.gui, RendererClasses.GUI_CLASS,"",0,0.0f);
                    this.minecraft.gui.render(guigraphics, p_109094_);
                    RenderSystem.clear(256, Minecraft.ON_OSX);
                }

                this.minecraft.getProfiler().pop();
            }

            if (this.minecraft.getOverlay() != null) {
                try {
                    this.minecraft.getOverlay().render(guigraphics, i, j, this.minecraft.getDeltaFrameTime());
                } catch (Throwable throwable2) {
                    CrashReport crashreport = CrashReport.forThrowable(throwable2, "Rendering overlay");
                    CrashReportCategory crashreportcategory = crashreport.addCategory("Overlay render details");
                    crashreportcategory.setDetail("Overlay name", new OverlayNameReport(this.minecraft));
                    throw new ReportedException(crashreport);
                }
            } else if (screen != null) {
                try {
                    ForgeHooksClient.drawScreen(screen, guigraphics, i, j, this.minecraft.getDeltaFrameTime());
                } catch (Throwable throwable1) {
                    CrashReport crashreport1 = CrashReport.forThrowable(throwable1, "Rendering screen");
                    CrashReportCategory crashreportcategory1 = crashreport1.addCategory("Screen render details");
                    crashreportcategory1.setDetail("Screen name", this);
                    crashreportcategory1.setDetail("Mouse location", new MouseLocationCrashReport(i,j,minecraft));
                    crashreportcategory1.setDetail("Screen size", new ScreenSizeCrashReport(this.minecraft));
                    throw new ReportedException(crashreport1);
                }

                try {
                    if (screen != null) {
                        screen.handleDelayedNarration();
                    }
                } catch (Throwable throwable) {
                    CrashReport crashreport2 = CrashReport.forThrowable(throwable, "Narrating screen");
                    CrashReportCategory crashreportcategory2 = crashreport2.addCategory("Screen details");
                    crashreportcategory2.setDetail("Screen name", this);
                    throw new ReportedException(crashreport2);
                }
            }

            this.minecraft.getProfiler().push("toasts");
            this.minecraft.getToasts().render(guigraphics);
            this.minecraft.getProfiler().pop();
            guigraphics.flush();
            posestack.popPose();
            RenderSystem.applyModelViewMatrix();
        }

    }
    public void renderLevel(float p_109090_, long p_109091_, PoseStack p_109092_) {
        this.lightTexture.updateLightTexture(p_109090_);
        if (this.minecraft.getCameraEntity() == null) {
            this.minecraft.setCameraEntity(this.minecraft.player);
        }

        this.pick(p_109090_);
        this.minecraft.getProfiler().push("center");
        boolean flag = this.shouldRenderBlockOutline();
        this.minecraft.getProfiler().popPush("camera");
        Camera camera = this.mainCamera;
        this.renderDistance = (float)(this.minecraft.options.getEffectiveRenderDistance() * 16);
        PoseStack posestack = new PoseStack();
        double d0 = this.getFov(camera, p_109090_, true);
        posestack.mulPoseMatrix(this.getProjectionMatrix(d0));
        this.bobHurt(posestack, p_109090_);
        if (this.minecraft.options.bobView().get()) {
            this.bobView(posestack, p_109090_);
        }

        float f = ((Double)this.minecraft.options.screenEffectScale().get()).floatValue();
        float f1 = Mth.lerp(p_109090_, this.minecraft.player.oSpinningEffectIntensity, this.minecraft.player.spinningEffectIntensity) * f * f;
        if (f1 > 0.0F) {
            int i = this.minecraft.player.hasEffect(MobEffects.CONFUSION) ? 7 : 20;
            float f2 = 5.0F / (f1 * f1 + 5.0F) - f1 * 0.04F;
            f2 *= f2;
            Axis axis = Axis.of(new Vector3f(0.0F, Mth.SQRT_OF_TWO / 2.0F, Mth.SQRT_OF_TWO / 2.0F));
            posestack.mulPose(axis.rotationDegrees(((float)this.tick + p_109090_) * (float)i));
            posestack.scale(1.0F / f2, 1.0F, 1.0F);
            float f3 = -((float)this.tick + p_109090_) * (float)i;
            posestack.mulPose(axis.rotationDegrees(f3));
        }

        Matrix4f matrix4f = posestack.last().pose();
        this.resetProjectionMatrix(matrix4f);
        camera.setup(this.minecraft.level, (this.minecraft.getCameraEntity() == null ? this.minecraft.player : this.minecraft.getCameraEntity()), !this.minecraft.options.getCameraType().isFirstPerson(), this.minecraft.options.getCameraType().isMirrored(), p_109090_);
        ViewportEvent.ComputeCameraAngles cameraSetup = ForgeHooksClient.onCameraSetup(this, camera, p_109090_);
        camera.setAnglesInternal(cameraSetup.getYaw(), cameraSetup.getPitch());
        p_109092_.mulPose(Axis.ZP.rotationDegrees(cameraSetup.getRoll()));
        p_109092_.mulPose(Axis.XP.rotationDegrees(camera.getXRot()));
        p_109092_.mulPose(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));
        Matrix3f matrix3f = (new Matrix3f(p_109092_.last().normal())).invert();
        RenderSystem.setInverseViewRotationMatrix(matrix3f);
        this.minecraft.levelRenderer.prepareCullFrustum(p_109092_, camera.getPosition(), this.getProjectionMatrix(Math.max(d0, (double)this.minecraft.options.fov().get())));
        this.minecraft.levelRenderer.renderLevel(p_109092_, p_109090_, p_109091_, flag, camera, this, this.lightTexture, matrix4f);
        this.minecraft.getProfiler().popPush("forge_render_last");
        ForgeHooksClient.dispatchRenderStage(RenderLevelStageEvent.Stage.AFTER_LEVEL, this.minecraft.levelRenderer, posestack, matrix4f, this.minecraft.levelRenderer.getTicks(), camera, this.minecraft.levelRenderer.getFrustum());
        this.minecraft.getProfiler().popPush("hand");
        if (this.renderHand) {
            RenderSystem.clear(256, Minecraft.ON_OSX);
            this.renderItemInHand(p_109092_, camera, p_109090_);
        }

        this.minecraft.getProfiler().pop();
    }

    @Override
    public String call() throws Exception {
        return MinecraftScreenHook.INSTANCE.getScreenHook(this.minecraft.screen).getClass().getCanonicalName();
    }
}
