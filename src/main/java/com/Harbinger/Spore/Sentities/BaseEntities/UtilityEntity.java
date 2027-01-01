package com.Harbinger.Spore.Sentities.BaseEntities;

import com.Harbinger.Spore.Compat.srps.SRPJudge;
import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.customEntityData.SporeEntityData;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.StackTraceUtil;
import com.Harbinger.Spore.Core.utils.effects.NoSRPEffectMapProxy;
import com.Harbinger.Spore.ExtremelySusThings.Utilities;
import com.Harbinger.Spore.Sentities.AI.CalamitiesAI.NoLOSNearestAttackableTargetGoal;
import com.Harbinger.Spore.Sentities.AI.HurtTargetGoal;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.target.NearestAttackableTargetGoal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.registries.ForgeRegistries;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

public class UtilityEntity extends PathfinderMob implements ICustomLifeCycleEntity, IEventTickable,CustomTargetEntity {
    private static final EntityDataAccessor<Pose> POOSE= SynchedEntityData.defineId(UtilityEntity.class, EntityDataSerializers.POSE);
    @Nullable
    private LivingEntity sporeTarget;

    protected UtilityEntity(EntityType<? extends PathfinderMob> type, Level level) {
        super(type, level);
        this.activeEffects = NoSRPEffectMapProxy.newInstance(this.activeEffects);
        initCustom();
    }
    protected boolean shouldDespawnInPeaceful() {
        return true;
    }
    public List<? extends String> getDropList(){
        return List.of();
    }

    @Override
    @Nullable
    public LivingEntity getTarget() {
        return this.sporeTarget;
    }
    @Override
    @Nullable
    public LivingEntity getCustomTarget() {
        return this.sporeTarget;
    }

    @Override
    public void setTarget(@Nullable LivingEntity target) {
        if (SporeJudge.isSporeEntity(target)) {
            return;
        }
        this.sporeTarget = target;
    }

    @Override
    public void setPose(Pose p_20125_) {
        if(SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this)>0.0f&&
                p_20125_==Pose.DYING){
            return;
        }
        this.entityData.set(POOSE, p_20125_);
    }
    @Override
    public Pose getPose() {
        Pose res=this.entityData.get(POOSE);
        if(SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this)>0.0f&&
                res==Pose.DYING){
            return Pose.STANDING;
        }
        return res;
    }
    @Override
    public boolean hasPose(Pose p_217004_) {
        return this.getPose() == p_217004_;
    }
    @Override
    protected void defineSynchedData() {
        super.defineSynchedData();
        this.entityData= SporeEntityData.newInstance(this,this.entityData);
        this.entityData.define(POOSE, Pose.STANDING);
    }

    @Override
    public boolean doHurtTarget(Entity entity) {
        float f = (float) this.getAttributeValue(Attributes.ATTACK_DAMAGE);
        float f1 = (float) this.getAttributeValue(Attributes.ATTACK_KNOCKBACK);
        if (entity instanceof LivingEntity) {
            f += EnchantmentHelper.getDamageBonus(this.getMainHandItem(), ((LivingEntity) entity).getMobType());
            f1 += (float) EnchantmentHelper.getKnockbackBonus(this);
        }

        int i = EnchantmentHelper.getFireAspect(this);
        if (i > 0) {
            entity.setSecondsOnFire(i * 4);
        }

        boolean flag = entity.hurt(getCustomDamage(this), f);
        if (flag) {
            if (f1 > 0.0F && entity instanceof LivingEntity livingEntity) {
                livingEntity.knockback((double) (f1 * 0.5F), (double) Mth.sin(this.getYRot() * ((float) Math.PI / 180F)), (double) (-Mth.cos(this.getYRot() * ((float) Math.PI / 180F))));
                this.setDeltaMovement(this.getDeltaMovement().multiply(0.6D, 1.0D, 0.6D));
            }

            this.doEnchantDamageEffects(this, entity);
            this.setLastHurtMob(entity);
        }
        if (entity instanceof Player player) {
            this.maybeDisableShield(player, this.getMainHandItem(), player.isUsingItem() ? player.getUseItem() : ItemStack.EMPTY);
        }
        return flag;
    }

    public void maybeDisableShield(Player p_21425_, ItemStack p_21426_, ItemStack p_21427_) {
        if (!p_21426_.isEmpty() && !p_21427_.isEmpty() && p_21426_.getItem() instanceof AxeItem && p_21427_.is(Items.SHIELD)) {
            float f = 0.25F + (float)EnchantmentHelper.getBlockEfficiency(this) * 0.05F;
            if (this.random.nextFloat() < f) {
                p_21425_.getCooldowns().addCooldown(Items.SHIELD, 100);
                this.level().broadcastEntityEvent(p_21425_, (byte)30);
            }
        }

    }
    @Override
    public boolean addEffect(MobEffectInstance instance, @org.jetbrains.annotations.Nullable Entity entity) {
        return !SRPJudge.isSRPEffect(instance.getEffect())&&super.addEffect(instance, entity);
    }
    @Override
    public boolean canBeAffected(MobEffectInstance eff) {
        return !SRPJudge.isSRPEffect(eff.getEffect())&&super.canBeAffected(eff);
    }
    @Override
    public boolean hasEffect(MobEffect eff) {
        return !SRPJudge.isSRPEffect(eff)&&this.activeEffects.containsKey(eff);
    }
    @Override
    @javax.annotation.Nullable
    public MobEffectInstance getEffect(MobEffect eff) {
        return SRPJudge.isSRPEffect(eff)?null:this.activeEffects.get(eff);
    }
    @Override
    public void forceAddEffect(MobEffectInstance p_147216_, @javax.annotation.Nullable Entity p_147217_) {
        if(SRPJudge.isSRPEffect(p_147216_.getEffect())){
            return;
        }
        super.forceAddEffect(p_147216_, p_147217_);
    }
    @Override
    public void onEffectAdded(MobEffectInstance p_147190_, @javax.annotation.Nullable Entity p_147191_) {
        if(SRPJudge.isSRPEffect(p_147190_.getEffect())){
            return;
        }
        super.onEffectAdded(p_147190_, p_147191_);
    }
    @Override
    public void tickDeath(){
        if(SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this)>0.0f){
            return;
        }
        super.tickDeath();
    }
    @Override
    public void sendEffectToPassengers(MobEffectInstance p_289695_) {
        if(SRPJudge.isSRPEffect(p_289695_.getEffect())){
            return;
        }
        super.sendEffectToPassengers(p_289695_);
    }
    @Override
    public void onEffectUpdated(MobEffectInstance p_147192_, boolean p_147193_, @javax.annotation.Nullable Entity p_147194_) {
        if(SRPJudge.isSRPEffect(p_147192_.getEffect())){
            return;
        }
        super.onEffectUpdated(p_147192_, p_147193_, p_147194_);
    }
    public DamageSource getCustomDamage(LivingEntity entity){
        return this.damageSources().mobAttack(this);
    }

    @Override
    public SoundSource getSoundSource() {
        return SoundSource.HOSTILE;
    }

    @Override
    public LivingEntity entity() {
        return this;
    }
    @Override
    public boolean hurt(DamageSource source, float amount) {
        return livingEntityHurt(source, amount);
    }
    @Override
    public void actuallyHurt(DamageSource source, float amount) {
        actualHurt(source, amount);
    }
    @Override
    public float livingEntityActuallyHurt(DamageSource source, float amount) {
        return actualHurt(source, amount);
    }

    @Override
    public void heal(float amount) {
        healSelf(amount);
    }

    @Override
    public void tick() {
        super.tick();
        tickCustomLifeCycle();
        tickEventBus();
        if(tickCount%200==0){
            ClassReflectionUtil.removeSpecialFieldsCache(UtilityEntity.class,"sporeTarget");
        }
    }

    @Override
    public void onRemovedFromWorld() {
        onRemoved();
    }

    @Override
    public void die(DamageSource source) {
        if (SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this) > 0.0f) {
            return;
        }
        super.die(source);
    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        addSaveData(tag);
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        readSaveData(tag);
    }


    public Predicate<LivingEntity> TARGET_SELECTOR = (entity) -> {
        return Utilities.TARGET_SELECTOR.Test(entity);
    };

    protected void addTargettingGoals(){
        this.goalSelector.addGoal(2, new HurtTargetGoal(this ,livingEntity -> {return TARGET_SELECTOR.test(livingEntity);}, Infected.class).setAlertOthers(Infected.class));
        this.targetSelector.addGoal(1, new NearestAttackableTargetGoal<>
                (this, LivingEntity.class,  true,livingEntity -> livingEntity instanceof Player || SConfig.SERVER.whitelist.get().contains(livingEntity.getEncodeId())){
            @Override
            protected AABB getTargetSearchArea(double value) {
                return this.mob.getBoundingBox().inflate(value, value, value);
            }
        });
        this.targetSelector.addGoal(1, new NearestAttackableTargetGoal<>
                (this, LivingEntity.class,  true, livingEntity -> SConfig.SERVER.at_mob.get() && TARGET_SELECTOR.test(livingEntity)){
            @Override
            protected AABB getTargetSearchArea(double value) {
                return this.mob.getBoundingBox().inflate(value, value, value);
            }
        });
    }
    @Override
    public boolean canAttack(LivingEntity target) {
        Player player = SporeJudge.asRealPlayer(target);
        if(player != null){
            return player.isAlive()&&!EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(player)&&level().getDifficulty() != Difficulty.PEACEFUL;
        }
        if(SporeJudge.isSporeEntity(target)){
            return false;
        }
        return StackTraceUtil.isBadModName(target.getClass().getName())&&EntityHeealuthManager.INSTANCE.rawIsAlliive(target)
                || target.canBeSeenAsEnemy();
    }
    @Override
    public void dropCustomDeathLoot(DamageSource source, int val, boolean bool) {
        super.dropCustomDeathLoot(source, val, bool);
        if (getDropList() == null){return;}
        if (!getDropList().isEmpty()){
            for (String str : getDropList()){
                String[] string = str.split("\\|" );
                ItemStack itemStack = new ItemStack(Objects.requireNonNull(ForgeRegistries.ITEMS.getValue(new ResourceLocation(string[0]))));
                int m = 1;
                if (Integer.parseUnsignedInt(string[2]) == Integer.parseUnsignedInt(string[3])){
                    int o = Integer.parseUnsignedInt(string[3]);
                    m = val > 0 ? random.nextInt(o,o+val) : o;

                } else {if (Integer.parseUnsignedInt(string[2]) >= 1 && Integer.parseUnsignedInt(string[2]) >= 1){
                    int v1 = Integer.parseUnsignedInt(string[2]);
                    int v2 = Integer.parseUnsignedInt(string[3]);
                    float e = m * (0.15f * val);
                    int i = e > val ? (int) e : val;
                    m = random.nextInt(v1, v2+i);
                }}
                int value = Integer.parseUnsignedInt(string[1])+(val*10);
                if (Math.random() < (value / 100F)) {
                    itemStack.setCount(m);
                    ItemEntity item = new ItemEntity(level(), this.getX() , this.getY(),this.getZ(),itemStack);
                    item.setPickUpDelay(10);
                    level().addFreshEntity(item);}}
        }
    }

    protected boolean Cold(){
        BlockPos pos = new BlockPos(this.getBlockX(),this.getBlockY(),this.getBlockZ());
        Biome biome = level().getBiome(pos).value();
        return SConfig.SERVER.weaktocold.get() && biome.getBaseTemperature() <= 0.2;
    }

    public String getMutation(){
        return null;
    }
}
