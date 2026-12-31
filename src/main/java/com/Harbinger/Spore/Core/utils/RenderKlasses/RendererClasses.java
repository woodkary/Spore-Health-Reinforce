package com.Harbinger.Spore.Core.utils.RenderKlasses;

import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer.ISporeGameRenderer;
import com.Harbinger.Spore.Core.utils.RenderKlasses.gameRenderer.SporeGameRenderer2;
import com.Harbinger.Spore.Core.utils.RenderKlasses.renderCalls.SporeQueue;
import com.mojang.blaze3d.pipeline.RenderCall;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.model.geom.EntityModelSet;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraftforge.event.TickEvent;
import org.objectweb.asm.tree.ClassNode;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.Map;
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
    private static final Constructor<? extends GameRenderer> GAME_RENDERER_CONSTRUCTOR;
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
    public static final Class<? extends EntityRenderDispatcher> ENTITY_RENDER_DISPATCHER_CLASS= (Class<? extends EntityRenderDispatcher>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.RenderKlasses.entityRenderDispatcher.SporeEntityRenderDispatcher",
            Minecraft.class, TextureManager.class, ItemRenderer.class, BlockRenderDispatcher.class, Font.class, Options.class, EntityModelSet.class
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
    public static void replaceGameRenderer(Minecraft minecraft){
        ClassReflectionUtil.removeCachedReflectionData(GameRenderer.class);
        ClassReflectionUtil.removeCachedReflectionData(Minecraft.class);
        if (minecraft == null) {
            return;
        }

        GameRenderer gameRenderer = minecraft.gameRenderer;
        if (gameRenderer == null ||gameRenderer instanceof ISporeGameRenderer) {
            return;
        }
        if (gameRenderer.itemInHandRenderer == null || minecraft.getResourceManager() == null || minecraft.renderBuffers() == null) {
            return;
        }

        if (gameRenderer.blitShader == null) {
            return;
        }
        GameRenderer newGameRenderer;
        try {
            newGameRenderer = GAME_RENDERER_CONSTRUCTOR.newInstance(
                    minecraft, gameRenderer.itemInHandRenderer, minecraft.getResourceManager(), minecraft.renderBuffers()
            );
        }catch (Throwable throwable){
            LogUtil.errorf("failed to new Hidden Renderer,fallback to normal %s", throwable.getMessage());
            newGameRenderer= new SporeGameRenderer2(
                    minecraft, gameRenderer.itemInHandRenderer, minecraft.getResourceManager(), minecraft.renderBuffers()
            );
        }
        for(Field field : ClassReflectionUtil.getDeclaredFields(GameRenderer.class)) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            if(Map.class.isAssignableFrom(field.getType())&&
                    ClassUtil.getFieldValue(field,gameRenderer) instanceof Map map &&
                    ClassUtil.getFieldValue(field,newGameRenderer) instanceof Map map2) {
                map2.putAll(map);
                continue;
            }
            Object oldValue=ClassUtil.getFieldValue(field, gameRenderer);
            if(oldValue==null){
                continue;
            }
            ClassUtil.setFieldValue(field,newGameRenderer,oldValue);
        }
        if (writeGameRendererField(minecraft, newGameRenderer)) {
            LogUtil.log("replace Minecraft.gameRenderer successfully");
        }else{
            LogUtil.error("failed to replace Minecraft.gameRenderer.");
        }
    }
    private static boolean writeGameRendererField(Minecraft minecraft, GameRenderer gameRenderer2) {
        Field field = null;

        for(Field field2 : ClassReflectionUtil.getDeclaredFields(Minecraft.class)) {
            if (!Modifier.isStatic(field2.getModifiers()) && ("gameRenderer".equals(field2.getName()) ||"f_91063_".equals(field2.getName())|| GameRenderer.class.isAssignableFrom(field2.getType()))) {
                field = field2;
                break;
            }
        }

        if (field == null) {
            LogUtil.errorf("failed to find Minecraft.gameRenderer field");
            return false;
        }
        ClassUtil.setFieldValue(field,minecraft,gameRenderer2);
        return minecraft.gameRenderer == gameRenderer2;
    }
    private RendererClasses() {}
    static{
        Constructor<? extends GameRenderer> gameRendererConstructor;
        try{
            gameRendererConstructor=GAME_RENDERER_CLASS.getDeclaredConstructor(
                    Minecraft.class,
                    ItemInHandRenderer.class,
                    ResourceManager.class,
                    RenderBuffers.class
            );
        } catch (Throwable e) {
            LogUtil.errorf("failed to initialize GameRenderer class: %s", e.getMessage());
            gameRendererConstructor=null;
        }
        GAME_RENDERER_CONSTRUCTOR=gameRendererConstructor;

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
