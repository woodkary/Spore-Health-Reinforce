package com.Harbinger.Spore.Core.utils.RenderKlasses;

import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.RenderKlasses.renderCalls.SporeQueue;
import com.mojang.blaze3d.pipeline.RenderCall;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraftforge.event.TickEvent;
import org.objectweb.asm.tree.ClassNode;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;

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
    public static final Class<? extends Gui> GUI_CLASS= (Class<? extends Gui>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.RenderKlasses.gui.SporeGui",
            Minecraft.class
    );
    private static final Class<? extends RenderCall> WRAPPED_RENDER_CALL= (Class<? extends RenderCall>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.RenderKlasses.renderCalls.WrappedRenderCall",
            RenderCall.class
    );
    private static final Constructor<? extends RenderCall> RENDER_CALL_CONSTRUCTOR;
    private static final Class<? extends ConcurrentLinkedQueue<?>> QUEUE_CLASS= (Class<? extends ConcurrentLinkedQueue<?>>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.RenderKlasses.renderCalls.RestrictedConcurrentLinkedQueue"
    );
    private static final Constructor<? extends  ConcurrentLinkedQueue<?>> QUEUE_CONSTRUCTOR_NO_ARG;

    private static final ClassValue<Optional<Class<?>>> wrappers =
            new LoadingClassValue<>(RendererClasses::buildRenderCallWrapper);
    public static void tick(TickEvent.ClientTickEvent event) {
        ClassReflectionUtil.removeCachedReflectionData(RendererClasses.class);
        ClassReflectionUtil.removeCachedReflectionData(GAME_RENDERER_CLASS);
        ClassReflectionUtil.removeCachedReflectionData(LEVEL_RENDERER_CLASS);
        ClassReflectionUtil.removeCachedReflectionData(GUI_CLASS);
        ClassReflectionUtil.removeCachedReflectionData(WRAPPED_RENDER_CALL);
        ClassReflectionUtil.removeCachedReflectionData(QUEUE_CLASS);
    }
    public static void clearRenderRecordingQueue(){
        ConcurrentLinkedQueue<RenderCall> newQueue = (ConcurrentLinkedQueue<RenderCall>) newQueue();
        for (RenderCall renderCall : RenderSystem.recordingQueue) {
            RenderCall wrap = wrap(renderCall);
            if(newQueue instanceof SporeQueue sporeQueue){
                sporeQueue.offes(wrap);
            }else{
                newQueue.offer(wrap);
            }
        }
        RenderSystem.recordingQueue=newQueue;
    }
    private static ConcurrentLinkedQueue<?> newQueue(){
        try{
            return QUEUE_CONSTRUCTOR_NO_ARG.newInstance();
        }catch (Throwable t){
            LogUtil.errorf("failed to new Queue. %s", t.getMessage());
        }
        return new ConcurrentLinkedQueue<>();
    }
    private static RenderCall wrap(RenderCall delegate) {
        Class<? extends RenderCall> delegateClass = delegate.getClass();
        if(delegateClass==WRAPPED_RENDER_CALL||
            delegateClass.getName().contains("SporeAllReturnWrapper")){
            return delegate;
        }
        try {
            if(RENDER_CALL_CONSTRUCTOR!=null) {
                return RENDER_CALL_CONSTRUCTOR.newInstance(delegate);
            }
        } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
            LogUtil.errorf("failed to wrap RenderCall", e.getMessage());
        }
        if(StackTraceUtil.isBadModName(delegateClass.getName())){
            Class<?> wrap=creeateveWrapperHidden(delegateClass);
            if(wrap!=null) {
                KlassPointerUtil.INSTANCE.replaceClass(delegate,wrap,"",0,0.0f);
            }
        }
        return delegate;
    }
    private static Class<?> creeateveWrapperHidden(Class<?> callback){
        if(callback.getName().contains("SporeAllReturnWrapper")) {
            return callback;
        }
        return wrappers.get(callback).orElse(callback);
    }
    private static Optional<Class<?>> buildRenderCallWrapper(Class<?> renderCallClass) {
        try {
            ClassNode node = new ClassNode();
            AllReturnUtil.INSTANCE.ttranssansformNode(node, renderCallClass);
            return Optional.ofNullable(ClassLoaderUtil.INSTANCE.deffineneHiddenClazz(node, renderCallClass));
        } catch (Throwable throwable) {
            LogUtil.errorf("failed to cast class %s: %s", renderCallClass.getName(), throwable.getMessage());
            return Optional.empty();
        }
    }
    private RendererClasses() {}
    static{
        Constructor<? extends RenderCall> constructor;
        try {
            constructor =WRAPPED_RENDER_CALL.getDeclaredConstructor(RenderCall.class);
        } catch (Throwable e) {
            LogUtil.errorf("failed to get hidden constructor for RenderCall, %s", e.getMessage());
            constructor =null;
        }
        RENDER_CALL_CONSTRUCTOR = constructor;
        Constructor<? extends ConcurrentLinkedQueue<?>> queueConstructor;
        try{
            queueConstructor =QUEUE_CLASS.getDeclaredConstructor();
        }catch (Throwable e) {
            LogUtil.errorf("failed to get hidden no args constructor for Queue, %s", e.getMessage());
            queueConstructor =null;
        }
        QUEUE_CONSTRUCTOR_NO_ARG = queueConstructor;
    }

}
