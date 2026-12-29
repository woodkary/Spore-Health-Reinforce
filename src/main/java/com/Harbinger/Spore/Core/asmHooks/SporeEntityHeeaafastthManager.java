package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.entityStorages.*;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeIterator;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeMap;
import com.Harbinger.Spore.Core.utils.unremovableCollections.SporeMapProxy;
import com.Harbinger.Spore.ExtremelySusThings.SporeSavedData;
import com.Harbinger.Spore.Sentities.BaseEntities.Calamity;
import com.Harbinger.Spore.Sentities.BaseEntities.ICalamityMultipart;
import com.Harbinger.Spore.Sentities.BaseEntities.IDieWithDiscardEntity;
import com.Harbinger.Spore.Sentities.BaseEntities.IFakeDataHealthEntity;
import com.Harbinger.Spore.Sentities.EvolvedInfected.Protector;
import com.Harbinger.Spore.Sentities.Organoids.Proto;
import com.Harbinger.Spore.Sentities.Utility.TumoroidNuke;
import com.Harbinger.Spore.network.HealthDataPacket;
import com.Harbinger.Spore.network.HealthPacketHandler;
import com.google.common.collect.MapMaker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.UnknownNullability;

import java.lang.invoke.MethodHandle;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;


/**
 * @author karywoodOyo
 */
public final class SporeEntityHeeaafastthManager implements ISporeEntityHealth, Function<ICalamityMultipart,LivingEntity> {
    public static final ISporeEntityHealth INSTANCE;
    private static final String MAX_HEALTH_TAG = "SporeSrpMaxHealth";
    // Entity.equals uses the mutable network ID, shared by the client and server copies.
    private final ISporeMap<LivingEntity, SporeMaxHealth> entityMaxHeeaafastth = SporeMapProxy.newInstance(new MapMaker().weakKeys().makeMap());
    private final ISporeMap<LivingEntity, IFloatEntry> etiHeuahMape = SporeMapProxy.newInstance(new MapMaker().weakKeys().makeMap());
    private final Map<ICalamityMultipart,LivingEntity> partToHead = new MapMaker().weakKeys().makeMap();
    private final BiFunction<LivingEntity, IFloatEntry, IFloatEntry> entityHealthJudge;
    public SporeEntityHeeaafastthManager() {
        entityHealthJudge = SporeEntityHealthJudge.newInstance(this);
    }

    public void initSporeEntity(LivingEntity entity) {
        if (!isSporeEntity(entity)) {
            return;
        }
        SporeMaxHealth maximum = readAttributeMaxHealth(entity);
        SporeMaxHealth previous = entityMaxHeeaafastth.get(entity);
        if (previous != null) {
            maximum = previous.withBase(maximum.base()).inheritMissing(maximum);
        }
        entityMaxHeeaafastth.actualPut(entity, maximum);
        etiHeuahMape.actualPut(entity, FloatEntry.INSTANCE.newInstance(maximum.effective()));
        if(entity instanceof IDieWithDiscardEntity) {
            replaceEntityMap(entity);
        }
        if(entity instanceof Proto proto&&!proto.level.isClientSide){
            SporeSavedData.addProto(proto);
        }
        if(entity instanceof Protector protector&&!protector.level.isClientSide){
            SporeSavedData.addProtector(protector);
        }
    }
    @Override
    public void replaceEntityMap(Entity entity) {
        if(entity.level instanceof ServerLevel sl){
            if (!(sl.entityManager.visibleEntityStorage instanceof ISporeEntityStorage)) {
                sl.entityManager.visibleEntityStorage= SporeEntityLookup.copy(sl.entityManager.visibleEntityStorage);
            }
            if (!(sl.entityManager.visibleEntityStorage.byId instanceof ISporeEntityStorage)) {
                sl.entityManager.visibleEntityStorage.byId= SporeEntityByIdMap.newInstance(sl.entityManager.visibleEntityStorage.byId);
                sl.entityManager.visibleEntityStorage.byUuid= SporeEntityByUuidMap.newInstance(sl.entityManager.visibleEntityStorage.byUuid);
            }
            if (!(sl.entityManager.knownUuids instanceof ISporeEntityStorage)) {
                sl.entityManager.knownUuids= SporeKnownUuidsHashSet.newInstance(sl.entityManager.knownUuids);
            }
            if (!(sl.getChunkSource().chunkMap.entityMap instanceof ISporeEntityStorage)) {
                sl.getChunkSource().chunkMap.entityMap= SporeTrackedEntityMap.newInstance(sl.getChunkSource().chunkMap.entityMap);
            }
        }else if(entity.level instanceof ClientLevel cl){
            if(!(cl.entityStorage.entityStorage instanceof  ISporeEntityStorage)){
                cl.entityStorage.entityStorage=SporeEntityLookup.copy(cl.entityStorage.entityStorage);
            }
            if(!(cl.entityStorage.entityStorage.byId instanceof ISporeEntityStorage)) {
                cl.entityStorage.entityStorage.byId = SporeEntityByIdMap.newInstance(cl.entityStorage.entityStorage.byId);
                cl.entityStorage.entityStorage.byUuid = SporeEntityByUuidMap.newInstance(cl.entityStorage.entityStorage.byUuid);
            }
        }
    }

    @Override
    public int getIffranemeTicgk(Entity entity){
        CompoundTag data = entity.getPersistentData();
        if(data.contains("iFrasdasdameTiasfgck")){
            return data.getInt("iFrasdasdameTiasfgck");
        }
        return 10;
    }

    @Override
    public boolean isInvul(LivingEntity entity, DamageSource source){
        return !source.is(DamageTypes.FREEZE)&&getIffranemeTicgk(entity)<10;
    }

    @Override
    public void setIffranemeTicgk(LivingEntity entity,int i){
        entity.getPersistentData().putInt("iFrasdasdameTiasfgck",i);
    }

    @Override
    public float getMaxHeeaafastth(LivingEntity entity){
        return getLocalMaximum(getHealthOwner(entity)).effective();
    }

    @Override
    public float getBaseMaxHeeaafastth(LivingEntity entity) {
        return getLocalMaximum(getHealthOwner(entity)).base();
    }

    private SporeMaxHealth getLocalMaximum(LivingEntity entity) {
        SporeMaxHealth maximum = entityMaxHeeaafastth.get(entity);
        if (maximum == null) {
            SporeMaxHealth initial = readAttributeMaxHealth(entity);
            if (entity == null || entity.isRemoved() || entity.attributes == null) {
                return initial;
            }
            SporeMaxHealth concurrent = entityMaxHeeaafastth.actualPutIfAbsent(entity, initial);
            maximum = concurrent == null ? initial : concurrent;
        }
        return maximum.base() > 0.0f ? maximum : maximum.withBase(readAttributeMaxHealth(entity).base());
    }

    @Override
    public synchronized void setMaxHeeaafastth(LivingEntity entity, float maxHealth) {
        LivingEntity owner = getHealthOwner(entity);
        updateMaximum(owner, maximumBeforeWrite(owner).withBase(maxHealth));
    }

    @Override
    public synchronized void recordSrpMaxHealthModifier(LivingEntity entity, AttributeModifier modifier) {
        LivingEntity owner = getHealthOwner(entity);
        updateMaximum(owner, maximumBeforeWrite(owner).withModifier(modifier));
    }

    private SporeMaxHealth maximumBeforeWrite(LivingEntity owner) {
        SporeMaxHealth existing = entityMaxHeeaafastth.get(owner);
        return existing == null ? readAttributeMaxHealth(owner) : existing;
    }

    private void updateMaximum(LivingEntity owner, SporeMaxHealth maximum) {
        SporeMaxHealth previous = entityMaxHeeaafastth.actualPut(owner, maximum);
        if (previous == maximum || !maximum.hasLocalBonuses()
                || !(owner.level() instanceof ServerLevel level) || !owner.isAddedToWorld()) {
            return;
        }
        float current = getStoredHealth(owner);
        SporeMaxHealth snapshot = getLocalMaximum(owner);
        HealthPacketHandler.sendToTracking(level, owner, new HealthDataPacket(owner.getId(), current, false, snapshot));
        if (owner instanceof Calamity) {
            for (Map.Entry<ICalamityMultipart, LivingEntity> entry : partToHead.entrySet()) {
                if (entry.getValue() == owner && entry.getKey() instanceof LivingEntity part && part.level() == level) {
                    HealthPacketHandler.sendToTracking(level, part, new HealthDataPacket(part.getId(), current, false, snapshot));
                }
            }
        }
    }

    @Override
    public void saveMaxHealth(LivingEntity entity, CompoundTag tag) {
        // The head saves its own ledger. A linked part never serializes a second copy of it.
        tag.put(MAX_HEALTH_TAG, getLocalMaximum(entity).save());
    }

    @Override
    public void loadMaxHealth(LivingEntity entity, CompoundTag tag) {
        if (tag.contains(MAX_HEALTH_TAG, Tag.TAG_COMPOUND)) {
            entityMaxHeeaafastth.actualPut(entity, SporeMaxHealth.load(tag.getCompound(MAX_HEALTH_TAG)));
        } else if (tag.contains("Attributes", Tag.TAG_LIST)) {
            // Vanilla has already loaded the permanent modifiers from an older save.
            entityMaxHeeaafastth.actualPut(entity, readAttributeMaxHealth(entity));
        }
    }

    @Override
    public HealthDataPacket getHealthSnapshot(LivingEntity entity) {
        LivingEntity owner = getHealthOwner(entity);
        // A client may already track the part while its head is still outside the tracking range.
        SporeMaxHealth maximum = getLocalMaximum(owner);
        if (IDeathTimeManager.protects(entity) && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= 0.0F) {
            return HealthDataPacket.sporeSnapshot(entity, getStoredHealth(owner), maximum.hasLocalBonuses() ? maximum : null,
                    CustomDeathTimeManager.INSTANCE.storedSporeDeathTime(entity));
        }
        return maximum.hasLocalBonuses() ? new HealthDataPacket(entity.getId(), getStoredHealth(owner), false, maximum) : null;
    }

    @Override
    public void setMaxHealthLocal(LivingEntity entity, SporeMaxHealth maximum) {
        entityMaxHeeaafastth.actualPut(getHealthOwner(entity), maximum.asServerSnapshot());
    }

    @Override
    public float getMaaxxHeaaltsh(LivingEntity entity, float initialHealth) {
        if (isSporeEntity(entity)) {
            return getMaxHeeaafastth(entity);
        }
        return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(entity, initialHealth);
    }

    @Override
    public double getMaaxxHeaaltsh(LivingEntity entity, double initialHealth) {
        if (isSporeEntity(entity)) {
            return getMaxHeeaafastth(entity);
        }
        return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(entity, initialHealth);
    }

    @Override
    public void removeSporeEntity(LivingEntity entity) {
        if(entity instanceof ICalamityMultipart part){
            etiHeuahMape.actualRemove(entity);
            entityMaxHeeaafastth.actualRemove(entity);
            partToHead.remove(part);
            return;
        }
        etiHeuahMape.actualRemove(entity);
        entityMaxHeeaafastth.actualRemove(entity);
    }

    @Override
    public void setHeeaafastth(LivingEntity entity, float health) {
        entity = getHealthOwner(entity);
        boolean revived = storeHealth(entity, health);
        if (entity.level() instanceof ServerLevel) {
            HealthPacketHandler.sendToClient(revived
                    ? HealthDataPacket.sporeSnapshot(entity, health, null, IDeathTimeManager.UNINITIALIZED)
                    : new HealthDataPacket(entity.id, health, false));
        }
    }

    @Override
    public void setHeeaafastthLocal(LivingEntity entity, float health) {
        storeHealth(getHealthOwner(entity), health);
    }

    private boolean storeHealth(LivingEntity owner, float health) {
        IFloatEntry previous = etiHeuahMape.actualPut(owner, FloatEntry.INSTANCE.newInstance(health));
        if (!(health > 0.0F)) {
            return false;
        }
        // Reset synchronously so a second death in this same game tick starts a new clock.
        IDeathTimeManager timers = CustomDeathTimeManager.INSTANCE;
        boolean revived = timers.onPositiveHealthWrite(owner);
        if (owner instanceof Calamity && (revived || previous == null || !(previous.getFloatValue() > 0.0F))) {
            for (Map.Entry<ICalamityMultipart, LivingEntity> entry : partToHead.entrySet()) {
                if (entry.getValue() == owner && entry.getKey() instanceof LivingEntity part) {
                    timers.onPositiveHealthWrite(part);
                }
            }
        }
        return revived;
    }
    //假设amount>0
    @Override
    public void heal(LivingEntity entity,float amount){
        setHeeaafastth(entity,Math.min(getHeeaafastth(entity)+amount,getMaxHeeaafastth(entity)));
    }

    @Override
    public float getHeeaafastth(LivingEntity entity) {
        if(entity instanceof TumoroidNuke nuke){
            return Math.max(nuke.getMaxHealth(),10.0f);
        }
        entity = getHealthOwner(entity);
        float res = getStoredHealth(entity);
        if(entity instanceof IFakeDataHealthEntity fakeHealth&&SConfig.DATAGEN.calamity_anti_set_entitydata.get()){
            float zeroDelta = fakeHealth.getAllHllealthDelta();
            res += zeroDelta;
        }
        return res;
    }

    private float getStoredHealth(LivingEntity owner) {
        return FloatEntry.INSTANCE.getFloatValue(etiHeuahMape.actualCompute(owner, entityHealthJudge), 0.0f);
    }

    @Override
    public float getHeealth(LivingEntity entity, float initialHealth) {
        if (isSporeEntity(entity)) {
            return getHeeaafastth(entity);
        }
        return EntityHeealuthManager.INSTANCE.getHeealth(entity, initialHealth);
    }

    @Override
    public double getHeealth(LivingEntity entity, double initialHealth) {
        if (isSporeEntity(entity)) {
            return getHeeaafastth(entity);
        }
        return EntityHeealuthManager.INSTANCE.getHeealth(entity, initialHealth);
    }

    @Override
    public Object getHeealth(LivingEntity entity, Object initialHealth, Class<?> declaredReturnType) {
        return EntityHeealuthManager.INSTANCE.getHeealth(entity, initialHealth, declaredReturnType);
    }

    @Override
    public boolean isAlliive(LivingEntity entity, boolean initialValue) {
        if (isSporeEntity(entity)) {
            return getHeeaafastth(entity) > 0.0f && !entity.isRemoved();
        }
        return EntityHeealuthManager.INSTANCE.isAlliive(entity, initialValue);
    }

    @Override
    public boolean isDeeadfOrDyaging(LivingEntity entity, boolean initialValue) {
        if (isSporeEntity(entity)) {
            return getHeeaafastth(entity) <= 0.0f;
        }
        return EntityHeealuthManager.INSTANCE.isDeeadfOrDyaging(entity, initialValue);
    }

    private boolean isSporeEntity(LivingEntity entity) {
        return SporeJudge.isSporeEntity(entity);
    }

    private LivingEntity getHealthOwner(LivingEntity entity) {
        if (entity instanceof ICalamityMultipart calamityMultipart) {
            LivingEntity res=partToHead.computeIfAbsent(calamityMultipart,this);
            if(res!=null){
                SporeMaxHealth pending = entityMaxHeeaafastth.get(entity);
                if (pending != null && pending.hasLocalBonuses()) {
                    transferPartBonuses(entity, res);
                }
                return res;
            }
        }
        return entity;
    }

    private synchronized void transferPartBonuses(LivingEntity part, LivingEntity head) {
        SporeMaxHealth pending = entityMaxHeeaafastth.get(part);
        if (pending != null && pending.hasLocalBonuses()) {
            entityMaxHeeaafastth.actualPut(part, new SporeMaxHealth(pending.base(), null, null));
            updateMaximum(head, maximumBeforeWrite(head).inheritMissing(pending));
        }
    }

    @Override
    public LivingEntity apply(ICalamityMultipart part) {
        return part.getCalamityHead();
    }

    private SporeMaxHealth readAttributeMaxHealth(LivingEntity entity) {
        if (entity == null || entity.isRemoved()) {
            return new SporeMaxHealth(0.0f, null, null);
        }
        try {
            return SporeMaxHealth.fromAttribute(entity.getAttribute(Attributes.MAX_HEALTH));
        } catch (Throwable ignored) {
            return new SporeMaxHealth(1.0f, null, null);
        }
    }

    @Override
    public void hurrt(LivingEntity entity, DamageSource source, float amount){
        hurrt0(entity,source,amount);
    }
    private void hurrt0(LivingEntity entity,DamageSource source,float amount){
        setHeeaafastth(entity, Mth.clamp(getHeeaafastth(entity)-amount,0.0f,getMaxHeeaafastth(entity)));
        if(entity instanceof IFakeDataHealthEntity fakeHealth){
            fakeHealth.hurtDellta(amount);
        }
        entity.getCombatTracker().recordDamage(source,amount);
        Entity sourceEntity = source.getEntity();
        if (sourceEntity instanceof LivingEntity liv) {
            entity.setLastHurtByMob(liv);
        }
        if(sourceEntity instanceof Player player){
            entity.setLastHurtByPlayer(player);
        }
        if(EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity)<=0.0f){
            EntityHeealuthManager.INSTANCE.killEntity(entity,source);
        }
    }

    @Override
    public void updateIFrameTick(LivingEntity entity) {
        int iTick = getIffranemeTicgk(entity);
        if(iTick<10) {
            setIffranemeTicgk(entity, iTick + 1);
        }
    }
    // 每隔五秒清除死亡实体
    private int tickCount = 100;

    @Override
    public void tick() {
        tickCount--;
        if (tickCount <= 0) {
            ISporeIterator<Map.Entry<LivingEntity, IFloatEntry>> iterator = (ISporeIterator<Map.Entry<LivingEntity, IFloatEntry>>) etiHeuahMape.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<LivingEntity, IFloatEntry> entry = iterator.next();
                LivingEntity entity = entry.getKey();
                if (entity == null || entity.isRemoved() && entity.level.getEntity(entity.id) != entity) {
                    iterator.actualRemove();
                    if (entity != null) {
                        entityMaxHeeaafastth.actualRemove(entity);
                    }
                    if(entity instanceof ICalamityMultipart part){
                        partToHead.remove(part);
                    }
                    if(entity instanceof Proto proto&&!proto.level.isClientSide){
                        SporeSavedData.removeProto(proto);
                    }
                    if(entity instanceof Protector protector&&!protector.level.isClientSide){
                        SporeSavedData.removeProtector(protector);
                    }
                }
            }
            for (Map.Entry<ICalamityMultipart, LivingEntity> entry : partToHead.entrySet()) {
                ICalamityMultipart part = entry.getKey();
                LivingEntity head = entry.getValue();
                if (head == null
                        || head.isRemoved()
                        || part instanceof Entity partEntity && partEntity.isRemoved()) {
                    if (head == null) {
                        partToHead.remove(part);
                    } else {
                        partToHead.remove(part, head);
                    }
                }
            }
            tickCount = 100;
        }
    }

    private static final class SporeEntityHealthJudge implements BiFunction<LivingEntity, IFloatEntry, IFloatEntry> {
        private static final Class<? extends BiFunction<LivingEntity, IFloatEntry, IFloatEntry>> entityHealthJudgeClass= (Class<? extends BiFunction<LivingEntity, IFloatEntry, IFloatEntry>>) BytecodeUtil.resolveHiddenClassOrSelf(
                SporeEntityHealthJudge.class,
                ISporeEntityHealth.class
        );
        private static MethodHandle constructor;
        static {
            constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    constructor,
                    entityHealthJudgeClass,
                    SporeEntityHealthJudge.class,
                    ISporeEntityHealth.class
            );
        }
        public static BiFunction<LivingEntity, IFloatEntry, IFloatEntry> newInstance(ISporeEntityHealth manager){
            constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    constructor,
                    entityHealthJudgeClass,
                    SporeEntityHealthJudge.class,
                    ISporeEntityHealth.class
            );
            try{
                if (constructor != null) {
                    return (BiFunction<LivingEntity, IFloatEntry, IFloatEntry>) constructor.invoke(manager);
                }
            } catch (Throwable e) {
                LogUtil.errorf("failed to init SporeEntityHealthJudge, %s",e.getMessage());
                LogUtil.printStackTrace(e);
            }
            return new SporeEntityHealthJudge(manager);
        }
        private final ISporeEntityHealth manager;

        private SporeEntityHealthJudge(ISporeEntityHealth manager) {
            this.manager = manager;
        }

        @Override
        public IFloatEntry apply(LivingEntity entity, IFloatEntry mapValue) {
            float value = FloatEntry.INSTANCE.getFloatValue(mapValue, Float.NaN);
            if (mapValue == null || Float.isNaN(value)) {
                if (entity == null || entity.isRemoved()) {
                    return FloatEntry.INSTANCE.newInstance(0.0f);
                }
                return FloatEntry.INSTANCE.newInstance(manager.getMaxHeeaafastth(entity));
            }
            return mapValue;
        }
    }

    static{
        Class<? extends ISporeEntityHealth>[] managerClass=new Class[1];
        INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
                managerClass,
                ISporeEntityHealth.class,
                SporeEntityHeeaafastthManager.class,
                new Class<?>[0]
        );
        if(managerClass[0]!=null){
            ClassReflectionUtil.removeCachedReflectionData(managerClass[0]);
        }
        ClassReflectionUtil.removeCachedReflectionData(SporeEntityHeeaafastthManager.class);
    }
}
