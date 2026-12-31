package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityHealthTransformerBootstrap;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.customEntityData.IUnmodifiableData;
import com.Harbinger.Spore.Core.customEntityData.UnmodifiableEntityData;
import com.Harbinger.Spore.Core.entityStorages.ICustomEntityData;
import com.Harbinger.Spore.Core.utils.attack.SporeAttackUtil;
import com.Harbinger.Spore.Core.utils.threads.LivingEntityRetransformationTask;
import com.Harbinger.Spore.Core.utils.threads.TickableLivingRetransformManager;
import com.Harbinger.Spore.Core.utils.wrappedMethod.IWrappedMethod;
import com.Harbinger.Spore.Core.utils.wrappedMethod.WrappedMethod;
import com.Harbinger.Spore.Sentities.BaseEntities.IFakeDataHealthEntity;
import com.Harbinger.Spore.Sentities.Hyper.Hevoker;
import com.Harbinger.Spore.network.HealthDataPacket;
import com.Harbinger.Spore.network.HealthPacketHandler;
import com.Harbinger.Spore.network.UnmodifiableDataPacket;
import com.Harbinger.Spore.network.UnmodifiableDataPacketHandler;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingDeathEvent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.*;

public final class HeasdalthUtil implements IHeasdalthUtil, IHeasdalthClassValueLoader {
    private static final String DAMAGE_SOURCE_CLASS_NAME = "net.minecraft.world.damagesource.DamageSource";
    public static final IHeasdalthUtil INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IHeasdalthUtil.class,
            HeasdalthUtil.class
    );

    private final ClassValue<List<Field>> allHealthFields =
            new LoadingClassValue<>(new HeasdalthAllHealthFieldsFunction(this));
    private final ClassValue<List<IWrappedMethod>> allSetHealthMethods =
            new LoadingClassValue<>(new HeasdalthAllSetHealthMethodsFunction(this));
    private final ClassValue<List<Field>> allSubFields =
            new LoadingClassValue<>(new HeasdalthAllSubFieldsFunction(this));
    private final ClassValue<List<IWrappedMethod>> tickDeathMethods =
            new LoadingClassValue<>(new HeasdalthTickDeathMethodsFunction(this));
    private final ClassValue<List<Field>> tickDeathFields =
            new LoadingClassValue<>(new HeasdalthTickDeathFieldsFunction(this));
    private final ClassValue<Map<EntityDataAccessor<?>, String>> accessorNameCache =
            new LoadingClassValue<>(new HeasdalthAccessorNamesFunction(this));
    private final ClassValue<List<IWrappedMethod>> allHurtMethods =
            new LoadingClassValue<>(new HeasdalthAllHurtMethodsFunction(this));
    private final ClassValue<List<IWrappedMethod>> deathMethodCache =
            new LoadingClassValue<>(new HeasdalthDeathMethodsFunction(this));
    private final ClassValue<List<Field>> deathFieldCache =
            new LoadingClassValue<>(new HeasdalthDeathFieldsFunction(this));
    private final Map<Class<?>, List<String>> staticHealthMapFields =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final ClassValue<Optional<MethodHandle>> staticMapGetMethods =
            new LoadingClassValue<>(new HeasdalthStaticMapGetFunction(this));
    private final ClassValue<Optional<MethodHandle>> staticMapPutMethods =
            new LoadingClassValue<>(new HeasdalthStaticMapPutFunction(this));
    private volatile boolean staticHealthMapsInitialized;

    public HeasdalthUtil() {
    }

    @Override
    public void setHeeaatth(LivingEntity entity, float health) {
        if (!SporeJudge.isSporeEntity(entity)) {
            entity.setHealth(health);
        }
        SynchedEntityData data = entity.entityData;
        if (data == null) {
            return;
        }
        SynchedEntityData.DataItem dataItem = getDataItemsById(data).get(LivingEntity.DATA_HEALTH_ID.getId());
        if (dataItem != null && !Objects.equals(health, dataItem.getValue())) {
            dataItem.value = health;
            entity.onSyncedDataUpdated(LivingEntity.DATA_HEALTH_ID);
            dataItem.dirty = true;
            data.isDirty = true;
        }
    }

    private Int2ObjectMap<SynchedEntityData.DataItem<?>> getDataItemsById(SynchedEntityData data) {
        return data instanceof ICustomEntityData custom ? custom.itemsById() : data.itemsById;
    }

    @Override
    public void setHeeaatth(LivingEntity entity, float health, boolean hard) {
        setHeeaatth(entity, health, hard, false);
    }

    @Override
    public void setHeeaatth(LivingEntity entity, float health, boolean hard, boolean invokeAll) {
        float damageTaken = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) - health;
        if (entity.getCombatTracker() != null) {
            DamageSource damageSource = entity.lastDamageSource != null
                    ? entity.lastDamageSource
                    : (entity.level != null ? entity.damageSources().generic() : null);
            if (damageSource != null) {
                entity.getCombatTracker().recordDamage(damageSource, damageTaken);
            }
        }
        setHeeaatth(entity, health);
        boolean effectiveInvokeAll = invokeAll || (hard && health <= 0.0f);
        boolean isServerSide = entity.level != null && !entity.level.isClientSide;
        if (!effectiveInvokeAll && (!hard || EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= health || !EntityHeealuthManager.INSTANCE.rawIsAlliive(entity))) {
            if (isServerSide) {
                HealthPacketHandler.sendToClient(new HealthDataPacket(entity.id, health, false));
            }
            return;
        }
        hardSetHeeathtuthWithoutSyncInternal(entity, health, effectiveInvokeAll, isServerSide);
        if (isServerSide) {
            HealthPacketHandler.sendToClient(new HealthDataPacket(entity.id, health, effectiveInvokeAll));
        }
    }

    @Override
    public void hardSetHeeathtuthWithoutSync(LivingEntity entity, float health, boolean invokeAll) {
        hardSetHeeathtuthWithoutSyncInternal(entity, health, invokeAll, entity.level != null && !entity.level.isClientSide);
    }

    private void hardSetHeeathtuthWithoutSyncInternal(LivingEntity entity, float health, boolean invokeAll, boolean syncWrapper) {
        try {
            setAllHeeaatth(entity, health, 2);
        } catch (Throwable ignored) {
        }
        if (!invokeAll && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= health) {
            return;
        }
        CompoundTag tag = new CompoundTag();
        entity.addAdditionalSaveData(tag);
        setPossibleHealthTag(tag, health);
        entity.readAdditionalSaveData(tag);
        if (!invokeAll && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= health) {
            return;
        }
        if (entity.entityData != null) {
            oneRound(entity, health, entity.entityData);
            if (!invokeAll && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= health) {
                return;
            }
        }
        setAllStaticHealthMap(entity, health);
        if (!invokeAll&&EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= health) {
            return;
        }
        //没有被替换的初始实体类entityClassNoReplace
        Class<? extends LivingEntity> entityClassNoReplace = entity.getClass();
        if(!invokeAll) {
            if (syncWrapper) {
                LivingEntityHealthLifecycleWrapperUtil.INSTANCE.createWrapppper(entity);
            } else {
                LivingEntityHealthLifecycleWrapperUtil.INSTANCE.createWrapppperLocal(entity);
            }
        }else{
            if (syncWrapper) {
                LivingEntityHealthLifecycleWrapperUtil.INSTANCE.createDeathWrapppper(entity);
            } else {
                LivingEntityHealthLifecycleWrapperUtil.INSTANCE.createDeathWrapppperLocal(entity);
            }
        }
        boolean invokeAllRetransformStrategies = invokeAll && isInvokeAllRetransformStrategyEnabled();
        if(!invokeAllRetransformStrategies
                && isHealthGoalSatisfied(entity, health, invokeAll)) {
            return;
        }
        //必然失败的路径，一般不用invokeAll确保一定执行
        //先重转换子类
        Class<?> entityClass = LivingEntityHealthLifecycleWrapperUtil.INSTANCE.getOrginalClass(entity.getClass());
        Class<?>[] subClasses;
        if(isWrapperClass(entityClassNoReplace)||entityClass==entityClassNoReplace){
            subClasses=new Class<?>[]{entityClass};
        }else{
            subClasses=new Class<?>[]{entityClass,entityClassNoReplace};
        }
        retransformEntityClasses(subClasses);
        if (!invokeAllRetransformStrategies && isHealthGoalSatisfied(entity, health, invokeAll)) {
            return;
        }
        //再批量重转换所有父类
        Class<?>[] superClasses=livingSuperClasses(entityClass);
        if(superClasses!=null) {
            retransformEntityClasses(superClasses);
        }
        if(!invokeAllRetransformStrategies
                && isHealthGoalSatisfied(entity, health, invokeAll)) {
            return;
        }
        LifeCycleInvocationInspector.INSTANCE.inspectAndCacheLifeCycleInvocations(entityClass);
        LifeCycleInvocationInspector.INSTANCE.inspectAndRetransformInvocations();
        if(!invokeAllRetransformStrategies
                && isHealthGoalSatisfied(entity, health, invokeAll)) {
            return;
        }
        List<Class<?>> currentAndAllSuperClasses = new ArrayList<>(Arrays.asList(subClasses));
        if(superClasses!=null) {
            currentAndAllSuperClasses.addAll(Arrays.asList(superClasses));
        }
        Class<?>[] unresolvedTargets = currentAndAllSuperClasses.toArray(new Class<?>[0]);
        SporeLivingEntityHealthTransformerBootstrap.INSTANCE.invalidateRetransformedCache(unresolvedTargets);
        TickableLivingRetransformManager.INSTANCE.add(LivingEntityRetransformationTask.Strategy.MIXED, unresolvedTargets);
    }

    private boolean isInvokeAllRetransformStrategyEnabled() {
        try {
            return SConfig.DATAGEN_SPEC.isLoaded()
                    && Boolean.TRUE.equals(SConfig.DATAGEN.invoke_all_set_health_strategy.get());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isHealthGoalSatisfied(LivingEntity entity, float health, boolean invokeAll) {
        if (EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) > health) {
            return false;
        }
        if (invokeAll && health <= 0.0f) {
            return !EntityHeealuthManager.INSTANCE.rawIsAlliive(entity)
                    && EntityHeealuthManager.INSTANCE.rawIsDeeadfOrDyaging(entity);
        }
        return true;
    }
    private void retransformEntityClasses(Class<?>[] targets) {
        SporeLivingEntityHealthTransformerBootstrap.INSTANCE.retransformMaybeHiddenClasses(targets);
    }

    private boolean isWrapperClass(Class<?> clazz) {
        String name = clazz.getName();
        return name.contains(LivingEntityHealthLifecycleWrapperUtil.WRAPPER_SUFFIX)||
                name.contains(LivingEntityHealthLifecycleWrapperUtil.DEATH_WRAPPER_SUFFIX);
    }
    private Class<?>[] livingSuperClasses(Class<?> entityClass){
        List<Class<?>> classes=new ArrayList<>();
        for(Class<?> current=entityClass.getSuperclass();current!=null&&!StackTraceUtil.isMinecraftVanillaStrict(current.getName());current=current.getSuperclass()){
            classes.add(current);
        }
        return !classes.isEmpty()?classes.toArray(new Class<?>[0]):null;
    }

    private void setAllHeeaatth(Object entity, float health, int depth) {
        if (entity == null || depth < 0) {
            return;
        }
        setAllHeeaatthFields(entity, health);
        setAllSetHeeaatthMethods(entity, health);
        if (depth == 0) {
            return;
        }
        List<Field> subFields = getAllSubFields(entity.getClass());
        for (Field field : subFields) {
            Object child = ClassUtil.getFieldValue(field, entity);
            if (child != null) {
                setAllHeeaatth(child, health, depth - 1);
            }
        }
    }

    private void setAllHeeaatthFields(Object entity, float health) {
        List<Field> healthFields = getAllHealthFields(entity.getClass());
        for (Field field : healthFields) {
            Class<?> type = field.getType();
            if (type == double.class || type == Double.class) {
                ClassUtil.setFieldValue(field, entity, (double) health);
            } else if(type == float.class || type == Float.class) {
                ClassUtil.setFieldValue(field, entity, health);
            }else{
                //这是接口类型的属性
                Object invokeTarget=ClassUtil.getFieldValue(field, entity);
                if(invokeTarget == null||isHealthProxy(invokeTarget)) {
                    continue;
                }
                if (!com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver
                        .isRuntimeProxyableHealthInterface(type)) {
                    continue;
                }
                try {
                    ClassLoader loader = type.getClassLoader();
                    if (loader == null) {
                        loader = invokeTarget.getClass().getClassLoader();
                    }
                    if (loader == null) {
                        loader = HeasdalthUtil.class.getClassLoader();
                    }
                    Object proxy = Proxy.newProxyInstance(
                            loader,
                            new Class<?>[]{type},
                            HealthTargetInvocationHandler.newInstance(invokeTarget, entity));
                    ClassUtil.setFieldValue(field, entity, proxy);
                } catch (Throwable ignored) {
                }
            }
        }
    }
    @Override
    public boolean isHealthProxy(Object value) {
        if (value == null||!Proxy.isProxyClass(value.getClass())) {
            return false;
        }
        try{
            return Proxy.getInvocationHandler(value)
                    instanceof IHealthInvocationHandler;
        } catch (IllegalArgumentException | SecurityException ignored) {}
        return false;
    }

    @Override
    public Object unwrapHealthProxy(Object value) {
        if (value == null || !Proxy.isProxyClass(value.getClass())) {
            return value;
        }
        try {
            if (Proxy.getInvocationHandler(value) instanceof IHealthInvocationHandler handler) {
                return handler.unwrapHealthTarget();
            }
        } catch (IllegalArgumentException | SecurityException ignored) {
        }
        return value;
    }

    private void setAllSetHeeaatthMethods(Object entity, float health) {
        List<IWrappedMethod> methods = getAllSetHealthMethods(entity.getClass());
        for (IWrappedMethod method : methods) {
            try {
                Class<?> type = method.getParameterTypes()[0];
                if (type == double.class || type == Double.class) {
                    method.getMethod().invoke(entity, (double) health);
                } else {
                    method.getMethod().invoke(entity, health);
                }
            } catch (Throwable t) {
                LogUtil.errorf("failed to invoke SetHealth method %s,%s",method.getName(),t.getMessage());
            }
        }
    }

    private List<Field> getAllHealthFields(Class<?> clazz) {
        return allHealthFields.get(clazz);
    }

    @Override
    public List<Field> scanAllHealthFields(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Field[] declaredFields = ClassReflectionUtil.getDeclaredFields(current);
            for (Field field : declaredFields) {
                String name = field.getName().toLowerCase(Locale.ROOT);
                Class<?> type = field.getType();
                if ((type == float.class || type == double.class || type == Float.class || type == Double.class||type.isInterface())
                        && (name.contains("hp") || name.contains("heal"))
                        && !name.contains("target")) {
                    field.setAccessible(true);
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    private List<IWrappedMethod> getAllSetHealthMethods(Class<?> clazz) {
        return allSetHealthMethods.get(clazz);
    }

    @Override
    public List<IWrappedMethod> scanAllSetHealthMethods(Class<?> clazz) {
        List<IWrappedMethod> methods = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Method[] declaredMethods = ClassReflectionUtil.getDeclaredMethods(current);
            for (Method method : declaredMethods) {
                String methodName = method.getName();
                String name = methodName.toLowerCase(Locale.ROOT);
                Class<?>[] parameterTypes = method.getParameterTypes();
                if ((name.contains("hp") || ((name.contains("set") || name.contains("update")) && name.contains("heal")))
                        && !name.contains("target")
                        && method.getParameterCount() == 1
                        && isFloatOrDouble(parameterTypes[0])) {
                    IWrappedMethod wrappedMethod=WrappedMethod.of(current,method, methodName,method.getReturnType(), parameterTypes);
                    if(wrappedMethod!=null){
                        methods.add(wrappedMethod);
                    }
                }
            }
        }
        return methods;
    }

    private List<Field> getAllSubFields(Class<?> clazz) {
        return allSubFields.get(clazz);
    }

    @Override
    public List<Field> scanAllSubFields(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Field[] declaredFields = ClassReflectionUtil.getDeclaredFields(current);
            for (Field field : declaredFields) {
                Class<?> type = field.getType();
                if (type.isPrimitive()
                        || type.isEnum()
                        || type == String.class
                        || Number.class.isAssignableFrom(type)
                        || type == Boolean.class
                        || type == Character.class) {
                    continue;
                }
                field.setAccessible(true);
                fields.add(field);
            }
        }
        return fields;
    }

    private boolean isFloatOrDouble(Class<?> type) {
        return type == float.class || type == double.class || type == Float.class || type == Double.class;
    }

    private List<Field> getTickDeathFields(Class<?> clazz) {
        return tickDeathFields.get(clazz);
    }

    @Override
    public List<Field> scanTickDeathFields(Class<?> clazz) {
        List<Field> result = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Field[] fields = ClassReflectionUtil.getDeclaredFields(current);
            for (Field field : fields) {
                String name = field.getName().toLowerCase(Locale.ROOT);
                if (isTickDeathFieldName(name) && field.getType() == int.class) {
                    field.setAccessible(true);
                    result.add(field);
                }
            }
        }
        return result;
    }

    private Map<EntityDataAccessor<?>, String> getAccessorNameMap(Class<?> clazz) {
        return accessorNameCache.get(clazz);
    }

    @Override
    public Map<EntityDataAccessor<?>, String> buildAccessorNameMap(Class<?> clazz) {
        Map<EntityDataAccessor<?>, String> map = new HashMap<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Field[] fields = ClassReflectionUtil.getDeclaredFields(current);
            for (Field field : fields) {
                if (EntityDataAccessor.class.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    Object value = ClassUtil.getFieldValue(field, (Object) null);
                    if (value instanceof EntityDataAccessor<?> accessor) {
                        map.put(accessor, field.getName());
                    }
                }
            }
        }
        return map;
    }

    private boolean isTickDeathFieldName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return (lower.contains("tick") || lower.contains("time"))
                && (lower.contains("death") || lower.contains("die") || lower.contains("dead") || lower.contains("kill"));
    }

    private List<SynchedEntityData.DataItem<?>> getTickDeathDataItems(Entity entity) {
        List<SynchedEntityData.DataItem<?>> result = new ArrayList<>();
        Map<EntityDataAccessor<?>, String> nameMap = getAccessorNameMap(entity.getClass());
        ObjectSet<Int2ObjectMap.Entry<SynchedEntityData.DataItem<?>>> entries =
                getDataItemsById(entity.entityData).int2ObjectEntrySet();
        for (Int2ObjectMap.Entry<SynchedEntityData.DataItem<?>> entry : entries) {
            SynchedEntityData.DataItem<?> dataItem = entry.getValue();
            EntityDataAccessor<?> accessor = dataItem.getAccessor();
            if (accessor.getSerializer() == EntityDataSerializers.INT) {
                String name = nameMap.get(accessor);
                if (name != null && isTickDeathFieldName(name)) {
                    result.add(dataItem);
                }
            }
        }
        return result;
    }

    private List<IWrappedMethod> getTickDeathMethods(Class<?> clazz) {
        return tickDeathMethods.get(clazz);
    }

    @Override
    public List<IWrappedMethod> scanTickDeathMethods(Class<?> clazz) {
        List<IWrappedMethod> result = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Method[] methods = ClassReflectionUtil.getDeclaredMethods(current);
            for (Method method : methods) {
                String methodName = method.getName();
                String name = methodName.toLowerCase(Locale.ROOT);
                if (method.getParameterCount() == 0
                        && name.contains("tick")
                        && (name.contains("death") || name.contains("die") || name.contains("dead") || name.contains("kill"))) {
                    IWrappedMethod wrappedMethod=WrappedMethod.of(current,method, methodName,method.getReturnType(),method.getParameterTypes());
                    if (wrappedMethod != null) {
                        result.add(wrappedMethod);
                    }
                }
            }
        }
        return result;
    }

    private void oneRound(LivingEntity entity, float health, SynchedEntityData data) {
        ObjectSet<Int2ObjectMap.Entry<SynchedEntityData.DataItem<?>>> entries =
                getDataItemsById(data).int2ObjectEntrySet();
        for (Int2ObjectMap.Entry<SynchedEntityData.DataItem<?>> entry : entries) {
            SynchedEntityData.DataItem dataItem = entry.getValue();
            EntityDataAccessor<?> accessor = dataItem.getAccessor();
            EntityDataSerializer<?> serializer = accessor.getSerializer();
            if (accessor != Player.DATA_PLAYER_ABSORPTION_ID
                    &&!isNegativeValue(dataItem.value)
                    &&(serializer == EntityDataSerializers.FLOAT
                    || dataItem.value instanceof Float
                    || dataItem.value instanceof Double)) {
                dataItem.value = health;
                entity.onSyncedDataUpdated(accessor);
                dataItem.dirty = true;
                data.isDirty = true;
            }
        }
    }
    private boolean isNegativeValue(Object value) {
        return value instanceof Number number&&number.doubleValue()<0.0;
    }

    private void setPossibleHealthTag(CompoundTag compoundTag, float health) {
        Set<String> keys = new HashSet<>(compoundTag.getAllKeys());
        for (String key : keys) {
            Tag tag = compoundTag.get(key);
            if (tag instanceof CompoundTag child) {
                setPossibleHealthTag(child, health);
            } else {
                String lowerKey = key.toLowerCase(Locale.ROOT);
                if (lowerKey.contains("health") || lowerKey.contains("hp")) {
                    if (tag instanceof FloatTag) {
                        compoundTag.putFloat(key, health);
                    } else if (tag instanceof DoubleTag) {
                        compoundTag.putDouble(key, health);
                    } else if (tag instanceof IntTag) {
                        compoundTag.putInt(key, (int) health);
                    } else if (tag instanceof LongTag) {
                        compoundTag.putLong(key, (long) health);
                    } else if (tag instanceof ShortTag) {
                        compoundTag.putShort(key, (short) health);
                    }
                }
            }
        }
    }

    private void setPoseDying(Entity entity) {
        SynchedEntityData data = entity.entityData;
        if (data == null) {
            return;
        }
        SynchedEntityData.DataItem dataItem = getDataItemsById(data).get(Entity.DATA_POSE.getId());
        if (dataItem != null && !Objects.equals(Pose.DYING, dataItem.getValue())) {
            dataItem.value = Pose.DYING;
            entity.onSyncedDataUpdated(Entity.DATA_POSE);
            dataItem.dirty = true;
            data.isDirty = true;
        }
    }

    private float getHealth(LivingEntity entity) {
        SynchedEntityData.DataItem dataItem = entity.entityData.getItem(LivingEntity.DATA_HEALTH_ID);
        return (float) dataItem.value;
    }

    @Override
    public boolean invokeAllHurtMethods(LivingEntity entity, DamageSource damageSource, float amount, float currentHealth) {
        if (entity == null) {
            return false;
        }
        float expectedHealth = currentHealth;
        if (entity.hurt(damageSource, amount) && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= expectedHealth - amount) {
            return true;
        }
        expectedHealth = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity);
        List<IWrappedMethod> methods = getAllHurtMethods(entity.getClass());
        expectedHealth -= amount * methods.size();
        for (IWrappedMethod method : methods) {
            try {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == float.class) {
                    method.getMethod().invoke(entity, amount);
                } else if (params.length == 2) {
                    if (isDamageSourceClass(params[0])) {
                        method.getMethod().invoke(entity, damageSource, amount);
                    } else {
                        method.getMethod().invoke(entity, amount, damageSource);
                    }
                }
            } catch (Throwable t) {
                LogUtil.errorf("failed to invoke hurt method %s,%s.",method.getName(),t.getMessage());
            }
        }
        return EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= expectedHealth;
    }

    private List<IWrappedMethod> getAllHurtMethods(Class<?> clazz) {
        return allHurtMethods.get(clazz);
    }

    @Override
    public List<IWrappedMethod> scanAllHurtMethods(Class<?> clazz) {
        List<IWrappedMethod> methods = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Method[] declaredMethods = ClassReflectionUtil.getDeclaredMethods(current);
            for (Method method : declaredMethods) {
                String methodName = method.getName();
                String name = methodName.toLowerCase(Locale.ROOT);
                if ((name.contains("hurt") || name.contains("damage")) && !name.contains("target") && !name.contains("all")) {
                    Class<?>[] params = method.getParameterTypes();
                    boolean match = false;
                    if (params.length == 1 && params[0] == float.class) {
                        match = true;
                    } else if (params.length == 2) {
                        boolean hasFloat = params[0] == float.class || params[1] == float.class;
                        boolean hasDamageSource = isDamageSourceClass(params[0]) || isDamageSourceClass(params[1]);
                        match = hasFloat && hasDamageSource;
                    }
                    if (match) {
                        IWrappedMethod wrappedMethod=WrappedMethod.of(current,method, methodName,method.getReturnType(),params);
                        if (wrappedMethod != null) {
                            methods.add(wrappedMethod);
                        }

                    }
                }
            }
        }
        return methods;
    }

    private boolean isDamageSourceClass(Class<?> clazz) {
        if (clazz == null) {
            return false;
        }
        try {
            Class<?> damageSourceClass = Class.forName(DAMAGE_SOURCE_CLASS_NAME);
            return damageSourceClass.isAssignableFrom(clazz);
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private void setPossibleTag(CompoundTag compoundTag) {
        Set<String> keys = new HashSet<>(compoundTag.getAllKeys());
        for (String key : keys) {
            Tag tag = compoundTag.get(key);
            if (tag instanceof CompoundTag child) {
                setPossibleTag(child);
            } else {
                String lowerKey = key.toLowerCase(Locale.ROOT);
                boolean deathLike = !"SporeDeeaadfd".equals(key)
                        && (lowerKey.contains("dead")
                        || lowerKey.contains("death")
                        || lowerKey.contains("died")
                        || lowerKey.contains("die")
                        || lowerKey.contains("killed")
                        || lowerKey.contains("kill")&&!lowerKey.contains("skill"));
                if (deathLike) {
                    if (tag instanceof ByteTag) {
                        compoundTag.putByte(key, (byte) 1);
                    } else if (tag instanceof IntTag) {
                        compoundTag.putInt(key, 1);
                    } else if (tag instanceof LongTag) {
                        compoundTag.putLong(key, 1L);
                    } else if (tag instanceof ShortTag) {
                        compoundTag.putShort(key, (short) 1);
                    }
                }
                if (tag instanceof IntArrayTag) {
                    compoundTag.putUUID(key, UUID.randomUUID());
                } else if (tag instanceof LongArrayTag) {
                    compoundTag.putLongArray(key, new long[]{4});
                } else if (tag instanceof ByteArrayTag) {
                    compoundTag.putByteArray(key, new byte[]{32});
                }
            }
        }
    }

    @Override
    public void die(LivingEntity target, DamageSource source) {
        dieInternal(target, source, true);
    }

    @Override
    public void dieLocal(LivingEntity target, DamageSource source) {
        dieInternal(target, source, false);
    }

    private void dieInternal(LivingEntity target, DamageSource source, boolean syncToClient) {
        DamageSource actualSource = source != null
                ? source
                : (target.level != null ? target.damageSources().genericKill() : null);
        if (SporeJudge.isSporeEntity(target)) {
            if (syncToClient) {
                SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastth(target, 0.0f);
            } else {
                SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastthLocal(target, 0.0f);
            }
            if(target instanceof IFakeDataHealthEntity fake){
                fake.clearHllealthDelta();
            }
        } else if (syncToClient) {
            setHeeaatth(target, 0.0f, true, true);
        } else {
            float damageTaken = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(target);
            if (target.getCombatTracker() != null && actualSource != null) {
                target.getCombatTracker().recordDamage(actualSource, damageTaken);
            }
            setHeeaatth(target, 0.0f);
            hardSetHeeathtuthWithoutSyncInternal(target, 0.0f, true, false);
        }
        if (target.entityData != null) {
            ObjectSet<Int2ObjectMap.Entry<SynchedEntityData.DataItem<?>>> entries =
                    getDataItemsById(target.entityData).int2ObjectEntrySet();
            for (Int2ObjectMap.Entry<SynchedEntityData.DataItem<?>> entry : entries) {
                SynchedEntityData.DataItem dataItem = entry.getValue();
                EntityDataAccessor accessor = dataItem.getAccessor();
                if(accessor== Hevoker.DEAD){
                    continue;
                }
                if (accessor.getSerializer() == EntityDataSerializers.BOOLEAN) {
                    dataItem.value = false;
                    target.onSyncedDataUpdated(accessor);
                    dataItem.dirty = true;
                    target.entityData.isDirty = true;
                }
            }
        }
        boolean skipClientPlayerPvpDeath = SporeJudge.isRealPlayer(target)
                && actualSource != null
                && SporeJudge.isRealPlayer(actualSource.getEntity())
                && target.level != null
                && target.level.isClientSide;
        if(!skipClientPlayerPvpDeath) {
            runDeathMethods(target, actualSource);
        }
        setDeathFields(target, true);
        CompoundTag tag = new CompoundTag();
        target.addAdditionalSaveData(tag);
        setPossibleTag(tag);
        target.readAdditionalSaveData(tag);
        if (!target.isRemoved()) {
            genericDie(target, actualSource);
        }
    }
    @Override
    public void createUnmodifiableEntityData(Entity entity) {
        createUnmodifiableEntityDataLocal(entity);
        UnmodifiableDataPacketHandler.sendToClient(new UnmodifiableDataPacket(entity.id));
    }
    @Override
    public void createUnmodifiableEntityDataLocal(Entity entity) {
        if(entity.entityData instanceof IUnmodifiableData){
            return;
        }
        entity.entityData=UnmodifiableEntityData.newInstance(entity,entity.entityData);
    }
    public void genericDie(LivingEntity target, DamageSource source) {
        Entity entity = source != null ? source.getEntity() : null;
        LivingEntity killCredit = target.getKillCredit();
        if (target.deathScore >= 0 && killCredit != null && source != null) {
            killCredit.awardKillScore(target, target.deathScore, source);
        }
        if (target.isSleeping()) {
            target.stopSleeping();
        }
        Level level = target.level();
        if (level != null && !level.isClientSide && target.hasCustomName()) {
            LogUtil.logf("Named entity %s died: %s", target, target.getCombatTracker().getDeathMessage().getString());
        }
        target.dead = true;
        if (target.getCombatTracker() != null) {
            target.getCombatTracker().recheckStatus();
        }
        if (level instanceof ServerLevel serverLevel) {
            if (entity == null || entity.killedEntity(serverLevel, target)) {
                target.gameEvent(GameEvent.ENTITY_DIE);
                try {
                    SporeAttackUtil.INSTANCE.dropAllDeathLoot(target,target.position,source,source != null ? source.causingEntity : null);
                }catch (Throwable t){
                    LogUtil.errorf("dropAllDeathLoot method threw an exception. %s,%s", t,t.getMessage());
                }
                //target.dropAllDeathLoot(source);
            }
            level.broadcastEntityEvent(target, (byte) 3);
        }
        setPoseDying(target);
        if (source != null) {
            MinecraftForge.EVENT_BUS.post(new LivingDeathEvent(target, source));
        }
    }

    private boolean isDeathName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return (n.contains("dead")
                || n.contains("die")
                || n.contains("death")
                || n.contains("away")
                || n.contains("died")
                || n.contains("kill")&&!n.contains("skill")
                || n.contains("weak")
                || n.contains("oshimai")
                || n.contains("jisatsu"))
                && !(n.contains("time") || n.contains("tick"));
    }

    private void runDeathMethods(LivingEntity entity, DamageSource source) {
        try {
            entity.die(source);
        }catch (Throwable t){
            LogUtil.errorf("Death method threw an exception. %s,%s", t,t.getMessage());
        }
        List<IWrappedMethod> methods = getDeathMethods(entity.getClass());
        for (IWrappedMethod method : methods) {
            try {
                Class<?>[] paramTypes = method.getParameterTypes();
                if (paramTypes.length == 0) {
                    method.getMethod().invoke(entity);
                } else if (paramTypes[0] == boolean.class) {
                    method.getMethod().invoke(entity, true);
                } else if (paramTypes[0] == int.class) {
                    method.getMethod().invoke(entity, 1);
                } else if (paramTypes[0] == long.class) {
                    method.getMethod().invoke(entity, 1L);
                } else if (paramTypes[0] == float.class) {
                    method.getMethod().invoke(entity, 1f);
                } else if (paramTypes[0] == double.class) {
                    method.getMethod().invoke(entity, 1.0);
                } else if (paramTypes[0] == DamageSource.class) {
                    method.getMethod().invoke(entity, source);
                }
            } catch (Throwable t) {
                LogUtil.errorf("failed to invoke death method %s,%s", method.getName(), t.getMessage());
            }
        }
    }

    private List<IWrappedMethod> getDeathMethods(Class<?> clazz) {
        return deathMethodCache.get(clazz);
    }

    @Override
    public List<IWrappedMethod> scanDeathMethods(Class<?> clazz) {
        List<IWrappedMethod> list = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Method[] methods = ClassReflectionUtil.getDeclaredMethods(current);
            for (Method method : methods) {
                String name = method.getName();
                if (!isDeathName(name)) {
                    continue;
                }

                int paramCount = method.getParameterCount();
                if (paramCount == 0 || canInvokeDeathMethodWithOneArg(method)) {
                    IWrappedMethod wrappedMethod=WrappedMethod.of(current,method, name,method.getReturnType(),method.getParameterTypes());
                    if(wrappedMethod!=null){
                        list.add(wrappedMethod);
                    }

                }
            }
        }
        return list;
    }

    private boolean canInvokeDeathMethodWithOneArg(Method method) {
        if (method.getParameterCount() != 1) {
            return false;
        }
        Class<?> type = method.getParameterTypes()[0];
        return type == boolean.class
                || Number.class.isAssignableFrom(type)
                || (type.isPrimitive() && type != void.class)
                || type == DamageSource.class;
    }

    private void setDeathFields(LivingEntity entity, boolean isDeath) {
        List<Field> fields = getDeathFields(entity.getClass());
        for (Field field : fields) {
            try {
                Class<?> type = field.getType();
                if (type == boolean.class) {
                    field.setBoolean(entity, isDeath);
                } else if (type == int.class) {
                    field.setInt(entity, isDeath ? 1 : 0);
                } else if (type == long.class) {
                    field.setLong(entity, isDeath ? 1L : 0L);
                } else if (type == float.class) {
                    field.setFloat(entity, isDeath ? 1f : 0f);
                } else if (type == double.class) {
                    field.setDouble(entity, isDeath ? 1.0 : 0.0);
                } else if (type == BlockPos.class && isDeath) {
                    BlockPos pos = entity.blockPosition();
                    field.set(entity, new BlockPos(pos.getX() - 1, pos.getY() + 1, pos.getZ() + 1));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private List<Field> getDeathFields(Class<?> clazz) {
        return deathFieldCache.get(clazz);
    }

    @Override
    public List<Field> scanDeathFields(Class<?> clazz) {
        List<Field> list = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            Field[] fields = ClassReflectionUtil.getDeclaredFields(current);
            for (Field field : fields) {
                if (!isDeathName(field.getName())) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type == boolean.class
                        || type == int.class
                        || type == long.class
                        || type == float.class
                        || type == double.class
                        || type == BlockPos.class) {
                    field.setAccessible(true);
                    list.add(field);
                }
            }
        }
        return list;
    }

    @Override
    public float setHealthAdjuster(LivingEntity entity, float health) {
        float currentHealth = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity);
        boolean notHealing = entity.getPersistentData().getBoolean("notHeaealing");
        if (health > currentHealth) {
            return notHealing ? currentHealth : health;
        }
        int multiplier = entity.getPersistentData().getInt("damagresasfeMultiplier");
        float damage = currentHealth - health;
        damage *= Math.max(1, multiplier);
        return currentHealth - damage;
    }

    private void setAllStaticHealthMap(Object entityObj, float health) {
        if (!(entityObj instanceof Entity entity)) {
            LogUtil.errorf("Entity object expected, got: %s", entityObj);
            return;
        }
        ensureStaticHealthMapsInitialized();
        UUID entityUuid = entity.uuid;
        int entityId = entity.id;
        List<Map.Entry<Class<?>, List<String>>> cachedFields = new ArrayList<>();
        synchronized (staticHealthMapFields) {
            for (Map.Entry<Class<?>, List<String>> entry : staticHealthMapFields.entrySet()) {
                cachedFields.add(new AbstractMap.SimpleImmutableEntry<>(entry.getKey(), entry.getValue()));
            }
        }
        for (Map.Entry<Class<?>, List<String>> entry : cachedFields) {
            for (String fieldName : entry.getValue()) {
                Field field = null;
                try {
                    field = ClassReflectionUtil.getDeclaredField(entry.getKey(), fieldName);
                    field.setAccessible(true);
                    Object mapObj = ClassUtil.getFieldValue(field, (Object) null);
                    if (!(mapObj instanceof Map map)) {
                        continue;
                    }
                    Set<?> keys = new HashSet<>(map.keySet());
                    for (Object key : keys) {
                        if (!matchesStaticHealthKey(key, entity, entityUuid, entityId, entityObj)) {
                            continue;
                        }
                        Object value = invokeSuperGetCached(map, key);
                        if (value == null) {
                            continue;
                        }
                        if (value instanceof Number) {
                            invokeSuperPutCached(map, key, health);
                        } else {
                            setCustomHealthFields(value, health);
                        }
                    }
                } catch (Throwable t) {
                    LogUtil.errorf("Failed to set static health map field %s.%s: %s",
                            entry.getKey().getName(),
                            field == null ? fieldName : field.getName(),
                            t.getMessage());
                }
            }
        }
    }

    private boolean matchesStaticHealthKey(Object key, Entity entity, UUID entityUuid, int entityId, Object entityObj) {
        if (key instanceof Entity keyEntity) {
            return keyEntity.equals(entity) || keyEntity.uuid.equals(entityUuid);
        }
        if (key instanceof UUID keyUuid) {
            return keyUuid.equals(entityUuid);
        }
        if (key instanceof Integer keyId) {
            return keyId == entityId;
        }
        return Objects.equals(key, entityObj);
    }

    private void ensureStaticHealthMapsInitialized() {
        if (staticHealthMapsInitialized) {
            return;
        }
        synchronized (staticHealthMapFields) {
            if (staticHealthMapsInitialized) {
                return;
            }
            Class<?>[] allClasses = allClasses();
            if (allClasses == null || allClasses.length == 0) {
                return;
            }
            initializeStaticHealthMaps(allClasses);
            staticHealthMapsInitialized = true;
        }
    }

    private Class<?>[] allClasses() {
        try {
            IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
            if (jvmti == null) {
                LogUtil.error("Cannot enumerate loaded classes for health maps because JVMTI is unavailable.");
                return null;
            }
            return jvmti.getAllLoadedClasses();
        } catch (RuntimeException | LinkageError failure) {
            LogUtil.errorf("Cannot enumerate loaded classes for health maps: %s", failure);
            return null;
        }
    }

    private void initializeStaticHealthMaps(Class<?>[] loadedClasses) {
        for (Class<?> clazz : loadedClasses) {
            String className = clazz.getName().toLowerCase(Locale.ROOT);
            if (!className.contains("heal") && !className.contains("hp")) {
                continue;
            }
            List<String> candidateMaps = new ArrayList<>();
            Field[] fields = ClassReflectionUtil.getDeclaredFields(clazz);
            for (Field field : fields) {
                String name = field.getName().toLowerCase(Locale.ROOT);
                int modifiers = field.getModifiers();
                if (!Modifier.isStatic(modifiers)) {
                    continue;
                }
                if (!name.contains("heal") && !name.contains("hp")) {
                    continue;
                }
                Class<?> fieldType = field.getType();
                boolean mapLike = Map.class.isAssignableFrom(fieldType)
                        || fieldType.getName().toLowerCase(Locale.ROOT).contains("map");
                if (mapLike) {
                    candidateMaps.add(field.getName());
                }
            }
            if (!candidateMaps.isEmpty()) {
                staticHealthMapFields.put(clazz, candidateMaps);
            }
        }
    }

    private Object invokeSuperGetCached(Map map, Object key) throws Throwable {
        MethodHandle handle = staticMapGetMethods.get(map.getClass()).orElse(null);
        if (handle != null) {
            return handle.bindTo(map).invokeWithArguments(key);
        }
        return map.get(key);
    }

    private void invokeSuperPutCached(Map map, Object key, Object value) throws Throwable {
        MethodHandle handle = staticMapPutMethods.get(map.getClass()).orElse(null);
        if (handle != null) {
            handle.bindTo(map).invokeWithArguments(key, value);
        } else {
            map.put(key, value);
        }
    }

    @Override
    public Optional<MethodHandle> buildStaticMapGetHandle(Class<?> mapClass) {
        return buildSpecialMapHandle(mapClass, "get", MethodType.methodType(Object.class, Object.class));
    }

    @Override
    public Optional<MethodHandle> buildStaticMapPutHandle(Class<?> mapClass) {
        return buildSpecialMapHandle(mapClass, "put",
                MethodType.methodType(Object.class, Object.class, Object.class));
    }

    private Optional<MethodHandle> buildSpecialMapHandle(Class<?> mapClass, String name, MethodType type) {
        try {
            Class<?> utilMapClass = findJavaUtilMapClass(mapClass);
            if (utilMapClass == null) {
                return Optional.empty();
            }
            MethodHandles.Lookup lookup = ClassUtil.getLookup();
            return Optional.of(lookup.findSpecial(utilMapClass, name, type, mapClass));
        } catch (Throwable t) {
            LogUtil.errorf("Failed to cache map %s handle for %s: %s", name, mapClass.getName(), t.getMessage());
            return Optional.empty();
        }
    }

    private Class<?> findJavaUtilMapClass(Class<?> mapClass) {
        Class<?> current = mapClass;
        while (current != null && Map.class.isAssignableFrom(current)) {
            Package pkg = current.getPackage();
            if (pkg != null && pkg.getName().startsWith("java.util")) {
                return current;
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private void setCustomHealthFields(Object target, float health) {
        Class<?> type = target.getClass();
        Field dirtyField = null;
        Field[] fields = ClassReflectionUtil.getDeclaredFields(type);
        for (Field field : fields) {
            String name = field.getName().toLowerCase(Locale.ROOT);
            field.setAccessible(true);
            try {
                if ((name.contains("heal") || name.contains("hp")) && isNumberField(field.getType())) {
                    setNumberField(field, target, health);
                }
                if (dirtyField == null
                        && name.contains("dirty")
                        && (field.getType() == boolean.class || field.getType() == Boolean.class)) {
                    dirtyField = field;
                }
            } catch (Throwable t) {
                LogUtil.errorf("Failed to set field %s.%s: %s", type.getName(), field.getName(), t.getMessage());
            }
        }
        if (dirtyField != null) {
            try {
                ClassUtil.setFieldValue(dirtyField, target, true);
            } catch (Throwable t) {
                LogUtil.errorf("Failed to set dirty flag for %s: %s", type.getName(), t.getMessage());
            }
        }
    }

    private boolean isNumberField(Class<?> type) {
        return type == float.class
                || type == double.class
                || type == int.class
                || type == long.class
                || Number.class.isAssignableFrom(type);
    }

    private void setNumberField(Field field, Object target, float health) {
        Class<?> type = field.getType();
        if (type == Float.class || type == float.class) {
            ClassUtil.setFieldValue(field, target, health);
        } else if (type == Double.class || type == double.class) {
            ClassUtil.setFieldValue(field, target, (double) health);
        } else if (type == Integer.class || type == int.class) {
            ClassUtil.setFieldValue(field, target, (int) health);
        } else if (type == Long.class || type == long.class) {
            ClassUtil.setFieldValue(field, target, (long) health);
        }
    }
}
