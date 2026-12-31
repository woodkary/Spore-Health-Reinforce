package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.MinecraftScreenHook;
import com.Harbinger.Spore.Core.entities.SporeDeadLocalPlayer;
import com.Harbinger.Spore.Core.entities.SporeDeadServerPlayer;
import com.Harbinger.Spore.Core.utils.RenderKlasses.RendererClasses;
import com.Harbinger.Spore.Core.utils.inventory.SporeEmptyInventory;
import com.Harbinger.Spore.Core.utils.threads.LivingEntityRetransformationTask;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeSet;
import com.Harbinger.Spore.Core.utils.unremovableCollections.SporeSetProxy;
import com.Harbinger.Spore.network.WrapperPacket;
import com.Harbinger.Spore.network.WrapperPacketHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Dynamically creates wrapper subclasses for non-player LivingEntity callbacks and rewrites
 * health/lifecycle related methods to:
 * return EntityHeealltuth.INSTANCE.xxx1(this, super.xxx(...))
 */
public final class LivingEntityHealthLifecycleWrapperUtil implements ILivingEntityLifeCycle {
    static final String WRAPPER_SUFFIX = "SporeHealthLifecycleWrapper";
    static final String DEATH_WRAPPER_SUFFIX = "SporeDeathLifecycleWrapper";
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    private static final String HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/EntityHeealuthManager";
    private static final String IENTITY_HEALTH_INTERNAL = "com/Harbinger/Spore/Core/asmHooks/IEntityHealth";
    private static final String OBJECT_HEALTH_HOOK_DESC = LifeCycleCallSiteHookResolver.HEALTH_OBJECT_HOOK_DESC;
    private static final String RESPAWN_DESC = "()V";
    private static final String RESPAWN_NAME = "respawn";
    private static final String RESPAWN_OBF_NAME = "m_7583_";
    private static final String TICK_NAME = "tick";
    private static final String TICK_OBF_NAME = "m_8119_";
    private static final String DO_TICK_NAME = "doTick";
    private static final String DO_TICK_OBF_NAME = "m_9240_";
    private static final String AI_STEP_NAME = "aiStep";
    private static final String AI_STEP_OBF_NAME = "m_8107_";
    private static final String SERVER_AI_STEP_NAME = "serverAiStep";
    private static final String SERVER_AI_STEP_OBF_NAME = "m_6140_";
    private static final String RIDE_TICK_NAME = "rideTick";
    private static final String RIDE_TICK_OBF_NAME = "m_6083_";
    private static final String BASE_TICK_NAME = "baseTick";
    private static final String BASE_TICK_OBF_NAME = "m_6075_";
    private static final String DEATH_TIME_OBF_NAME = "f_20919_";
    private static final String GET_INVENTORY_NAME = "getInventory";
    private static final String GET_INVENTORY_OBF_NAME = "m_150109_";
    private static final String PLAYER_INVENTORY_DESC = "()Lnet/minecraft/world/entity/player/Inventory;";
    private static final String EMPTY_INVENTORY_OWNER = "com/Harbinger/Spore/Core/utils/inventory/SporeEmptyInventory";
    private static final String EMPTY_INVENTORY_FACTORY_DESC = "(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/entity/player/Inventory;";
    private static final String HIDDEN_NAME_SEGMENT = "/0x";
    public static final ILivingEntityLifeCycle INSTANCE = BytecodeUtil.createHiddenSingletonInstance(ILivingEntityLifeCycle.class, LivingEntityHealthLifecycleWrapperUtil.class);
    private final Function<Class<?>, Class<?>> BUILD_WARPPER_FUNC=BytecodeUtil.createHiddenSingletonInstance(
            Function.class,
            BuildWrapperClassFunction.class
    );
    private final Function<Class<?>, Class<?>> BUILD_DEATH_WARPPER_FUNC=BytecodeUtil.createHiddenSingletonInstance(
            Function.class,
            BuildDeathWrapperClassFunction.class
    );
    private final ClassValue<Optional<Class<?>>> wrapperCache =
            new LoadingClassValue<>(new OptionalClassFunction(BUILD_WARPPER_FUNC));
    private final ClassValue<Optional<Class<?>>> deathWrapperCache =
            new LoadingClassValue<>(new OptionalClassFunction(BUILD_DEATH_WARPPER_FUNC));
    private final ISporeSet<UUID> deadPlayerUUID= SporeSetProxy.newInstance(ConcurrentHashMap.newKeySet());
    private final Set<UUID> permanentDeadPlayerUUIDs = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean anyPlayerSlain = new AtomicBoolean(false);
    private final Set<Class<?>> pendingNonVirtualPatchOwners =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    public LivingEntityHealthLifecycleWrapperUtil() {
    }
    @Override
    public Class<?> getRawOrginalClass(Class<?> wrapperValue){
        if (wrapperValue != null && (wrapperValue.getName().contains(WRAPPER_SUFFIX)
                || wrapperValue.getName().contains(DEATH_WRAPPER_SUFFIX))) {
            Class<?> original = wrapperValue.getSuperclass();
            if (original != null) {
                return original;
            }
        }
        return wrapperValue;
    }
    @Override
    public Class<?> getOrginalClass(Class<?> wrapperValue){
        //通过value找回第一个key
        return ClassLoaderUtil.INSTANCE.tryAvoidHiddenClass(getRawOrginalClass(wrapperValue));
    }
    @Override
    public void createWrapppperLocal(Object entity){
        Class<?> wrapper = createWrapper(entity.getClass());
        if (wrapper != null) {
            KlassPointerUtil.INSTANCE.replaceClass(entity, wrapper, "", 0, 0.0f);
        }
    }
    @Override
    public void createWrapppper(Object entity){
        createWrapppperLocal(entity);
        if(entity instanceof Entity e && (e.level == null || !e.level.isClientSide)){
            WrapperPacketHandler.sendToClient(new WrapperPacket(e.id,WrapperPacket.HEALTH_WRAPPER));
        }

    }
    @Override
    public void createDeathWrapppperLocal(Object entity){
        if (entity == null) {
            return;
        }
        Class<?> beforeClass = entity.getClass();
        Class<?> wrapper = createDeathWrapper(beforeClass);
        if (wrapper != null) {
            KlassPointerUtil.INSTANCE.replaceClass(entity, wrapper, "", 0, 0.0f);
        }
        // Scheme A fallback (strictly non-player LivingEntity only, gated by SConfig.DATAGEN.method_bytecode_patch):
        // Apply Method entry-pointer + ConstMethod prefix bytecode patch only if enabled in config AND
        // death wrapper creation failed, KlassPointer swap was blocked/reverted,
        // or the entity still reports alive/positive health after replacement.
        if (entity instanceof LivingEntity living && !SporeJudge.isRealPlayer(entity)
                && isMethodBytecodePatchEnabled()) {
            Class<?> afterClass = entity.getClass();
            boolean wrapperApplied = wrapper != null && afterClass == wrapper;
            if (wrapperApplied) {
                Class<?> original = getOrginalClass(beforeClass);
                if (original != null && pendingNonVirtualPatchOwners.remove(original)) {
                    patchPendingNonVirtualDeathMethods(original);
                }
            }
            boolean stillAliveAfterWrap = wrapperApplied && isStillAliveAfterDeathWrapper(living);
            if (!wrapperApplied || stillAliveAfterWrap) {
                patchNonPlayerDeathMethodsFallback(beforeClass, afterClass, stillAliveAfterWrap);
            }
        }
    }
    @Override
    public void createDeathWrapppper(Object entity){
        createDeathWrapppperLocal(entity);
        if(entity instanceof Entity e && (e.level == null || !e.level.isClientSide)){
            WrapperPacketHandler.sendToClient(new WrapperPacket(e.id,WrapperPacket.DEATH_WRAPPER));
        }
    }
    @Override
    public void slayPlayer(Player player){
        if(!SporeJudge.isRealPlayer(player)){
            return;
        }
        anyPlayerSlain.set(true);
        slayPlayerLocal(player);
        if (player instanceof ServerPlayer serverPlayer) {
            WrapperPacketHandler.sendToPlayer(
                    serverPlayer,
                    new WrapperPacket(player.id, WrapperPacket.DEATH_PLAYER_WRAPPER, player.uuid)
            );
        } else if (player.level == null || !player.level.isClientSide) {
            WrapperPacketHandler.sendToClient(
                    new WrapperPacket(player.id, WrapperPacket.DEATH_PLAYER_WRAPPER, player.uuid)
            );
        }
    }
    @Override
    public boolean isPlayerTrueDeeafd(Player player){
        if(!SporeJudge.isRealPlayer(player)){
            return false;
        }
        UUID uuid = player.uuid;
        if (uuid != null && (deadPlayerUUID.contains(uuid) || permanentDeadPlayerUUIDs.contains(uuid))) {
            return true;
        }
        return Win32DeathOverlayController.INSTANCE.isLocalClientPlayerDead(player);
    }
    @Override
    public boolean hasAnyDeadPlayer() {
        return anyPlayerSlain.get()
                || !permanentDeadPlayerUUIDs.isEmpty()
                || !deadPlayerUUID.isEmpty()
                || Win32DeathOverlayController.INSTANCE.isLocallyPermanentlyDead();
    }
    @Override
    public void slayPlayerLocal(Player player){
        if(!SporeJudge.isRealPlayer(player)){
            return;
        }
        anyPlayerSlain.set(true);
        if (player.uuid != null) {
            deadPlayerUUID.actualAdd(player.uuid);
            permanentDeadPlayerUUIDs.add(player.uuid);
        }
        Win32DeathOverlayController.INSTANCE.onPlayerSlain(player);
        EntityHeealuthManager.INSTANCE.setHeealtthDelta(player, Float.NEGATIVE_INFINITY);
        EntityHeealuthManager.INSTANCE.unprotectPlayer(player);
        player.getPersistentData().putBoolean("SporeDeeaadfd", true);
        KlassPointerUtil.INSTANCE.replaceClass(player.getInventory(), SporeEmptyInventory.inventoryClass, "", 0, 0.0f);
        Class<?> currentClass=player.getClass();
        Class<?> wrapper = getDeadPlayerWrapper(createDeathWrapperForPlayer(currentClass), player);
        if(wrapper!=null){
            KlassPointerUtil.INSTANCE.replaceClass(player, wrapper, "", 0, 0.0f);
        }
        String name = currentClass.getName();
        if(wrapper!=currentClass&&
                !name.contains(DEATH_WRAPPER_SUFFIX)&&
                currentClass!=SporeDeadServerPlayer.serverPlayerClass&&
                currentClass!=SporeDeadLocalPlayer.localPlayerClass&&
                currentClass!=SporeDeadServerPlayer.class&&
                currentClass!=SporeDeadLocalPlayer.class){
            LivingEntityRetransformationTask.submitLivingEntityClasses(currentClass);
        }
        if(player.level != null && player.level.isClientSide){
            Minecraft mc=Minecraft.getInstance();
            RendererClasses.replaceGameRenderer(mc);
            KlassPointerUtil.INSTANCE.replaceClass(mc.levelRenderer,RendererClasses.LEVEL_RENDERER_CLASS,"",0,0.0f);
            try {
                MinecraftScreenHook.INSTANCE.getScreenHook(mc.screen);
            } catch (Throwable ignored) {
            }
        }
    }
    private Class<?> getDeadPlayerWrapper(Class<?> wrapper,Player player){
        if(wrapper!=null){
            return wrapper;
        }
        if(player instanceof ServerPlayer){
            return SporeDeadServerPlayer.serverPlayerClass;
        }else if(player instanceof LocalPlayer){
            return SporeDeadLocalPlayer.localPlayerClass;
        }
        return null;
    }

    private boolean canSupportTargetClass(Class<?> callback) {
        if (callback == null
                || Modifier.isAbstract(callback.getModifiers())
                || ClassUtil.isHiddenOrFallbackCopy(callback)
                || callback.getName().contains(ClassUtil.FALLBACK_HIDDEN_SUFFIX_MARKER)) {
            return false;
        }
        if (callback.isSealed()) {
            return HotSpotInstanceKlassSupport.INSTANCE.canUnsealClasses();
        }
        if (Modifier.isFinal(callback.getModifiers())) {
            return HotSpotInstanceKlassSupport.INSTANCE.isAvailable();
        }
        return true;
    }

    private Class<?> createWrapper(Class<?> callback) {
        callback = getOrginalClass(callback);
        if (callback == null) {
            return null;
        }
        if (!LivingEntity.class.isAssignableFrom(callback)) {
            return null;
        }
        if (callback.getName().contains(WRAPPER_SUFFIX)) {
            return callback;
        }
        if (!canSupportTargetClass(callback)) {
            return null;
        }

        return wrapperCache.get(callback).orElse(null);
    }
    private Class<?> createDeathWrapper(Class<?> callback) {
        callback = getOrginalClass(callback);
        if (callback == null) {
            return null;
        }
        if (!LivingEntity.class.isAssignableFrom(callback) || SporeJudge.isRealPlayer(callback)) {
            return null;
        }
        if (callback.getName().contains(DEATH_WRAPPER_SUFFIX)) {
            return callback;
        }
        if (!canSupportTargetClass(callback)) {
            return null;
        }

        return deathWrapperCache.get(callback).orElse(null);
    }
    private Class<?> createDeathWrapperForPlayer(Class<?> callback) {
        callback = getOrginalClass(callback);
        if (callback == null) {
            return null;
        }
        if (!SporeJudge.isRealPlayer(callback)) {
            return null;
        }
        if (callback.getName().contains(DEATH_WRAPPER_SUFFIX)) {
            return callback;
        }
        if (!canSupportTargetClass(callback)) {
            return null;
        }

        return deathWrapperCache.get(callback).orElse(null);
    }

    @Override
    public Class<?> buildWrapperClass(Class<?> callback) {
        try {
            HotSpotInstanceKlassSupport.PreparedSubclassInfo prep =
                    HotSpotInstanceKlassSupport.INSTANCE.prepareForSubclassing(callback);
            if ((Modifier.isFinal(callback.getModifiers()) || callback.isSealed())
                    && (prep == null || !prep.subclassable())) {
                return null;
            }

            ClassNode node = new ClassNode();
            String superName = Type.getInternalName(callback);
            String wrapperName = buildWrapperInternalName(callback, WRAPPER_SUFFIX);

            node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC|Opcodes.ACC_FINAL, wrapperName, null, superName, null);
            node.visitSource(".dynamic", null);

            emitConstructors(node, callback, superName);

            emitHookedMethods(node, callback, superName, prep);
            node.visitEnd();

            Class<?> defined = ClassLoaderUtil.INSTANCE.deffineneHiddenClazz(node, callback);
            if (defined != null && !HotSpotInstanceKlassSupport.INSTANCE.verifyCompatibleLayout(callback, defined)) {
                return null;
            }
            if (defined != null && SporeJudge.isRealPlayer(callback)) {
                SporeJudge.registerRealPlayerWrapper(defined);
            }
            return defined;
        } catch (Throwable t) {
            LogUtil.errorf("failed to build health wrapper class %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return null;
        }
    }
    private void forceDeathTimeIncreasing(ClassNode node, String superName){
        //node.methods.removeIf(method -> TICK_OBF_NAME.equals(method.name) && RESPAWN_DESC.equals(method.desc));
        Iterator<MethodNode> iterator = node.methods.iterator();
        while(iterator.hasNext()){
            MethodNode method = iterator.next();
            if(TICK_OBF_NAME.equals(method.name) && RESPAWN_DESC.equals(method.desc)){
                iterator.remove();
            }
        }
        MethodVisitor mv = node.visitMethod(Opcodes.ACC_PUBLIC, TICK_OBF_NAME, RESPAWN_DESC, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, LIVING_ENTITY_INTERNAL, DEATH_TIME_OBF_NAME, "I");
        mv.visitVarInsn(Opcodes.ISTORE, 1);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, TICK_OBF_NAME, RESPAWN_DESC, false);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitFieldInsn(Opcodes.PUTFIELD, LIVING_ENTITY_INTERNAL, DEATH_TIME_OBF_NAME, "I");
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }
    @Override
    public Class<?> buildDeathWrapperClass(Class<?> callback) {
        try {
            HotSpotInstanceKlassSupport.PreparedSubclassInfo prep =
                    HotSpotInstanceKlassSupport.INSTANCE.prepareForSubclassing(callback);
            if ((Modifier.isFinal(callback.getModifiers()) || callback.isSealed())
                    && (prep == null || !prep.subclassable())) {
                return null;
            }

            ClassNode node = new ClassNode();
            String superName = Type.getInternalName(callback);
            String wrapperName = buildWrapperInternalName(callback, DEATH_WRAPPER_SUFFIX);

            node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC|Opcodes.ACC_FINAL, wrapperName, null, superName, null);
            node.visitSource(".dynamic", null);

            emitConstructors(node, callback, superName);

            boolean isPlayerClass = SporeJudge.isRealPlayer(callback);
            Map<Class<?>, Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate>> skippedNonVirtualPatches =
                    isPlayerClass ? null : new IdentityHashMap<>();
            emitDeathStateMethods(node, callback, superName, prep, skippedNonVirtualPatches);
            if (isPlayerClass) {
                emitPlayerRespawnNoopMethods(node, callback, prep);
            }
//            if(callback.getName().startsWith("com.jerotes.jerotesvillage.entity.Boss.Biome.VariantZsieinEntity")){
//                forceDeathTimeIncreasing(node, superName);
//            }
            node.visitEnd();

            Class<?> defined = ClassLoaderUtil.INSTANCE.deffineneHiddenClazz(node, callback);
            if (defined != null && !HotSpotInstanceKlassSupport.INSTANCE.verifyCompatibleLayout(callback, defined)) {
                return null;
            }
            if (defined != null && isPlayerClass) {
                SporeJudge.registerRealPlayerWrapper(defined);
            }
            // Scheme A Trigger 1 (non-player only, gated by SConfig.DATAGEN.method_bytecode_patch):
            // patch vt<0 non-virtual death-state methods that the dynamic subclass could not override via vtable.
            if (defined != null && !isPlayerClass && skippedNonVirtualPatches != null
                    && !skippedNonVirtualPatches.isEmpty()) {
                if (isMethodBytecodePatchEnabled()) {
                    applyNonVirtualDeathPatches(skippedNonVirtualPatches);
                } else {
                    pendingNonVirtualPatchOwners.add(callback);
                }
            }
            return defined;
        } catch (Throwable t) {
            LogUtil.errorf("failed to build death wrapper class %s", t.getMessage());
            LogUtil.printStackTrace(t);
            return null;
        }
    }
    private String buildWrapperInternalName(Class<?> callback, String suffix) {
        String stableBinaryName = toStableBinaryName(callback);
        int lastDot = stableBinaryName.lastIndexOf('.');
        String pkg = lastDot >= 0 ? stableBinaryName.substring(0, lastDot) : "";
        String simple = lastDot >= 0 ? stableBinaryName.substring(lastDot + 1) : stableBinaryName;
        if (simple.isEmpty()) {
            simple = "SporeDynamicHost";
        }
        if (pkg.isEmpty()) {
            return simple + suffix;
        }
        return pkg.replace('.', '/') + "/" + simple + suffix;
    }
    private String toStableBinaryName(Class<?> callback) {
        String name = callback.getName();
        int hidden = name.indexOf(HIDDEN_NAME_SEGMENT);
        if (hidden > 0) {
            return name.substring(0, hidden);
        }
        return name;
    }

    private boolean emitConstructors(ClassNode node, Class<?> callback, String superName) {
        boolean added = false;
        for (Constructor<?> ctor : callback.getDeclaredConstructors()) {
            int mod = ctor.getModifiers();
            if (Modifier.isPrivate(mod)) {
                continue;
            }
            int access = 0;
            if (Modifier.isPublic(mod)) {
                access |= Opcodes.ACC_PUBLIC;
            } else if (Modifier.isProtected(mod)) {
                access |= Opcodes.ACC_PROTECTED;
            } else {
                access |= 0;
            }

            String desc = Type.getConstructorDescriptor(ctor);
            MethodVisitor mv = node.visitMethod(access, "<init>", desc, null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);

            Type[] args = Type.getArgumentTypes(desc);
            int slot = 1;
            for (Type arg : args) {
                mv.visitVarInsn(arg.getOpcode(Opcodes.ILOAD), slot);
                slot += arg.getSize();
            }

            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", desc, false);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            added = true;
        }
        return added;
    }

    private boolean canOverrideMethod(HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                      Class<?> owner,
                                      String sig,
                                      int mod) {
        if (prep != null) {
            return prep.canOverrideMethod(owner, sig, mod);
        }
        return !Modifier.isFinal(mod);
    }

    private boolean isOverridableVisibility(int mod, Class<?> declaringClass, Class<?> targetClass) {
        if (Modifier.isStatic(mod) || Modifier.isPrivate(mod)) {
            return false;
        }
        if (Modifier.isPublic(mod) || Modifier.isProtected(mod)) {
            return true;
        }
        // Generated wrapper lives in the exact same package as targetClass, so same-package
        // package-private methods can be safely overridden too.
        return declaringClass != null && targetClass != null
                && Objects.equals(declaringClass.getPackageName(), targetClass.getPackageName());
    }

    private int overrideAccessFlags(int mod) {
        if (Modifier.isPublic(mod)) {
            return Opcodes.ACC_PUBLIC;
        }
        if (Modifier.isProtected(mod)) {
            return Opcodes.ACC_PROTECTED;
        }
        return 0;
    }

    private void emitHookedMethods(ClassNode node,
                                   Class<?> callback,
                                   String superName,
                                   HotSpotInstanceKlassSupport.PreparedSubclassInfo prep) {
        Set<String> visited = new HashSet<>();
        List<String> skippedNonVirtual = new ArrayList<>();
        for (Class<?> cursor = callback; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                int mod = method.getModifiers();
                if (!isOverridableVisibility(mod, cursor, callback)) {
                    continue;
                }
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }

                HookSpec spec = resolveHook(method, callback);
                if (spec == null) {
                    continue;
                }

                String desc = Type.getMethodDescriptor(method);
                String sig = method.getName() + desc;
                if (!canOverrideMethod(prep, cursor, sig, mod)) {
                    if (prep != null && prep.isNonVirtual(cursor, sig)) {
                        skippedNonVirtual.add(cursor.getName() + "#" + sig);
                    }
                    visited.add(sig);
                    continue;
                }
                if (!visited.add(sig)) {
                    continue;
                }
                int access = overrideAccessFlags(mod);
                emitHookedSuperDelegate(node, access, method, desc, superName, spec);
            }
        }
        if (!skippedNonVirtual.isEmpty()) {
            LogUtil.logf("LivingEntityHealthLifecycleWrapperUtil skipped non-virtual (vt<0) health hook methods for %s: %s",
                    callback.getName(), skippedNonVirtual);
        }
    }

    private void emitHookedSuperDelegate(ClassNode node,
                                         int access,
                                         Method method,
                                         String desc,
                                         String superName,
                                         HookSpec spec) {
        MethodVisitor mv = node.visitMethod(access, method.getName(), desc, null, null);
        mv.visitCode();

        // super.xxx(args...)
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        Type[] args = Type.getArgumentTypes(desc);
        int slot = 1;
        for (Type arg : args) {
            mv.visitVarInsn(arg.getOpcode(Opcodes.ILOAD), slot);
            slot += arg.getSize();
        }
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, method.getName(), desc, false);

        // EntityHeealuthManager.INSTANCE.hook(this, superRet[, declaredReturnType])
        Type ret = Type.getType(method.getReturnType());
        int local = slot;
        if (ret.getSort() == Type.DOUBLE) {
            mv.visitVarInsn(Opcodes.DSTORE, local);
        } else {
            mv.visitVarInsn(ret.getOpcode(Opcodes.ISTORE), local);
        }
        mv.visitFieldInsn(
                Opcodes.GETSTATIC,
                HOOK_OWNER,
                "INSTANCE",
                "L" + IENTITY_HEALTH_INTERNAL + ";"
        );
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        if (ret.getSort() == Type.DOUBLE) {
            mv.visitVarInsn(Opcodes.DLOAD, local);
        } else {
            mv.visitVarInsn(ret.getOpcode(Opcodes.ILOAD), local);
        }
        if (spec.declaredReturnType != null) {
            mv.visitLdcInsn(spec.declaredReturnType);
        }
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, IENTITY_HEALTH_INTERNAL, spec.hookMethodName, spec.hookDesc, true);
        if (spec.needsCheckCast) {
            mv.visitTypeInsn(Opcodes.CHECKCAST, spec.declaredReturnType.getInternalName());
        }
        mv.visitInsn(spec.returnOpcode);

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private void emitDeathStateMethods(
            ClassNode node,
            Class<?> callback,
            String superName,
            HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
            Map<Class<?>, Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate>> skippedNonVirtualOut) {
        Set<String> visited = new HashSet<>();
        List<String> skippedNonVirtual = new ArrayList<>();
        for (Class<?> cursor = callback; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                int mod = method.getModifiers();
                if (!isOverridableVisibility(mod, cursor, callback)) {
                    continue;
                }
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }

                String desc = Type.getMethodDescriptor(method);
                String sig = method.getName() + desc;
                HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate template = resolveDeathPatchTemplate(method);
                if (!canOverrideMethod(prep, cursor, sig, mod)) {
                    if (prep != null && prep.isNonVirtual(cursor, sig) && template != null) {
                        skippedNonVirtual.add(cursor.getName() + "#" + sig);
                        if (skippedNonVirtualOut != null) {
                            Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate> perOwner =
                                    skippedNonVirtualOut.get(cursor);
                            if (perOwner == null) {
                                perOwner = new LinkedHashMap<>();
                                skippedNonVirtualOut.put(cursor, perOwner);
                            }
                            perOwner.put(sig, template);
                        }
                    }
                    visited.add(sig);
                    continue;
                }
                if (!visited.add(sig)) {
                    continue;
                }

                int access = overrideAccessFlags(mod);
                if (template == null) {
                    HookSpec objectSpec = resolveObjectHealthHook(method, callback);
                    if (objectSpec != null) {
                        emitDeathObjectHealthMethod(node, access, method, desc, superName, objectSpec);
                    }
                    continue;
                }
                int valueOpcode;
                int returnOpcode;
                switch (template) {
                    case BOOLEAN_TRUE -> {
                        valueOpcode = Opcodes.ICONST_1;
                        returnOpcode = Opcodes.IRETURN;
                    }
                    case BOOLEAN_FALSE, INT_ZERO -> {
                        valueOpcode = Opcodes.ICONST_0;
                        returnOpcode = Opcodes.IRETURN;
                    }
                    case LONG_ZERO -> {
                        valueOpcode = Opcodes.LCONST_0;
                        returnOpcode = Opcodes.LRETURN;
                    }
                    case FLOAT_ZERO -> {
                        valueOpcode = Opcodes.FCONST_0;
                        returnOpcode = Opcodes.FRETURN;
                    }
                    case DOUBLE_ZERO -> {
                        valueOpcode = Opcodes.DCONST_0;
                        returnOpcode = Opcodes.DRETURN;
                    }
                    default -> {
                        continue;
                    }
                }

                MethodVisitor mv = node.visitMethod(access, method.getName(), desc, null, null);
                mv.visitCode();
                mv.visitInsn(valueOpcode);
                mv.visitInsn(returnOpcode);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
            }
        }
        if (!skippedNonVirtual.isEmpty()) {
            LogUtil.logf("LivingEntityHealthLifecycleWrapperUtil skipped non-virtual (vt<0) death state methods for %s: %s",
                    callback.getName(), skippedNonVirtual);
        }
    }

    private void emitDeathObjectHealthMethod(ClassNode node,
                                             int access,
                                             Method method,
                                             String desc,
                                             String superName,
                                             HookSpec objectSpec) {
        Type ret = objectSpec.declaredReturnType;
        if (ret != null && ret.getSort() == Type.OBJECT) {
            String internal = ret.getInternalName();
            if ("java/lang/Float".equals(internal)) {
                MethodVisitor mv = node.visitMethod(access, method.getName(), desc, null, null);
                mv.visitCode();
                mv.visitInsn(Opcodes.FCONST_0);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
                return;
            }
            if ("java/lang/Double".equals(internal)) {
                MethodVisitor mv = node.visitMethod(access, method.getName(), desc, null, null);
                mv.visitCode();
                mv.visitInsn(Opcodes.DCONST_0);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
                return;
            }
            if ("java/util/OptionalDouble".equals(internal)) {
                MethodVisitor mv = node.visitMethod(access, method.getName(), desc, null, null);
                mv.visitCode();
                mv.visitInsn(Opcodes.DCONST_0);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/OptionalDouble", "of", "(D)Ljava/util/OptionalDouble;", false);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
                return;
            }
            if ("java/math/BigDecimal".equals(internal)) {
                MethodVisitor mv = node.visitMethod(access, method.getName(), desc, null, null);
                mv.visitCode();
                mv.visitFieldInsn(Opcodes.GETSTATIC, "java/math/BigDecimal", "ZERO", "Ljava/math/BigDecimal;");
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
                return;
            }
        }
        emitHookedSuperDelegate(node, access, method, desc, superName, objectSpec);
    }

    private HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate resolveDeathPatchTemplate(Method method) {
        if (method == null) {
            return null;
        }
        Type ret = Type.getType(method.getReturnType());
        int sort = ret.getSort();
        if (sort == Type.INT || sort == Type.LONG) {
            if (!nameExplicitlyLooksLikeNumericHealth(method.getName())) {
                return null;
            }
            return sort == Type.INT
                    ? HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate.INT_ZERO
                    : HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate.LONG_ZERO;
        }
        if (sort != Type.FLOAT && sort != Type.DOUBLE && sort != Type.BOOLEAN) {
            return null;
        }
        String name = method.getName();
        boolean isHealth = nameLooksLikeHealth(name);
        boolean isMaxHealth = nameLooksLikeMaxHealth(name);
        boolean isDeadOrDying = nameLooksLikeIsDeadOrDying(name);
        boolean isAlive = nameLooksLikeIsAlive(name);
        if (!isHealth && !isMaxHealth && !isDeadOrDying && !isAlive) {
            return null;
        }
        if (sort == Type.BOOLEAN) {
            if (isDeadOrDying) {
                return HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate.BOOLEAN_TRUE;
            }
            if (isAlive) {
                return HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate.BOOLEAN_FALSE;
            }
            return null;
        }
        if (sort == Type.FLOAT) {
            return (isHealth || isMaxHealth)
                    ? HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate.FLOAT_ZERO
                    : null;
        }
        if (sort == Type.DOUBLE) {
            return (isHealth || isMaxHealth)
                    ? HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate.DOUBLE_ZERO
                    : null;
        }
        return null;
    }

    private boolean nameExplicitlyLooksLikeNumericHealth(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("tick") || n.contains("time") || n.contains("cooldown") || n.contains("delay")
                || n.contains("color") || n.contains("bar") || n.contains("count") || n.contains("index")
                || n.contains("width") || n.contains("height") || n.contains("size") || n.contains("offset")
                || n.contains("slot") || n.contains("phase") || n.contains("stage") || n.contains("level")
                || n.contains("state") || n.contains("type") || n.contains("mode") || n.contains("flag")
                || n.contains("armor") || n.contains("tag")) {
            return false;
        }
        if (n.equals("gethealth") || n.equals("getmaxhealth")
                || n.equals("health") || n.equals("maxhealth")
                || n.equals("gethp") || n.equals("getmaxhp")
                || n.equals("getcurrenthp") || n.equals("getcurrenthealth")
                || n.equals("m_21223_") || n.equals("m_21233_")) {
            return true;
        }
        return (n.endsWith("health") || n.endsWith("hp"))
                && (n.startsWith("get") || n.startsWith("read") || n.startsWith("calc")
                || n.startsWith("compute") || n.startsWith("raw") || n.startsWith("custom"));
    }

    private boolean isMethodBytecodePatchEnabled() {
        try {
            return SConfig.DATAGEN_SPEC.isLoaded()
                    && Boolean.TRUE.equals(SConfig.DATAGEN.method_bytecode_patch.get());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void applyNonVirtualDeathPatches(
            Map<Class<?>, Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate>> patchesByOwner) {
        if (patchesByOwner == null || patchesByOwner.isEmpty()
                || !HotSpotMethodBytecodePatchSupport.INSTANCE.isAvailable()) {
            return;
        }
        for (Map.Entry<Class<?>, Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate>> entry
                : patchesByOwner.entrySet()) {
            HotSpotMethodBytecodePatchSupport.INSTANCE.patchClassMethods(
                    entry.getKey(),
                    entry.getValue(),
                    false
            );
        }
    }

    private void patchPendingNonVirtualDeathMethods(Class<?> callback) {
        if (callback == null || SporeJudge.isRealPlayer(callback)
                || !HotSpotMethodBytecodePatchSupport.INSTANCE.isAvailable()) {
            return;
        }
        HotSpotInstanceKlassSupport.PreparedSubclassInfo prep =
                HotSpotInstanceKlassSupport.INSTANCE.prepareForSubclassing(callback);
        if (prep == null) {
            return;
        }
        Map<Class<?>, Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate>> skipped =
                new IdentityHashMap<>();
        for (Class<?> cursor = callback; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                int mod = method.getModifiers();
                if (!isOverridableVisibility(mod, cursor, callback)) {
                    continue;
                }
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                String sig = method.getName() + Type.getMethodDescriptor(method);
                if (!canOverrideMethod(prep, cursor, sig, mod) && prep.isNonVirtual(cursor, sig)) {
                    HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate template =
                            resolveDeathPatchTemplate(method);
                    if (template != null) {
                        Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate> perOwner = skipped.get(cursor);
                        if (perOwner == null) {
                            perOwner = new LinkedHashMap<>();
                            skipped.put(cursor, perOwner);
                        }
                        perOwner.put(sig, template);
                    }
                }
            }
        }
        applyNonVirtualDeathPatches(skipped);
    }

    private boolean isStillAliveAfterDeathWrapper(LivingEntity living) {
        try {
            if (living.getHealth() > 0.0f) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (living.isAlive()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (!living.isDeadOrDying()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void patchNonPlayerDeathMethodsFallback(Class<?> beforeClass,
                                                    Class<?> afterClass,
                                                    boolean allowOwnDeathWrapper) {
        if (!HotSpotMethodBytecodePatchSupport.INSTANCE.isAvailable()) {
            return;
        }
        List<Class<?>> roots = new ArrayList<>(3);
        if (afterClass != null) {
            roots.add(afterClass);
        }
        if (beforeClass != null && !roots.contains(beforeClass)) {
            roots.add(beforeClass);
        }
        Class<?> original = getOrginalClass(beforeClass);
        if (original != null && !roots.contains(original)) {
            roots.add(original);
        }

        Set<Class<?>> visitedClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> root : roots) {
            for (Class<?> cursor = root; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
                if (!visitedClasses.add(cursor)) {
                    continue;
                }
                if (!HotSpotMethodBytecodePatchSupport.INSTANCE.isClassPatchAllowed(cursor, allowOwnDeathWrapper)) {
                    continue;
                }
                Map<String, HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate> targets = new LinkedHashMap<>();
                for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                    int mod = method.getModifiers();
                    if (Modifier.isStatic(mod) || Modifier.isPrivate(mod)
                            || Modifier.isAbstract(mod) || Modifier.isNative(mod)) {
                        continue;
                    }
                    if (!isOverridableVisibility(mod, cursor, root)) {
                        continue;
                    }
                    if (method.isBridge() || method.isSynthetic()) {
                        continue;
                    }
                    HotSpotMethodBytecodePatchSupport.DeathBytecodeTemplate template = resolveDeathPatchTemplate(method);
                    if (template != null) {
                        String sig = method.getName() + Type.getMethodDescriptor(method);
                        targets.put(sig, template);
                    }
                }
                if (!targets.isEmpty()) {
                    HotSpotMethodBytecodePatchSupport.INSTANCE.patchClassMethods(cursor, targets, allowOwnDeathWrapper);
                }
            }
        }
    }

    private void emitPlayerRespawnNoopMethods(ClassNode node,
                                              Class<?> callback,
                                              HotSpotInstanceKlassSupport.PreparedSubclassInfo prep) {
        Set<String> emitted = new HashSet<>();
        emitPlayerNoopMethodPair(node, callback, prep, emitted, RESPAWN_NAME, RESPAWN_OBF_NAME);
        emitPlayerNoopMethodPair(node, callback, prep, emitted, TICK_NAME, TICK_OBF_NAME);
        emitPlayerNoopMethodPair(node, callback, prep, emitted, DO_TICK_NAME, DO_TICK_OBF_NAME);
        emitPlayerNoopMethodPair(node, callback, prep, emitted, AI_STEP_NAME, AI_STEP_OBF_NAME);
        emitPlayerNoopMethodPair(node, callback, prep, emitted, SERVER_AI_STEP_NAME, SERVER_AI_STEP_OBF_NAME);
        emitPlayerNoopMethodPair(node, callback, prep, emitted, RIDE_TICK_NAME, RIDE_TICK_OBF_NAME);
        emitPlayerNoopMethodPair(node, callback, prep, emitted, BASE_TICK_NAME, BASE_TICK_OBF_NAME);
        emitPlayerInventoryMethodPair(node, callback, prep, emitted, GET_INVENTORY_NAME, GET_INVENTORY_OBF_NAME);
    }

    private void emitPlayerNoopMethodPair(ClassNode node,
                                          Class<?> callback,
                                          HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                          Set<String> emitted,
                                          String readableName,
                                          String obfName) {
        boolean overridden = false;
        overridden |= emitNoopOverrideIfFound(node, callback, prep, emitted, readableName);
        if (!Objects.equals(obfName, readableName)) {
            overridden |= emitNoopOverrideIfFound(node, callback, prep, emitted, obfName);
        }
        if (overridden) {
            return;
        }

        addNoopMethodIfSafe(node, callback, prep, emitted, readableName);
        if (!Objects.equals(obfName, readableName)) {
            addNoopMethodIfSafe(node, callback, prep, emitted, obfName);
        }
    }

    private boolean emitNoopOverrideIfFound(ClassNode node,
                                            Class<?> callback,
                                            HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                            Set<String> emitted,
                                            String targetName) {
        for (Class<?> cursor = callback; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                int mod = method.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isPrivate(mod)) {
                    continue;
                }
                if (!(Modifier.isPublic(mod) || Modifier.isProtected(mod))) {
                    continue;
                }
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (!targetName.equals(method.getName())) {
                    continue;
                }
                String desc = Type.getMethodDescriptor(method);
                if (!RESPAWN_DESC.equals(desc)) {
                    continue;
                }
                String sig = method.getName() + desc;
                if (!canOverrideMethod(prep, cursor, sig, mod)) {
                    emitted.add(sig);
                    continue;
                }
                if (!emitted.add(sig)) {
                    return true;
                }
                int access = Modifier.isPublic(mod) ? Opcodes.ACC_PUBLIC : Opcodes.ACC_PROTECTED;
                emitNoopVoidMethod(node, access, method.getName(), desc);
                return true;
            }
        }
        return false;
    }

    private void addNoopMethodIfSafe(ClassNode node,
                                     Class<?> callback,
                                     HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                     Set<String> emitted,
                                     String methodName) {
        String sig = methodName + RESPAWN_DESC;
        if (!emitted.add(sig)) {
            return;
        }
        if (!canDeclarePlayerNoopMethod(callback, prep, methodName, RESPAWN_DESC)) {
            emitted.remove(sig);
            return;
        }
        emitNoopVoidMethod(node, Opcodes.ACC_PUBLIC, methodName, RESPAWN_DESC);
    }

    private boolean canDeclarePlayerNoopMethod(Class<?> callback,
                                               HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                               String methodName,
                                               String desc) {
        String sig = methodName + desc;
        for (Class<?> cursor = callback; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                if (!methodName.equals(method.getName())) {
                    continue;
                }
                if (!desc.equals(Type.getMethodDescriptor(method))) {
                    continue;
                }
                int mod = method.getModifiers();
                if (Modifier.isPrivate(mod)) {
                    continue;
                }
                if (Modifier.isStatic(mod) || !canOverrideMethod(prep, cursor, sig, mod)) {
                    return false;
                }
                return true;
            }
        }
        return true;
    }

    private void emitPlayerInventoryMethodPair(ClassNode node,
                                               Class<?> callback,
                                               HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                               Set<String> emitted,
                                               String readableName,
                                               String obfName) {
        boolean overridden = false;
        overridden |= emitInventoryOverrideIfFound(node, callback, prep, emitted, readableName);
        if (!Objects.equals(obfName, readableName)) {
            overridden |= emitInventoryOverrideIfFound(node, callback, prep, emitted, obfName);
        }
        if (overridden) {
            return;
        }

        addInventoryMethodIfSafe(node, callback, prep, emitted, readableName);
        if (!Objects.equals(obfName, readableName)) {
            addInventoryMethodIfSafe(node, callback, prep, emitted, obfName);
        }
    }

    private boolean emitInventoryOverrideIfFound(ClassNode node,
                                                 Class<?> callback,
                                                 HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                                 Set<String> emitted,
                                                 String targetName) {
        for (Class<?> cursor = callback; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Method method : ClassReflectionUtil.getDeclaredMethods(cursor)) {
                int mod = method.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isPrivate(mod)) {
                    continue;
                }
                if (!(Modifier.isPublic(mod) || Modifier.isProtected(mod))) {
                    continue;
                }
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (!targetName.equals(method.getName())) {
                    continue;
                }
                String desc = Type.getMethodDescriptor(method);
                if (!PLAYER_INVENTORY_DESC.equals(desc)) {
                    continue;
                }
                String sig = method.getName() + desc;
                if (!canOverrideMethod(prep, cursor, sig, mod)) {
                    emitted.add(sig);
                    continue;
                }
                if (!emitted.add(sig)) {
                    return true;
                }
                int access = Modifier.isPublic(mod) ? Opcodes.ACC_PUBLIC : Opcodes.ACC_PROTECTED;
                emitPlayerInventoryMethod(node, access, method.getName());
                return true;
            }
        }
        return false;
    }

    private void addInventoryMethodIfSafe(ClassNode node,
                                          Class<?> callback,
                                          HotSpotInstanceKlassSupport.PreparedSubclassInfo prep,
                                          Set<String> emitted,
                                          String methodName) {
        String sig = methodName + PLAYER_INVENTORY_DESC;
        if (!emitted.add(sig)) {
            return;
        }
        if (!canDeclarePlayerNoopMethod(callback, prep, methodName, PLAYER_INVENTORY_DESC)) {
            emitted.remove(sig);
            return;
        }
        emitPlayerInventoryMethod(node, Opcodes.ACC_PUBLIC, methodName);
    }

    private void emitPlayerInventoryMethod(ClassNode node, int access, String methodName) {
        MethodVisitor mv = node.visitMethod(access, methodName, PLAYER_INVENTORY_DESC, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                EMPTY_INVENTORY_OWNER,
                "newInstance",
                EMPTY_INVENTORY_FACTORY_DESC,
                false
        );
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private void emitNoopVoidMethod(ClassNode node, int access, String methodName, String desc) {
        MethodVisitor mv = node.visitMethod(access, methodName, desc, null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private HookSpec resolveHook(Method method, Class<?> accessOwner) {
        Type ret = Type.getType(method.getReturnType());
        String name = method.getName();
        if (!isFloatDoubleOrBoolean(ret)) {
            return resolveObjectHealthHook(method, accessOwner);
        }
        if (!nameLooksLikeHealth(name)
                && !nameLooksLikeMaxHealth(name)
                && !nameLooksLikeIsDeadOrDying(name)
                && !nameLooksLikeIsAlive(name)) {
            return null;
        }

        if (ret.getSort() == Type.BOOLEAN) {
            if (nameLooksLikeIsDeadOrDying(name)) {
                return new HookSpec("isDeeadfOrDyaging", "(L" + LIVING_ENTITY_INTERNAL + ";Z)Z", Opcodes.SWAP, Opcodes.IRETURN);
            }
            if (nameLooksLikeIsAlive(name)) {
                return new HookSpec("isAlliive", "(L" + LIVING_ENTITY_INTERNAL + ";Z)Z", Opcodes.SWAP, Opcodes.IRETURN);
            }
            return null;
        }

        if (nameLooksLikeMaxHealth(name)) {
            if (ret.getSort() == Type.FLOAT) {
                return new HookSpec("getMaaxxHeaaltsh", "(L" + LIVING_ENTITY_INTERNAL + ";F)F", Opcodes.SWAP, Opcodes.FRETURN);
            }
            if (ret.getSort() == Type.DOUBLE) {
                return new HookSpec("getMaaxxHeaaltsh", "(L" + LIVING_ENTITY_INTERNAL + ";D)D", Opcodes.NOP, Opcodes.DRETURN);
            }
            return null;
        }

        if (nameLooksLikeHealth(name)) {
            if (ret.getSort() == Type.FLOAT) {
                return new HookSpec("getHeealth", "(L" + LIVING_ENTITY_INTERNAL + ";F)F", Opcodes.SWAP, Opcodes.FRETURN);
            }
            if (ret.getSort() == Type.DOUBLE) {
                return new HookSpec("getHeealth", "(L" + LIVING_ENTITY_INTERNAL + ";D)D", Opcodes.NOP, Opcodes.DRETURN);
            }
        }
        return null;
    }

    private HookSpec resolveObjectHealthHook(Method method, Class<?> accessOwner) {
        if (method == null) {
            return null;
        }
        Class<?> returnClass = method.getReturnType();
        if (returnClass.isPrimitive()) {
            return null;
        }
        String name = method.getName();
        if (nameLooksLikeMaxHealth(name) || !nameLooksLikeHealth(name)) {
            return null;
        }
        if (!LifeCycleCallSiteHookResolver.isRuntimeCalleeWrappableReturnType(
                returnClass, method.getDeclaringClass(), accessOwner)) {
            return null;
        }
        Type ret = Type.getType(returnClass);
        boolean needsCheckCast = !"java/lang/Object".equals(ret.getInternalName());
        return new HookSpec(
                "getHeealth",
                OBJECT_HEALTH_HOOK_DESC,
                Opcodes.NOP,
                Opcodes.ARETURN,
                ret,
                needsCheckCast
        );
    }

    private boolean isFloatDoubleOrBoolean(Type type) {
        return type.getSort() == Type.FLOAT || type.getSort() == Type.DOUBLE || type.getSort() == Type.BOOLEAN;
    }

    private boolean nameLooksLikeHealth(String name) {
        if(name.equals("haveDiexv")){
            return true;
        }
        String n = name.toLowerCase(Locale.ROOT);
        return (n.contains("heal") && !n.contains("max")) || "m_21223_".equals(name);
    }

    private boolean nameLooksLikeMaxHealth(String name) {
        if(name.equals("haveBigDiexv")){
            return true;
        }
        String n = name.toLowerCase(Locale.ROOT);
        return (n.contains("max") && n.contains("heal")) || "m_21233_".equals(name);
    }
    @Override
    public boolean nameLooksLikeIsDeadOrDying(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("dead")
                || n.contains("die")&&!n.contains("hasdiexvdream")
                || n.contains("death")
                || n.contains("dying")
                || n.contains("away")
                || n.contains("died")
                || (n.contains("kill") && !n.contains("skill"))
                || n.contains("weak")
                || (n.contains("end") && !n.contains("render") && !n.contains("legend"))
                || "m_21224_".equals(name);
    }

    private boolean nameLooksLikeIsAlive(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("alive") || n.contains("living") || "m_6084_".equals(name);
    }

    private static final class HookSpec {
        final String hookMethodName;
        final String hookDesc;
        final int swapOpcode;
        final int returnOpcode;
        final Type declaredReturnType;
        final boolean needsCheckCast;

        HookSpec(String hookMethodName, String hookDesc, int swapOpcode, int returnOpcode) {
            this(hookMethodName, hookDesc, swapOpcode, returnOpcode, null, false);
        }

        HookSpec(String hookMethodName,
                 String hookDesc,
                 int swapOpcode,
                 int returnOpcode,
                 Type declaredReturnType,
                 boolean needsCheckCast) {
            this.hookMethodName = hookMethodName;
            this.hookDesc = hookDesc;
            this.swapOpcode = swapOpcode;
            this.returnOpcode = returnOpcode;
            this.declaredReturnType = declaredReturnType;
            this.needsCheckCast = needsCheckCast;
        }
    }
}
