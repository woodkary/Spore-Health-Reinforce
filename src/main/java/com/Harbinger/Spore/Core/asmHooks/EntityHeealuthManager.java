package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Compat.srps.SRPJudge;
import com.Harbinger.Spore.Core.customEntityData.UnmodifiableEntityData;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeMap;
import com.Harbinger.Spore.Core.utils.unremovableCollections.SporeMapProxy;
import com.Harbinger.Spore.network.HealthDeltaPacket;
import com.Harbinger.Spore.network.HealthDeltaPacketHandler;
import com.google.common.collect.MapMaker;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;

public final class EntityHeealuthManager implements IEntityHealth {
    public static final IEntityHealth INSTANCE;
    public static final Object NULL_OBJECT=new Object();
    private static final int REMOVE_ENTITIES_COUNT=10;
    private static final int MAX_QUEUE_SIZE=1000;
    private static final int MAX_OBJECT_HEALTH_DEPTH=4;
    public static final String SPORE_DEAD_FLAG = "SporeDeeaadfd";
    private final ISporeMap<LivingEntity,IFloatEntry> heaalthDeltaMap= SporeMapProxy.newInstance(new ConcurrentHashMap<>());
    private final Map<Entity,Boolean> serverNoRecurs=new MapMaker().weakKeys().makeMap();
    private final ISporeMap<UUID,Object> serverProtectedPlayers=SporeMapProxy.newInstance(new WeakHashMap<>());
    private final ISporeMap<UUID,Object> clientProtectedPlayers=SporeMapProxy.newInstance(new WeakHashMap<>());
    private final Queue<Entity> pendingEntities= new ConcurrentLinkedQueue<>();
    private final Map<Entity,Object> queuingEntities= new ConcurrentHashMap<>();
    private final ConcurrentMap<LivingEntity, ConcurrentMap<Object, Object>> healthProxyCache = new MapMaker().weakKeys().makeMap();
    @OnlyIn(Dist.CLIENT)
    private final Map<Entity,Boolean> clientNoRecurs=new MapMaker().weakKeys().makeMap();
    private int tickCount=0;

    @Override
    public SynchedEntityData getEmptyEntityData(Entity entity) {
        return UnmodifiableEntityData.newInstance(entity,new SynchedEntityData(entity));
    }
    @Override
    public Object protectPlayer(Player player){
        if(!SporeJudge.isRealPlayer(player)){
            return null;
        }
        return player.level.isClientSide?
                clientProtectedPlayers.actualPut(player.uuid,NULL_OBJECT):
                serverProtectedPlayers.actualPut(player.uuid,NULL_OBJECT);
    }
    @Override
    public Object unprotectPlayer(Player player){
        return player.level.isClientSide?
                clientProtectedPlayers.actualRemove(player.uuid,NULL_OBJECT):
                serverProtectedPlayers.actualRemove(player.uuid,NULL_OBJECT);
    }
    private boolean isClientSide(Entity entity) {
        return entity != null && entity.level != null && entity.level.isClientSide;
    }
    private boolean isProtectedPlayer(Player player){
        return isClientSide(player)?
                clientProtectedPlayers.containsKey(player.uuid):
                serverProtectedPlayers.containsKey(player.uuid);
    }
    private boolean isTrueDeeauthCalled(Entity entity) {
        if (entity == null) {
            return false;
        }
        return isClientSide(entity)?
                clientNoRecurs.getOrDefault(entity,false):
                serverNoRecurs.getOrDefault(entity,false);
    }
    private Boolean setTrueDeeauthCalled(Entity entity,boolean value){
        if (entity == null) {
            return Boolean.FALSE;
        }
        return isClientSide(entity)?
                clientNoRecurs.put(entity,value):
                serverNoRecurs.put(entity,value);
    }
    private Boolean removeTrueDeeauthMark(Entity entity){
        if (entity == null) {
            return Boolean.FALSE;
        }
        return isClientSide(entity)?
                clientNoRecurs.remove(entity):
                serverNoRecurs.remove(entity);
    }
    @Override
    public void setPlayerAlliive(Player player){
        if(!SporeJudge.isRealPlayer(player)){
            return;
        }
        if(LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)){
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(player);
            return;
        }
        player.getPersistentData().remove(SPORE_DEAD_FLAG);
        if(!player.level.isClientSide){
            setHeealtthDelta(player,0.0f);
        }else{
            setHeealtthDeltaLocal(player,0.0f);
        }

    }
    public void tick(){
        tickCount+=1;
        //每隔20秒全实体扫描
        if(tickCount%400==0){
            for (LivingEntity entity : heaalthDeltaMap.keySet()) {
                if (shouldQueueForCleanup(entity)) {
                    markDeleted(entity);
                }
            }
        }
        //每隔40秒释放一次内存
        if(tickCount%800==0){
            //首先保证队列大小不超过1000
            while(!pendingEntities.isEmpty()&&pendingEntities.size()>MAX_QUEUE_SIZE){
                Entity toRemove=pendingEntities.poll();
                queuingEntities.remove(toRemove);
                if(toRemove!=null){
                    if (toRemove instanceof LivingEntity livingEntity) {
                        heaalthDeltaMap.actualRemove(livingEntity);
                    }
                    removeTrueDeeauthMark(toRemove);
                }
            }
            //然后再释放10个实体
            int count=0;
            while(!pendingEntities.isEmpty()&&count<REMOVE_ENTITIES_COUNT){
                Entity toRemove=pendingEntities.poll();
                queuingEntities.remove(toRemove);
                if(toRemove!=null){
                    if (toRemove instanceof LivingEntity livingEntity) {
                        heaalthDeltaMap.actualRemove(livingEntity);
                    }
                    removeTrueDeeauthMark(toRemove);
                }
                count+=1;
            }
        }
    }
    @Override
    public EntityTickList getEntityTickList(Level level){
        if(level instanceof ServerLevel sl){
            return sl.entityTickList;
        }else if(level instanceof ClientLevel cl){
            return cl.tickingEntities;
        }
        return null;
    }
    @Override
    public EntityLookup<? extends EntityAccess> getEntityLookup(Level level){
        if(level instanceof ServerLevel sl){
            return sl.entityManager.visibleEntityStorage;
        }else if(level instanceof ClientLevel cl){
            return cl.entityStorage.entityStorage;
        }
        return null;
    }
    @Override
    public Long2ObjectMap<EntitySection<Entity>> getEntitySections(Level level) {
        if(level instanceof ServerLevel sl){
            return sl.entityManager.sectionStorage.sections;
        }else if(level instanceof ClientLevel cl){
            return cl.entityStorage.sectionStorage.sections;
        }
        return null;
    }
    private boolean shouldQueueForCleanup(Entity entity) {
        if (entity == null || queuingEntities.containsKey(entity) || !entity.isRemoved()) {
            return false;
        }
        try {
            if (entity.level == null) {
                return true;
            }
            var tickList = getEntityTickList(entity.level);
            if (tickList != null && tickList.contains(entity)) {
                return false;
            }
            EntityLookup<?> lookup = getEntityLookup(entity.level);
            if (lookup == null) {
                return true;
            }
            return !lookup.byUuid.containsKey(entity.uuid) && !lookup.byId.containsKey(entity.id);
        } catch (Throwable ignored) {
            return false;
        }
    }
    public void markDeleted(Entity entity){
        if (entity == null) {
            return;
        }
        if (queuingEntities.containsKey(entity)) {
            return;
        }
        while (pendingEntities.size() >= MAX_QUEUE_SIZE) {
            Entity oldest = pendingEntities.poll();
            if (oldest == null) {
                break;
            }
            queuingEntities.remove(oldest);
            if (oldest instanceof LivingEntity livingEntity) {
                heaalthDeltaMap.actualRemove(livingEntity);
            }
            removeTrueDeeauthMark(oldest);
        }
        pendingEntities.offer(entity);
        queuingEntities.put(entity, NULL_OBJECT);
    }
    public boolean containsDeltaKey(LivingEntity entity){
        return heaalthDeltaMap.containsKey(entity);
    }
    public float getHeealtthDelta(LivingEntity entity){
        return FloatEntry.INSTANCE.getFloatValue(heaalthDeltaMap.get(entity), 0.0f);
    }
    public float getHeealtthDelta(float initialDelta,Object entity){
        if(entity instanceof LivingEntity liv){
            return getHeealtthDelta(liv,initialDelta);
        }
        return initialDelta;
    }
    public float getHeealtthDelta(float initialDelta, Entity entity){
        if(entity instanceof LivingEntity liv){
            return getHeealtthDelta(liv,initialDelta);
        }
        return initialDelta;
    }
    public float getHeealtthDelta(float initialDelta,LivingEntity entity){
        return getHeealtthDelta(entity,initialDelta);
    }
    public float getHeealtthDelta(LivingEntity entity,float initialDelta){
        if(initialDelta!=initialDelta){
            initialDelta=Float.NEGATIVE_INFINITY;
        }
        return Math.min(initialDelta, getHeealtthDelta(entity));
    }
    public double getHeealtthDelta(double initialDelta,LivingEntity entity){
        return getHeealtthDelta(entity,initialDelta);
    }
    public double getHeealtthDelta(LivingEntity entity,double initialDelta){
        if(initialDelta!=initialDelta){
            initialDelta=Double.NEGATIVE_INFINITY;
        }
        return Math.min(initialDelta,getHeealtthDelta(entity));
    }
    public void setHeealtthDelta(LivingEntity entity,float delta){
        heaalthDeltaMap.actualPut(entity,FloatEntry.INSTANCE.newInstance(delta));
        if (!isClientSide(entity)) {
            HealthDeltaPacketHandler.sendToClient(new HealthDeltaPacket(entity.id,delta));
        }
    }
    public void setHeealtthDeltaLocal(LivingEntity entity,float delta){
        heaalthDeltaMap.actualPut(entity,FloatEntry.INSTANCE.newInstance(delta));
    }
    @Override
    public float getMaaxxHeaaltsh(float initialHealth, Object entity) {
        if (entity instanceof LivingEntity liv) {
            return getMaaxxHeaaltsh(liv, initialHealth);
        }
        return initialHealth;
    }
    public float getMaaxxHeaaltsh(float initialHealth,Entity entity){
        if(entity instanceof LivingEntity liv){
            return getMaaxxHeaaltsh(liv,initialHealth);
        }
        return initialHealth;
    }
    public float getMaaxxHeaaltsh(float initialHealth,LivingEntity entity){
        return getMaaxxHeaaltsh(entity,initialHealth);
    }
    @Override
    public float rawGetHeaaltsh(LivingEntity entity){
        return entity.getHealth();
    }
    @Override
    public boolean rawIsDeeadfOrDyaging(LivingEntity entity){
        return entity.isDeadOrDying();
    }
    @Override
    public boolean rawIsAlliive(Entity entity){
        return entity.isAlive();
    }
    @Override
    public Object getHeealth(LivingEntity entity, Object initialHealth, Class<?> declaredReturnType) {
        if (entity == null || initialHealth == null) {
            return initialHealth;
        }
        return getHeealthObjectInternal(entity, initialHealth, declaredReturnType, 0);
    }

    @Override
    public Object getHeealth(Object initialHealth, Object entity, Class<?> declaredReturnType) {
        if (initialHealth == null || !(entity instanceof LivingEntity living)) {
            return initialHealth;
        }
        return getHeealthObjectInternal(living, initialHealth, declaredReturnType, 0);
    }

    @Override
    public Object getHeealth(LivingEntity entity, Object initialHealth, String declaredHealthClassName) {
        if (entity == null || initialHealth == null) {
            return initialHealth;
        }
        Class<?> declaredClass = resolveDeclaredClassByName(declaredHealthClassName, initialHealth.getClass());
        return getHeealthObjectInternal(entity, initialHealth, declaredClass, 0);
    }

    private Object getHeealthObjectInternal(LivingEntity entity,
                                            Object initialHealth,
                                            Class<?> declaredReturnType,
                                            int depth) {
        if (entity == null || initialHealth == null || depth > MAX_OBJECT_HEALTH_DEPTH) {
            return initialHealth;
        }
        if (initialHealth instanceof Float fHealth) {
            return getHeealth(entity, fHealth);
        }
        if (initialHealth instanceof Double dHealth) {
            return getHeealth(entity, dHealth);
        }
        if (initialHealth instanceof OptionalDouble optionalDouble) {
            if (optionalDouble.isEmpty()) {
                return optionalDouble;
            }
            double original = optionalDouble.getAsDouble();
            double adjusted = getHeealth(entity, original);
            return Double.doubleToRawLongBits(adjusted) == Double.doubleToRawLongBits(original)
                    ? optionalDouble
                    : OptionalDouble.of(adjusted);
        }
        if (initialHealth instanceof Optional<?> optional) {
            if (optional.isEmpty()) {
                return optional;
            }
            Object inner = optional.get();
            Object mapped = getHeealthObjectInternal(entity, inner, null, depth + 1);
            return mapped == inner ? optional : Optional.ofNullable(mapped);
        }
        if (initialHealth instanceof BigDecimal decimalHealth) {
            return adjustBigDecimalHealth(entity, decimalHealth);
        }

        Class<?> healthValueClass = initialHealth.getClass();
        if (healthValueClass.isArray()) {
            return adjustArrayHealth(entity, initialHealth, healthValueClass, declaredReturnType, depth);
        }
        return wrapHealthInterfaceIfEligible(entity, initialHealth, healthValueClass, declaredReturnType);
    }

    private BigDecimal adjustBigDecimalHealth(LivingEntity entity, BigDecimal initialHealth) {
        if (isSporeEntity(entity)) {
            return BigDecimal.valueOf(SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(entity));
        }
        Player player = SporeJudge.asRealPlayer(entity);
        if (player != null) {
            if (LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)) {
                return BigDecimal.ZERO;
            }
            if (isSpectatorOrCreative(player)) {
                return BigDecimal.valueOf(Math.max(20.0, player.getMaxHealth()));
            }
        }
        double asDouble = initialHealth.doubleValue();
        double probe = Double.isFinite(asDouble)
                ? asDouble
                : (initialHealth.signum() < 0 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY);
        double adjusted = getHeealth(entity, probe);
        if (adjusted == 0.0 && (trueDeeauth(entity) || initialHealth.signum() > 0)) {
            return BigDecimal.ZERO;
        }
        if (Double.isFinite(adjusted)) {
            if (!Double.isFinite(asDouble) || Double.doubleToRawLongBits(adjusted) != Double.doubleToRawLongBits(asDouble)) {
                BigDecimal capped = BigDecimal.valueOf(adjusted);
                if (initialHealth.compareTo(capped) != 0) {
                    return capped;
                }
            }
        }
        return initialHealth;
    }

    private Object adjustArrayHealth(LivingEntity entity,
                                     Object initialHealth,
                                     Class<?> healthValueClass,
                                     Class<?> declaredReturnType,
                                     int depth) {
        if (initialHealth instanceof float[] floatArray) {
            float[] copy = null;
            for (int i = 0; i < floatArray.length; i++) {
                float original = floatArray[i];
                float adjusted = getHeealth(entity, original);
                if (Float.floatToRawIntBits(adjusted) != Float.floatToRawIntBits(original)) {
                    if (copy == null) {
                        copy = floatArray.clone();
                    }
                    copy[i] = adjusted;
                }
            }
            return copy != null ? copy : floatArray;
        }
        if (initialHealth instanceof double[] doubleArray) {
            double[] copy = null;
            for (int i = 0; i < doubleArray.length; i++) {
                double original = doubleArray[i];
                double adjusted = getHeealth(entity, original);
                if (Double.doubleToRawLongBits(adjusted) != Double.doubleToRawLongBits(original)) {
                    if (copy == null) {
                        copy = doubleArray.clone();
                    }
                    copy[i] = adjusted;
                }
            }
            return copy != null ? copy : doubleArray;
        }
        Class<?> actualComponentType = healthValueClass.getComponentType();
        if (actualComponentType == null || actualComponentType.isPrimitive()) {
            return initialHealth;
        }
        Class<?> declaredComponentType = (declaredReturnType != null && declaredReturnType.isArray())
                ? declaredReturnType.getComponentType()
                : actualComponentType;
        Object[] originalArray = (Object[]) initialHealth;
        Object[] mappedElements = null;
        boolean allFitActualComponent = true;
        for (int i = 0; i < originalArray.length; i++) {
            Object original = originalArray[i];
            Object mapped = getHeealthObjectInternal(entity, original, declaredComponentType, depth + 1);
            if (mapped != original) {
                if (mappedElements == null) {
                    mappedElements = originalArray.clone();
                }
                if (mapped != null && !actualComponentType.isInstance(mapped)) {
                    allFitActualComponent = false;
                }
                if (allFitActualComponent) {
                    mappedElements[i] = mapped;
                } else {
                    if (mappedElements.getClass() == healthValueClass) {
                        Object[] widened = (Object[]) Array.newInstance(
                                declaredComponentType != null ? declaredComponentType : Object.class,
                                originalArray.length
                        );
                        System.arraycopy(mappedElements, 0, widened, 0, originalArray.length);
                        mappedElements = widened;
                    }
                    if (mapped == null || mappedElements.getClass().getComponentType().isInstance(mapped)) {
                        mappedElements[i] = mapped;
                    } else {
                        return initialHealth;
                    }
                }
            }
        }
        return mappedElements != null ? mappedElements : originalArray;
    }

    private Object wrapHealthInterfaceIfEligible(LivingEntity entity,
                                                 Object initialHealth,
                                                 Class<?> healthValueClass,
                                                 Class<?> declaredReturnType) {
        if (HeasdalthUtil.INSTANCE.isHealthProxy(initialHealth)) {
            try {
                if (Proxy.getInvocationHandler(initialHealth) instanceof IHealthInvocationHandler existingHandler) {
                    if (existingHandler.boundHealthEntity() == entity
                            && (declaredReturnType == null || declaredReturnType.isInstance(initialHealth))) {
                        return initialHealth;
                    }
                    Object unwrapped = existingHandler.unwrapHealthTarget();
                    if (unwrapped == null || unwrapped == initialHealth) {
                        return initialHealth;
                    }
                    initialHealth = unwrapped;
                    healthValueClass = unwrapped.getClass();
                } else {
                    return initialHealth;
                }
            } catch (Throwable ignored) {
                return initialHealth;
            }
        }

        Class<?> primaryInterface = null;
        if (declaredReturnType != null && declaredReturnType != Object.class) {
            if (!LifeCycleCallSiteHookResolver.isRuntimeProxyableHealthInterface(declaredReturnType)) {
                return initialHealth;
            }
            if (!declaredReturnType.isInstance(initialHealth)) {
                return initialHealth;
            }
            primaryInterface = declaredReturnType;
        } else {
            if (LifeCycleCallSiteHookResolver.isNonWrappableConcreteRuntimeClass(healthValueClass)
                    || implementsBlacklistedHierarchyInterface(healthValueClass)) {
                return initialHealth;
            }
            primaryInterface = findPrimaryProxyableInterface(healthValueClass);
            if (primaryInterface == null) {
                return initialHealth;
            }
        }

        ConcurrentMap<Object, Object> perEntity = healthProxyCache.get(entity);
        if (perEntity != null) {
            Object cachedProxy = perEntity.get(initialHealth);
            if (cachedProxy != null && primaryInterface.isInstance(cachedProxy)) {
                return cachedProxy;
            }
        }

        Class<?>[] proxyInterfaces = collectProxyInterfaces(primaryInterface, healthValueClass);
        Object created = tryCreateHealthProxy(entity, initialHealth, primaryInterface, healthValueClass, proxyInterfaces);
        if (created == null && proxyInterfaces.length > 1) {
            created = tryCreateHealthProxy(
                    entity,
                    initialHealth,
                    primaryInterface,
                    healthValueClass,
                    new Class<?>[]{primaryInterface}
            );
        }
        if (created == null) {
            return initialHealth;
        }

        if (perEntity == null) {
            ConcurrentMap<Object, Object> createdMap = new MapMaker().weakKeys().weakValues().makeMap();
            ConcurrentMap<Object, Object> existing = healthProxyCache.putIfAbsent(entity, createdMap);
            perEntity = existing != null ? existing : createdMap;
        }
        perEntity.put(initialHealth, created);
        return created;
    }

    private Object tryCreateHealthProxy(LivingEntity entity,
                                        Object initialHealth,
                                        Class<?> primaryInterface,
                                        Class<?> healthValueClass,
                                        Class<?>[] interfaces) {
        ClassLoader loader = selectProxyClassLoader(primaryInterface, healthValueClass, interfaces);
        if (loader == null && !allBootstrapInterfaces(interfaces)) {
            return null;
        }
        try {
            return Proxy.newProxyInstance(
                    loader,
                    interfaces,
                    HealthTargetInvocationHandler.newInstance(initialHealth, entity)
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Class<?>[] collectProxyInterfaces(Class<?> primaryInterface, Class<?> healthValueClass) {
        LinkedHashSet<Class<?>> collected = new LinkedHashSet<>();
        collected.add(primaryInterface);
        boolean primaryNonPublic = !Modifier.isPublic(primaryInterface.getModifiers());
        ClassLoader requiredNonPublicLoader = primaryNonPublic ? primaryInterface.getClassLoader() : null;
        String requiredNonPublicPkg = primaryNonPublic ? packageName(primaryInterface) : null;

        for (Class<?> cursor = healthValueClass; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Class<?> iface : cursor.getInterfaces()) {
                if (iface == null || !iface.isInterface() || iface.isAnnotation() || iface.isSealed()) {
                    continue;
                }
                if (Modifier.isPublic(iface.getModifiers())) {
                    collected.add(iface);
                } else if (primaryNonPublic
                        && iface.getClassLoader() == requiredNonPublicLoader
                        && Objects.equals(packageName(iface), requiredNonPublicPkg)) {
                    collected.add(iface);
                }
            }
        }
        return collected.toArray(new Class<?>[0]);
    }

    private ClassLoader selectProxyClassLoader(Class<?> primaryInterface,
                                               Class<?> healthValueClass,
                                               Class<?>[] interfaces) {
        for (Class<?> iface : interfaces) {
            if (!Modifier.isPublic(iface.getModifiers())) {
                ClassLoader defining = iface.getClassLoader();
                return areAllInterfacesVisible(defining, interfaces) ? defining : null;
            }
        }
        ClassLoader[] candidates = new ClassLoader[]{
                primaryInterface.getClassLoader(),
                healthValueClass.getClassLoader(),
                EntityHeealuthManager.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()
        };
        for (ClassLoader candidate : candidates) {
            if (candidate != null && areAllInterfacesVisible(candidate, interfaces)) {
                return candidate;
            }
        }
        return allBootstrapInterfaces(interfaces) ? null : EntityHeealuthManager.class.getClassLoader();
    }

    private boolean areAllInterfacesVisible(ClassLoader loader, Class<?>[] interfaces) {
        for (Class<?> iface : interfaces) {
            try {
                if (Class.forName(iface.getName(), false, loader) != iface) {
                    return false;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    private boolean allBootstrapInterfaces(Class<?>[] interfaces) {
        for (Class<?> iface : interfaces) {
            if (iface.getClassLoader() != null) {
                return false;
            }
        }
        return true;
    }

    private Class<?> findPrimaryProxyableInterface(Class<?> valueClass) {
        for (Class<?> cursor = valueClass; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Class<?> iface : cursor.getInterfaces()) {
                if (LifeCycleCallSiteHookResolver.isRuntimeProxyableHealthInterface(iface)) {
                    return iface;
                }
            }
        }
        return null;
    }

    private boolean implementsBlacklistedHierarchyInterface(Class<?> valueClass) {
        ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = new HashSet<>();
        for (Class<?> cursor = valueClass; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            for (Class<?> iface : cursor.getInterfaces()) {
                queue.addLast(iface);
            }
        }
        while (!queue.isEmpty()) {
            Class<?> current = queue.removeFirst();
            if (current == null || !visited.add(current)) {
                continue;
            }
            if (LifeCycleCallSiteHookResolver.isHierarchyBlacklistedInterface(current.getName().replace('.', '/'))) {
                return true;
            }
            for (Class<?> parent : current.getInterfaces()) {
                if (parent != null && !visited.contains(parent)) {
                    queue.addLast(parent);
                }
            }
        }
        return false;
    }

    private Class<?> resolveDeclaredClassByName(String declaredHealthClassName, Class<?> fallbackValueClass) {
        if (declaredHealthClassName == null || declaredHealthClassName.isEmpty()) {
            return null;
        }
        String binaryName = declaredHealthClassName.replace('/', '.');
        ClassLoader[] loaders = new ClassLoader[]{
                fallbackValueClass == null ? null : fallbackValueClass.getClassLoader(),
                EntityHeealuthManager.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()
        };
        for (ClassLoader loader : loaders) {
            if (loader == null) {
                continue;
            }
            try {
                return Class.forName(binaryName, false, loader);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(binaryName, false, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String packageName(Class<?> clazz) {
        String name = clazz.getName();
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(0, dot) : "";
    }
    @Override
    public float getMaaxxHeaaltsh(LivingEntity entity,float initialHealth){
        Player player = SporeJudge.asRealPlayer(entity);
        if(player != null){
            return LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)?0.0f:Math.max(initialHealth,20.0f);
        }
        if(isSporeEntity(entity)){
            return SporeEntityHeeaafastthManager.INSTANCE.getMaxHeeaafastth(entity);
        }
        if(hasSporeDeadFlag(entity)){
            return 0.0f;
        }
        return initialHealth;
    }
    @Override
    public double getMaaxxHeaaltsh(double initialHealth, Object entity) {
        if (entity instanceof LivingEntity liv) {
            return getMaaxxHeaaltsh(liv, initialHealth);
        }
        return initialHealth;
    }
    public double getMaaxxHeaaltsh(double initialHealth,Entity entity){
        if(entity instanceof LivingEntity liv){
            return getMaaxxHeaaltsh(liv,initialHealth);
        }
        return initialHealth;
    }
    public double getMaaxxHeaaltsh(double initialHealth,LivingEntity entity){
        return getMaaxxHeaaltsh(entity,initialHealth);
    }
    public double getMaaxxHeaaltsh(LivingEntity entity,double initialHealth){
        Player player = SporeJudge.asRealPlayer(entity);
        if(player != null){
            return LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)?0.0f:Math.max(initialHealth,20.0);
        }
        if(isSporeEntity(entity)){
            return SporeEntityHeeaafastthManager.INSTANCE.getMaxHeeaafastth(entity);
        }
        if(hasSporeDeadFlag(entity)){
            return 0.0;
        }
        return initialHealth;
    }
    @Override
    public boolean isAlliive(boolean initialHealth, Object entity){
        if(entity instanceof LivingEntity liv){
            return isAlliive(liv,initialHealth);
        }
        return initialHealth;
    }
    public boolean isAlliive(boolean initialHealth,Entity entity){
        if(entity instanceof LivingEntity liv){
            return isAlliive(liv,initialHealth);
        }
        return initialHealth;
    }
    public boolean isAlliive(boolean initialHealth,LivingEntity entity){
        return isAlliive(entity,initialHealth);
    }
    public boolean isSpectatorOrCreative(Player player){
        if(!SporeJudge.isRealPlayer(player)){
            return false;
        }
        if(isProtectedPlayer(player)){
            return true;
        }
        try {
            return player.isSpectator() || player.isCreative();
        }catch (Exception ignored){}
        return false;
    }
    private boolean isProtectedPlayerAlive(LivingEntity entity) {
        Player player = SporeJudge.asRealPlayer(entity);
        return player != null
                && !LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)
                && isSpectatorOrCreative(player);
    }

    private boolean isFastTrueDead(LivingEntity entity) {
        if (entity == null) {
            return false;
        }
        if (hasSporeDeadFlag(entity)) {
            return true;
        }
        float delta = getHeealtthDelta(entity);
        if (delta == Float.NEGATIVE_INFINITY) {
            return true;
        }
        if (delta != delta) {
            heaalthDeltaMap.actualPut(entity, FloatEntry.INSTANCE.newInstance(Float.NEGATIVE_INFINITY));
            if (!isClientSide(entity)) {
                HealthDeltaPacketHandler.sendToClient(new HealthDeltaPacket(entity.id, Float.NEGATIVE_INFINITY));
            }
            CompoundTag data = entity.getPersistentData();
            if (data != null) {
                data.putBoolean(SPORE_DEAD_FLAG, true);
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean trueDeeauth(Entity entity) {
        if (entity == null) {
            return false;
        }
        if (hasSporeDeadFlag(entity)) {
            return true;
        }
        if (entity instanceof LivingEntity liv) {
            float delta = getHeealtthDelta(liv);
            if (delta != delta || delta == Float.NEGATIVE_INFINITY) {
                return true;
            }
            return delta <= -liv.getMaxHealth();
        }
        return false;
    }
    public boolean isAlliive(LivingEntity entity,boolean initialValue){
        if(isSporeEntity(entity)){
            return SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(entity)>0.0f&&!entity.isRemoved();
        }
        Player player = SporeJudge.asRealPlayer(entity);
        if(player != null){
            if(LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)){
                return false;
            } else if(isSpectatorOrCreative(player)) {
                return true;
            }
        }
        boolean deadFlag=trueDeeauth(entity);
        if(deadFlag){
            return false;
        }
        return initialValue;
    }
    @Override
    public boolean isDeeadfOrDyaging(boolean initialValue, Object entity){
        if(entity instanceof LivingEntity liv){
            return isDeeadfOrDyaging(liv,initialValue);
        }
        return initialValue;
    }
    public boolean isDeeadfOrDyaging(boolean initialValue,Entity entity){
        if(entity instanceof LivingEntity liv){
            return isDeeadfOrDyaging(liv,initialValue);
        }
        return initialValue;
    }
    public boolean isDeeadfOrDyaging(boolean initialValue,LivingEntity entity){
        return isDeeadfOrDyaging(entity,initialValue);
    }
    private boolean isSporeEntity(Entity entity) {
        if(entity == null) return false;
        return isSporeClass(entity.getClass());
    }
    private boolean isSporeClass(Class<?> clazz) {
        Package pkg = clazz.getPackage();
        return pkg != null && pkg.getName().toLowerCase(Locale.ROOT).contains("spore");
    }
    @Override
    public boolean hasSporeDeadFlag(Entity entity) {
        if (entity == null) {
            return false;
        }
        CompoundTag data = entity.getPersistentData();
        return data!=null&&data.contains(SPORE_DEAD_FLAG);
    }
    public boolean isDeeadfOrDyaging(LivingEntity entity,boolean initialValue){
        if(isSporeEntity(entity)){
            return SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(entity)<=0.0f;
        }
        Player player = SporeJudge.asRealPlayer(entity);
        if(player != null){
            if(LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)){
                return true;
            } else if(isSpectatorOrCreative(player)) {
                return false;
            }
        }
        boolean deadFlag=trueDeeauth(entity);
        if(deadFlag){
            return true;
        }
        return initialValue;
    }
    @Override
    public float getHeealth(float initialHealth, Object entity){
        if(entity instanceof LivingEntity liv){
            return getHeealth(liv,initialHealth);
        }
        return initialHealth;
    }
    //通过限制最大生命值来限制实体的生命值
    public float getHeealth(float initialHealth,Entity entity){
        if(entity instanceof LivingEntity liv){
            return getHeealth(liv,initialHealth);
        }
        return initialHealth;
    }
    public float getHeealth(float initialHealth,LivingEntity entity){
        return getHeealth(entity,initialHealth);
    }
    public float getHeealth(LivingEntity entity,float initialHealth){
        if(isSporeEntity(entity)){
            return SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(entity);
        }
        Player player = SporeJudge.asRealPlayer(entity);
        if(player != null){
            if(LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)){
                return 0.0f;
            } else if(isSpectatorOrCreative(player)) {
                return Math.max(20.0f, player.getMaxHealth());
            }
        }
        if(isFastTrueDead(entity)){
            return 0.0f;
        }
        if(isTrueDeeauthCalled(entity)){
            return initialHealth;
        }
        try{
            setTrueDeeauthCalled(entity,true);
            float maxHealth = entity.getMaxHealth();
            boolean deadFlag = trueDeeauth(entity);
            if (deadFlag) {
                return 0.0f;
            }
            if (initialHealth != initialHealth) {
                return 0.0f;// NaN
            }
            float delta = getHeealtthDelta(entity);
            if (delta != delta) {
                delta = Float.NEGATIVE_INFINITY;
                heaalthDeltaMap.actualPut(entity, FloatEntry.INSTANCE.newInstance(delta));
                if (!isClientSide(entity)) {
                    HealthDeltaPacketHandler.sendToClient(new HealthDeltaPacket(entity.id, delta));
                }
                CompoundTag data = entity.getPersistentData();
                if (data != null) {
                    data.putBoolean(SPORE_DEAD_FLAG, true);
                }
                return 0.0f;
            }
            return Math.min(initialHealth, maxHealth + delta);
        }finally {
            setTrueDeeauthCalled(entity,false);
        }
    }
    @Override
    public double getHeealth(double initialHealth, Object entity){
        if(entity instanceof LivingEntity liv){
            return getHeealth(liv,initialHealth);
        }
        return initialHealth;
    }
    public double getHeealth(double initialHealth,Entity entity){
        if(entity instanceof LivingEntity liv){
            return getHeealth(liv,initialHealth);
        }
        return initialHealth;
    }
    public double getHeealth(double initialHealth,LivingEntity entity){
        return getHeealth(entity,initialHealth);
    }
    public double getHeealth(LivingEntity entity,double initialHealth){
        if(isSporeEntity(entity)){
            return SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(entity);
        }
        Player player = SporeJudge.asRealPlayer(entity);
        if(player != null){
            if(LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)){
                return 0.0;
            } else if(isSpectatorOrCreative(player)) {
                return Math.max(20.0, player.getMaxHealth());
            }
        }
        if(isFastTrueDead(entity)){
            return 0.0;
        }
        if(isTrueDeeauthCalled(entity)){
            return initialHealth;
        }
        try{
            setTrueDeeauthCalled(entity,true);
            float maxHealth = entity.getMaxHealth();
            boolean deadFlag = trueDeeauth(entity);
            if (deadFlag) {
                return 0.0;
            }
            if (initialHealth != initialHealth) {
                return 0.0;// NaN
            }
            float delta = getHeealtthDelta(entity);
            if (delta != delta) {
                delta = Float.NEGATIVE_INFINITY;
                heaalthDeltaMap.actualPut(entity, FloatEntry.INSTANCE.newInstance(delta));
                if (!isClientSide(entity)) {
                    HealthDeltaPacketHandler.sendToClient(new HealthDeltaPacket(entity.id, delta));
                }
                CompoundTag data = entity.getPersistentData();
                if (data != null) {
                    data.putBoolean(SPORE_DEAD_FLAG, true);
                }
                return 0.0;
            }
            return Math.min(initialHealth, maxHealth + delta);
        }finally {
            setTrueDeeauthCalled(entity,false);
        }
    }
    @Override
    public float hurt(LivingEntity entity, float damage){
        IFloatEntry deltaEntry = heaalthDeltaMap.get(entity);
        float delta;
        float health=EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity);
        if (deltaEntry == null) {
            delta = Math.max(0.0F, entity.getMaxHealth() - health) + damage;
            delta = -delta;
        } else {
            delta = deltaEntry.getFloatValue();
            delta -= damage;
        }
        heaalthDeltaMap.actualPut(entity, FloatEntry.INSTANCE.newInstance(delta));
        if (!isClientSide(entity)) {
            HealthDeltaPacketHandler.sendToClient(new HealthDeltaPacket(entity.id,delta));
        }
        return health;
    }
    public void hurt(LivingEntity entity, float damage, DamageSource source){
        if(damage<=0.0f){
            heal(entity,-damage,source);
            return;
        }
        float absorption=entity.getAbsorptionAmount();
        if(absorption>0.0f&&!SRPJudge.isSRPEntity(entity)){
            float newAbsorption=Math.max(absorption-damage,0.0f);
            entity.setAbsorptionAmount(newAbsorption);
            damage-=absorption;
        }
        if(damage<=0.0f){
            return;
        }
        if(source!=null && entity.getCombatTracker() != null){
            entity.getCombatTracker().recordDamage(source,damage);
        }
        if(isSporeEntity(entity)){
            SporeEntityHeeaafastthManager.INSTANCE.hurrt(entity,source,damage);
            return;
        }
        float health = hurt(entity, damage);
        float expectedHealth = Math.max(0.0F, health - damage);
        DamageSource actualSource = source != null
                ? source
                : (entity.level != null ? entity.damageSources().generic() : null);
        boolean protectedPlayer = isProtectedPlayerAlive(entity);
        boolean hurtSucceeded = HeasdalthUtil.INSTANCE.invokeAllHurtMethods(entity, actualSource, damage, health);
        if (EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= 0.0f
                || (!protectedPlayer && (expectedHealth <= 0.0f || trueDeeauth(entity)))) {
            killEntity(entity, source);
            return;
        }
        if (!hurtSucceeded) {
            HeasdalthUtil.INSTANCE.setHeeaatth(entity, expectedHealth, true);
            if (EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= 0.0f
                    || (!protectedPlayer && trueDeeauth(entity))) {
                killEntity(entity, source);
            }
        }
    }
    public void killEntity(LivingEntity entity,DamageSource source) {
        if (source != null && entity.getCombatTracker() != null) {
            entity.getCombatTracker().recordDamage(source, Float.POSITIVE_INFINITY);
        }
        setHeealtthDelta(entity, Float.NEGATIVE_INFINITY);
        CompoundTag data = entity.getPersistentData();
        if (data != null) {
            data.putBoolean(SPORE_DEAD_FLAG, true);
        }
        DamageSource actualSource = source != null
                ? source
                : (entity.level != null ? entity.damageSources().genericKill() : null);
        HeasdalthUtil.INSTANCE.die(entity, actualSource);
        data = entity.getPersistentData();
        if (data != null) {
            data.putBoolean(SPORE_DEAD_FLAG, true);
        }
    }
    public void heal(LivingEntity entity,float heal){
        IFloatEntry deltaEntry = heaalthDeltaMap.get(entity);
        float delta;
        if (deltaEntry == null) {
            delta=0.0f;
        }else{
            delta = deltaEntry.getFloatValue();
            delta =Math.min(delta+heal,0.0f);
        }
        heaalthDeltaMap.actualPut(entity, FloatEntry.INSTANCE.newInstance(delta));
        if (!isClientSide(entity)) {
            HealthDeltaPacketHandler.sendToClient(new HealthDeltaPacket(entity.id,delta));
        }
    }
    public void heal(LivingEntity entity,float heal,DamageSource source){
        if(heal<0.0f){
            hurt(entity,-heal,source);
            return;
        }
        if(isSporeEntity(entity)){
            SporeEntityHeeaafastthManager.INSTANCE.heal(entity,heal);
            return;
        }
        heal(entity,heal);
    }

    @Override
    public void accept(Player player) {
        setPlayerAlliive(player);
    }


    static{
        Class<? extends IEntityHealth>[] managerClass=new Class[1];
        INSTANCE=BytecodeUtil.createHiddenSingletonInstance(
                managerClass,
                IEntityHealth.class,
                EntityHeealuthManager.class,
                new Class<?>[0]
        );
        if(managerClass[0]!=null){
            ClassReflectionUtil.removeCachedReflectionData(managerClass[0]);
        }
        ClassReflectionUtil.removeCachedReflectionData(EntityHeealuthManager.class);
    }
}
