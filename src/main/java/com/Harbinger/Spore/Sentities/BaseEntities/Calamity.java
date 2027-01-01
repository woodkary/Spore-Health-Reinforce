package com.Harbinger.Spore.Sentities.BaseEntities;

import com.Harbinger.Spore.Compat.srps.SRPJudge;
import com.Harbinger.Spore.Core.*;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.attack.SporeAttackUtil;
import com.Harbinger.Spore.Core.utils.effects.NoSRPEffectMapProxy;
import com.Harbinger.Spore.Damage.SdamageTypes;
import com.Harbinger.Spore.ExtremelySusThings.ChunkLoaderHelper;
import com.Harbinger.Spore.ExtremelySusThings.MatriarchDataStorage;
import com.Harbinger.Spore.ExtremelySusThings.SporeSavedData;
import com.Harbinger.Spore.ExtremelySusThings.Utilities;
import com.Harbinger.Spore.Sentities.*;
import com.Harbinger.Spore.Sentities.AI.CalamitiesAI.CalamityVigilCall;
import com.Harbinger.Spore.Sentities.AI.CalamitiesAI.InstantKillGoal;
import com.Harbinger.Spore.Sentities.AI.CalamitiesAI.SporeBurstSupport;
import com.Harbinger.Spore.Sentities.AI.CalamityPathNavigation;
import com.Harbinger.Spore.Sentities.Calamities.Howitzer;
import com.Harbinger.Spore.Sentities.Calamities.Stahlmorder;
import com.Harbinger.Spore.Sentities.Calamities.Verfalldrachen;
import com.Harbinger.Spore.Sentities.MovementControls.CalamityMovementControl;
import com.Harbinger.Spore.Sentities.MovementControls.SmoothLookControl;
import com.Harbinger.Spore.Sentities.Organoids.Mound;
import com.Harbinger.Spore.Sentities.Utility.CorpseEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fluids.FluidType;
import net.minecraftforge.network.NetworkHooks;
import net.minecraftforge.registries.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.*;

import static com.Harbinger.Spore.ExtremelySusThings.Utilities.biomass;

public class Calamity extends UtilityEntity implements Enemy, ArmorPersentageBypass, ChunkLoaderMob, ColdWeakness, IDieWithDiscardEntity, IFakeDataHealthEntity {
    public static final EntityDataAccessor<Integer> KILLS = SynchedEntityData.defineId(Calamity.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<Integer> MUTATION = SynchedEntityData.defineId(Calamity.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<BlockPos> SEARCH_AREA = SynchedEntityData.defineId(Calamity.class, EntityDataSerializers.BLOCK_POS);
    public static final EntityDataAccessor<Boolean> ROOTED = SynchedEntityData.defineId(Calamity.class, EntityDataSerializers.BOOLEAN);
    public static final EntityDataAccessor<Float> DATA_HEALTH = SynchedEntityData.defineId(Calamity.class, EntityDataSerializers.FLOAT);
    protected int breakCounter;
    private int stun = 0;
    private int crushingTick = 0;

    public void setInstantKillRemain(int instantKillRemain) {
        this.instantKillRemain = instantKillRemain;
    }

    private int instantKillRemain = 0;
    private int damageAdaptationCount;
    private boolean isSpecialDeaf;
    private Vec3 lastLegalPosition = Vec3.ZERO;

    public Calamity(EntityType<? extends PathfinderMob> type, Level level) {
        super(type, level);
        this.activeEffects = NoSRPEffectMapProxy.newInstance(this.activeEffects);
        this.setPathfindingMalus(BlockPathTypes.DANGER_FIRE, 16.0F);
        this.setPathfindingMalus(BlockPathTypes.DAMAGE_FIRE, -1.0F);
        this.setPathfindingMalus(BlockPathTypes.DANGER_OTHER, 16.0F);
        this.setPathfindingMalus(BlockPathTypes.DANGER_OTHER, -1.0F);
        this.setPathfindingMalus(BlockPathTypes.DANGER_POWDER_SNOW, 16.0F);
        this.setPathfindingMalus(BlockPathTypes.DANGER_POWDER_SNOW, -1.0F);
        this.navigation = new CalamityPathNavigation(this,level);
        this.moveControl = new CalamityMovementControl(this,20);
        this.lookControl = new SmoothLookControl(this, 3.0f, 2.0f, 0.35f);
        this.xpReward = 50;
        this.setLegalPosition(Vec3.ZERO);
        this.initDATA_HEALTH_IDToZero();
        ClassReflectionUtil.removeSpecialFieldsCache(Calamity.class,"isSpecialDeaf","lastLegalPosition");
    }

    protected int calculateFallDamage(float p_149389_, float p_149390_) {
        return super.calculateFallDamage(p_149389_, p_149390_) - 25;
    }
    @Override
    public void setRemoved(RemovalReason reason) {
        if(SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this)>0.0f&&!isSpecialDefasd()&&StackTraceUtil.isCallFromOther()){
            DamageSource source = this.lastDamageSource != null ? this.lastDamageSource : this.damageSources().cactus();
            specialDee(source);
            HeasdalthUtil.INSTANCE.genericDie(this, source);
        }
        super.setRemoved(reason);
    }

    public void setStun(int i) {
        stun = i;
    }

    public boolean isStunned() {
        return stun > 0;
    }

    public void setCrushingTick(int ticks) {
        this.crushingTick = ticks;
    }
    @Override
    public void kill(){
        SporeEntityHeeaafastthManager.INSTANCE.setIffranemeTicgk(this,0);
    }
    public boolean doHurtTarget(Entity entity) {
        if (super.doHurtTarget(entity)) {
            if (entity instanceof LivingEntity livingEntity) {
                Utilities.doCustomModifiersAfterEffects(this,livingEntity);
                livingEntity.addEffect(new MobEffectInstance(Seffects.MYCELIUM.get(), 600, 1), this);
            }
            return true;
        } else {
            return false;
        }
    }
    @Override
    public DamageSource getCustomDamage(LivingEntity entity) {
        if (Math.random() < 0.5){
            return SdamageTypes.calamity_damage1(this);
        }else if (Math.random() < 0.5){
            return SdamageTypes.calamity_damage2(this);
        }
        return SdamageTypes.calamity_damage3(this);
    }

    @Override
    public void setTarget(@Nullable LivingEntity p_21544_) {
        if (SporeJudge.isSporeEntity(p_21544_)) {
            return;
        }
        super.setTarget(p_21544_);
        if (isRooted()){this.setRooted(false);}
    }

    protected void tickPart(CalamityMultipart part, double e, double i, double o) {
        part.setPos(this.getX() + e, this.getY() + i, this.getZ() + o);
    }
    protected void tickPart(CalamityMultipart part, Vec3 vec3i) {
        Vec3 vec3 = (vec3i).yRot(-this.getYRot() * ((float)Math.PI / 180F) - ((float)Math.PI / 2F));
        part.setPos(this.getX() + vec3.x, this.getY() + vec3.y, this.getZ() + vec3.z);
    }
    protected void tickPart(CalamityMultipart part, Vec3 vec3i,double Y) {
        Vec3 vec3 = (vec3i).yRot(-this.getYRot() * ((float)Math.PI / 180F) - ((float)Math.PI / 2F));
        part.setPos(this.getX() + vec3.x, this.getY() + Y, this.getZ() + vec3.z);
    }

    @Override
    public void awardKillScore(Entity entity, int i, DamageSource damageSource) {
        AttributeInstance armor = this.getAttribute(Attributes.ARMOR);
        this.entityData.set(KILLS, entityData.get(KILLS) + 1);
        if (canCalcify(entity) && armor != null){
            armor.setBaseValue(armor.getValue()+1);
        }
        super.awardKillScore(entity, i, damageSource);
    }

    public void travel(Vec3 p_32858_) {
        if (this.isEffectiveAi() && this.isInFluidType()) {
            this.moveRelative(0.1F, p_32858_);
            this.move(MoverType.SELF, this.getDeltaMovement());
            this.setDeltaMovement(this.getDeltaMovement().scale(0.7D));
            if (this.getTarget() == null) {
                this.setDeltaMovement(this.getDeltaMovement().add(0.0D, -0.005D, 0.0D));
            }
        } else {
            super.travel(p_32858_);
        }

    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        tag.putInt("kills", entityData.get(KILLS));
        tag.putInt("mutation", entityData.get(MUTATION));
        tag.putBoolean("rooted", entityData.get(ROOTED));
        tag.putInt("AreaX", this.getSearchArea().getX());
        tag.putInt("AreaY", this.getSearchArea().getY());
        tag.putInt("AreaZ", this.getSearchArea().getZ());
        tag.putInt("adaptationCount", this.getDamageAdaptationCount());
        addFakeAdditionalData(tag);
        addAdditionalLegalPositionData(tag);
    }

    public void setMutationColor(){
        int value =colorMap().isEmpty() ? 0 : Utilities.mixColors(colorMap());
        this.entityData.set(MUTATION,value);
    }
    public int getMutationColor(){
        return entityData.get(MUTATION);
    }
    Map<Integer, Float> colorMap(){
        Map<Integer, Float> values = new HashMap<>();
        float toxic = getAtLevel(this.getAttribute(SAttributes.TOXICITY.get()));
        float rejuvenation = getAtLevel(this.getAttribute(SAttributes.REJUVENATION.get()));
        float local = getAtLevel(this.getAttribute(SAttributes.LOCALIZATION.get()));
        float laceration = getAtLevel(this.getAttribute(SAttributes.LACERATION.get()));
        float corrosive = getAtLevel(this.getAttribute(SAttributes.CORROSIVES.get()));
        float ballistic = getAtLevel(this.getAttribute(SAttributes.BALLISTIC.get()));
        float grinding = getAtLevel(this.getAttribute(SAttributes.GRINDING.get()));
        if (toxic > 0){values.put(-16751104,toxic);}
        if (rejuvenation > 0){values.put(-10092442,rejuvenation);}
        if (local > 0){values.put(-6711040,local);}
        if (laceration > 0){values.put(-65536,laceration);}
        if (corrosive > 0){values.put(-13369549,corrosive);}
        if (ballistic > 0){values.put(-10066330,ballistic);}
        if (grinding > 0){values.put(-16764058,grinding);}
        return values;
    }
    public float getAtLevel(AttributeInstance instance){
        if (instance != null){
            return (float) instance.getValue();
        }
        return 0;
    }

    @Override
    public boolean isPushable() {
        return false;
    }

    @Override
    public boolean isPushedByFluid(FluidType type) {
        return false;
    }

    public void setSearchArea(BlockPos blockPos) {
        if (!blockPos.equals(this.getSearchArea())) {
            if (this.getNavigation() instanceof CalamityPathNavigation navigation) {
                navigation.resetTaskNavigation();
            } else {
                this.getNavigation().stop();
            }
        }
        this.entityData.set(SEARCH_AREA, blockPos.immutable());
    }

    public BlockPos getSearchArea() {
        return this.entityData.get(SEARCH_AREA);
    }

    public void setKills(Integer count) {
        entityData.set(KILLS, count);
    }

    public int getKills() {
        return entityData.get(KILLS);
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        entityData.set(KILLS, tag.getInt("kills"));
        entityData.set(MUTATION, tag.getInt("mutation"));
        entityData.set(ROOTED, tag.getBoolean("rooted"));
        int i = tag.getInt("AreaX");
        int j = tag.getInt("AreaY");
        int k = tag.getInt("AreaZ");
        this.setSearchArea(new BlockPos(i, j, k));
        if (tag.contains("adaptationCount")) {
            this.setDamageAdaptationCount(tag.getInt("adaptationCount"));
        }
        readFakeHealthData(tag);
        readAdditionalLegalPositionData(tag);
    }

    protected void defineSynchedData() {
        super.defineSynchedData();
        this.entityData.define(ROOTED, false);
        this.entityData.define(KILLS, 0);
        this.entityData.define(MUTATION, 0);
        this.entityData.define(SEARCH_AREA, BlockPos.ZERO);
        this.entityData.define(DATA_HEALTH, 0.0f);
    }
    public boolean canCalcify(Entity entity){
        return entity.getType().is(EntityTypeTags.SKELETONS);
    }

    @Override
    public boolean removeWhenFarAway(double distanceToClosestPlayer) {
        return false;
    }

    @Override
    public void setHealth(float newHealth) {

    }

    public boolean isRooted(){
        return entityData.get(ROOTED);
    }
    public void setRooted(boolean value){
        entityData.set(ROOTED,value);
    }

    @Override
    public void registerGoals() {
        this.goalSelector.addGoal(1, new GoToLocation(this, 1.1));
        this.addTargettingGoals();
        this.goalSelector.addGoal(7,new CalamityVigilCall(this));
        this.goalSelector.addGoal(10,new InstantKillGoal(this));
    }
    public double getDamageCap(){
        return 0;
    }

    public float modifyDamage(DamageSource source, float amount) {
        if (source == null) return amount;
        if (!(source.is(DamageTypes.EXPLOSION) || source.is(DamageTypes.PLAYER_EXPLOSION))) {
            return amount;
        }
        if (amount <= 0f || !Float.isFinite(amount)) {
            return amount;
        }

        AttributeInstance ballistic = this.getAttribute(SAttributes.BALLISTIC.get());
        if (ballistic == null) {
            return amount;
        }

        double level = ballistic.getValue();

        if (!Double.isFinite(level)) {
            return amount;
        }
        level = Mth.clamp(level, 0.0, 64.0);

        double reductionLevels = level - 5.0;
        if (reductionLevels <= 0.0) {
            return amount;
        }
        double multiplier = 1.0 - (reductionLevels * 0.1);

        multiplier = Mth.clamp(multiplier, 0.0, 1.0);

        if (multiplier <= 0.0) {
            return 0f;
        }
        return (float) (amount * multiplier);
    }

    @Override
    public boolean hurt(DamageSource source, float amount) {
        if(SporeEntityHeeaafastthManager.INSTANCE.isInvul(this,source)){
            return false;
        }
        amount = modifyDamage(source, amount);
        if (amount <= 0.0f) {
            return false;
        }
        setRooted(false);
        if (this.getRandom().nextInt(20) == 0){
            this.grief(this.getBoundingBox().inflate(this.setInflation(),0.0,this.setInflation()));
        }
        if (source.is(DamageTypes.FREEZE) && Math.random() < 0.2f){
            Calamity.forceStart(findGoal(this, SporeBurstSupport.class));
        }
        if(amount < 10000 && amount > getDamageCap() && getDamageCap() > 0){
            return super.hurt(source, (float) getDamageCap());
        }
        return super.hurt(source, amount);
    }
    private static final String GOAL_START_OBFUSCATED_NAME = "m_8056_";
    private static final String GOAL_START_DEOBFUSCATED_NAME = "start";
    private static MethodHandle startMethodHandle;
    private static boolean startMethodHandleLookupAttempted;
    private static Method startReflectMethod;
    private static boolean startReflectMethodLookupAttempted;

    public static void forceStart(Goal goal) {
        if (goal == null) {
            return;
        }
        if (invokeStartMethodHandle(goal)) {
            return;
        }
        if (invokeStartReflectively(goal)) {
            return;
        }
        goal.start();
    }

    private static boolean invokeStartMethodHandle(Goal goal) {
        MethodHandle handle = getStartMethodHandle();
        if (handle == null) {
            return false;
        }
        try {
            handle.invoke(goal);
            return true;
        } catch (Throwable throwable) {
            LogUtil.errorf("can't invoke Goal start MethodHandle: %s", throwable.getMessage());
            return false;
        }
    }

    private static MethodHandle getStartMethodHandle() {
        if (startMethodHandleLookupAttempted) {
            return startMethodHandle;
        }
        startMethodHandleLookupAttempted = true;
        startMethodHandle = findStartMethodHandle(GOAL_START_OBFUSCATED_NAME);
        if (startMethodHandle == null) {
            startMethodHandle = findStartMethodHandle(GOAL_START_DEOBFUSCATED_NAME);
        }
        return startMethodHandle;
    }

    private static MethodHandle findStartMethodHandle(String name) {
        try {
            return ClassUtil.getLookup().findVirtual(Goal.class, name, MethodType.methodType(void.class));
        } catch (Throwable throwable) {
            LogUtil.logf("can't find Goal start MethodHandle with name %s: %s", name, throwable.getMessage());
            return null;
        }
    }

    private static boolean invokeStartReflectively(Goal goal) {
        Method method = getStartReflectMethod();
        if (method == null) {
            return false;
        }
        try {
            method.invoke(goal);
            return true;
        } catch (ReflectiveOperationException throwable) {
            LogUtil.errorf("can't invoke Goal start reflectively: %s", throwable.getMessage());
            return false;
        }
    }

    private static Method getStartReflectMethod() {
        if (startReflectMethodLookupAttempted) {
            return startReflectMethod;
        }
        startReflectMethodLookupAttempted = true;
        startReflectMethod = findStartReflectMethod(GOAL_START_OBFUSCATED_NAME);
        if (startReflectMethod == null) {
            startReflectMethod = findStartReflectMethod(GOAL_START_DEOBFUSCATED_NAME);
        }
        return startReflectMethod;
    }

    private static Method findStartReflectMethod(String name) {
        try {
            Method method = ClassReflectionUtil.getDeclaredMethod(Goal.class, name);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException throwable) {
            LogUtil.logf("can't find Goal start reflective method with name %s: %s", name, throwable.getMessage());
            return null;
        }
    }
    public static <T extends Goal> T findGoal(Mob mob, Class<T> goalClass) {
        for (WrappedGoal wrapped : mob.goalSelector.getAvailableGoals()) {
            if (goalClass.isInstance(wrapped.getGoal())) {
                return goalClass.cast(wrapped.getGoal());
            }
        }
        return null;
    }
    public  boolean tryToDigDown(){
        if (!BlockPos.ZERO.equals(this.getSearchArea()) && this.verticalCollisionBelow){
            double x = this.getSearchArea().getX() - this.getX();
            double z = this.getSearchArea().getZ() - this.getZ();
            return this.getSearchArea().getY() < this.getY() && (Math.abs(x) < 6) && (Math.abs(z) < 6);
        }
        return false;
    }

    public void relocateExitPoint(){
        BlockPos taskTarget = this.getSearchArea();
        if (this.level().isClientSide || BlockPos.ZERO.equals(taskTarget) || this.getTarget() != null) {
            return;
        }
        double x = taskTarget.getX() - this.getX();
        double z = taskTarget.getZ() - this.getZ();
        double heightDifference = taskTarget.getY() - this.getY();
        if (Math.abs(x) < 6 && Math.abs(z) < 6 && heightDifference > 4
                && this.getNavigation() instanceof CalamityPathNavigation navigation) {
            navigation.tryStartTemporaryExit(taskTarget.above());
        }
    }
    public double setInflation(){
        return 1.5;
    }

    public AABB getMiningHitbox(){
        if (!BlockPos.ZERO.equals(this.getSearchArea()) && this.getTarget() == null){
            if (this.getSearchArea().getY() < this.getY()){
                return this.getBoundingBox().inflate(this.setInflation(),0.0,this.setInflation()).move(0.0,-1.0,0.0);
            }else if (this.getSearchArea().getY() > this.getY()){
                return this.getBoundingBox().inflate(this.setInflation(),0.0,this.setInflation()).move(0.0,1.0,0.0);
            }else{
                return this.getBoundingBox().inflate(this.setInflation(),0.0,this.setInflation());
            }
        }
        return this.getBoundingBox().inflate(this.setInflation(),0.0,this.setInflation()).move(0.0,1.0,0.0);
    }

    protected void grief(AABB aabb){
        boolean flag = false;
        int speed = getDestroySpeed();
        for (BlockPos blockpos : BlockPos.betweenClosed(Mth.floor(aabb.minX), Mth.floor(aabb.minY), Mth.floor(aabb.minZ), Mth.floor(aabb.maxX), Mth.floor(aabb.maxY), Mth.floor(aabb.maxZ))) {
            BlockState blockstate = this.level().getBlockState(blockpos);
            if (blockstate.is(biomass)){
                flag = this.level().setBlock(blockpos, Sblocks.MEMBRANE_BLOCK.get().defaultBlockState(), 3) || flag;
                breakCounter = 0;
            }else{
                if (blockstate.getDestroySpeed(level(), blockpos) < speed && blockstate.getDestroySpeed(level(), blockpos) >= 0 && net.minecraftforge.event.ForgeEventFactory.getMobGriefingEvent(this.level(), this)) {
                    flag = this.level().destroyBlock(blockpos, false, this) || flag;
                    breakCounter = 0;
                }
            }
        }
    }
    public void ActivateAdaptation(){}

    public int getDamageAdaptationCount() {
        return damageAdaptationCount;
    }

    public void setDamageAdaptationCount(int damageAdaptationCount) {
        this.damageAdaptationCount = damageAdaptationCount;
    }

    @Override
    public void actuallyHurt(DamageSource source, float amount) {
        if (!source.is(DamageTypes.FREEZE)) {
            amount *= 1.0f - this.getDamageAdaptationCount() * 0.02f;
        }
        float actualDamage = actualHurt(source, amount);
        if (actualDamage > 0.0f) {
            hurtDellta(2.0f * actualDamage);
        }
    }
    @Override
    public float livingEntityActuallyHurt(DamageSource source, float amount) {
        if (!source.is(DamageTypes.FREEZE)) {
            amount *= 1.0f - this.getDamageAdaptationCount() * 0.02f;
        }
        float actualDamage = actualHurt(source, amount);
        if (actualDamage > 0.0f) {
            hurtDellta(2.0f * actualDamage);
        }
        return actualDamage;
    }

    @Override
    public void tick() {
        super.tick();
        tickLegalPosition();
        if(tickCount%200==0){
            ClassReflectionUtil.removeSpecialFieldsCache(Calamity.class,"isSpecialDeaf","lastLegalPosition");
        }
        if (this.crushingTick > 0 && !this.level().isClientSide) {
            boolean willPlaySound = this.crushingTick-- % 10 == 0;
            DamageSource source = getCustomDamage(this);
            for (LivingEntity living : this.level().getEntitiesOfClass(
                    LivingEntity.class,
                    this.getBoundingBox().inflate(6.0),
                    liv -> EntityHeealuthManager.INSTANCE.rawIsAlliive(liv) && !SporeJudge.isSporeEntity(liv)
                            && !(SporeJudge.isRealPlayer(liv) && EntityHeealuthManager.INSTANCE.isSpectatorOrCreative((Player) liv)))) {
                if (willPlaySound) {
                    SoundEvent soundEvent = this instanceof Stahlmorder ? Ssounds.STAHL_SLASH.get()
                            : this instanceof Howitzer ? Ssounds.LANDING.get()
                            : this instanceof Verfalldrachen ? Ssounds.VERFALL_ATTACK.get()
                            : Ssounds.SIEGER_BITE.get();
                    SporeAttackUtil.INSTANCE.playSound(this.level(), null, this.getX(), this.getY(), this.getZ(),
                            soundEvent, this.getSoundSource(), 1.0f, 1.0f);
                }
                if(SRPJudge.isSRPLikeEntity(living)){
                    float targetHealth=EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(living);
                    heal(targetHealth*0.3f);
                    SporeAttackUtil.INSTANCE.dealDamage(living, this, source, 0.005f*(living.getMaxHealth()+targetHealth));
                }else{
                    SporeAttackUtil.INSTANCE.dealDamage(living, this, source, 0.5f);
                }
            }
        }
        if (this.instantKillRemain > 0 &&
                !this.level().isClientSide &&
                --this.instantKillRemain<=0) {
            SporeAttackUtil.INSTANCE.playSound(this.level(), null, this.getX(), this.getY(), this.getZ(),
                    Ssounds.LANDING.get(), this.getSoundSource(), 1.0f, 1.0f);
            DamageSource source = getCustomDamage(this);
            for (LivingEntity living : this.level().getEntitiesOfClass(
                    LivingEntity.class,
                    this.getBoundingBox().inflate(16.0),
                    liv -> EntityHeealuthManager.INSTANCE.rawIsAlliive(liv) &&
                            (SRPJudge.isSRPEntity(liv)||Math.max(EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(liv),liv.getMaxHealth())>=10000.0f))) {
                EntityHeealuthManager.INSTANCE.killEntity(living, source);
            }
        }
        if (this.tickCount % 1200 == 0){
            setRooted(this.getTarget() == null && SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this) <= (this.getMaxHealth()*0.3) && onGround());
            if (isRooted()){this.setKills(getKills()+1);}
        }
        if (isRooted()){
            this.makeStuckInBlock(Blocks.AIR.defaultBlockState(), new Vec3(0, 1, 0));
        }
        if (!this.level().isClientSide && this.getRandom().nextInt(300) == 0 && !BlockPos.ZERO.equals(this.getSearchArea())){
            relocateExitPoint();
        }
        if (breakCounter < 80) {
            breakCounter++;
        } else {
            if ((this.getLastDamageSource() == this.damageSources().cactus() || this.getLastDamageSource() == this.damageSources().inWall() || this.horizontalCollision || tryToDigDown())) {
                this.grief(getMiningHitbox());
            }
        }
        if (stun > 0 && this.onGround() && this.level() instanceof ServerLevel serverLevel) {
            --stun;
            this.makeStuckInBlock(Blocks.AIR.defaultBlockState(), new Vec3(0, 1, 0));
            double x0 = this.getX() - (random.nextFloat() - 0.1) * 1.2D;
            double y0 = this.getY() + (random.nextFloat() - 0.25) * 1.25D * 5;
            double z0 = this.getZ() + (random.nextFloat() - 0.1) * 1.2D;
            serverLevel.sendParticles(Sparticles.BLOOD_PARTICLE.get(), x0, y0, z0, 4, 0, 0, 0, 1);
        }
        if (SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this) < this.getMaxHealth() && !this.hasEffect(MobEffects.REGENERATION) && this.getKills() > 0){
            int level = SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this) < this.getMaxHealth()/2 ? 1 : 0;
            int val = calculateHealing();
            int extra = Math.min(val, 4);
            this.addEffect(new MobEffectInstance(MobEffects.REGENERATION,600,level + extra));
            if (val >= 5){
                this.addEffect(new MobEffectInstance(MobEffects.ABSORPTION,1200,val-4));
            }
            this.setKills(this.getKills()-1);
        }
    }

    private int calculateHealing(){
        AttributeInstance toxic = this.getAttribute(SAttributes.REJUVENATION.get());
        if(toxic != null){
            double level = toxic.getValue();
            if (level < 1){
                return 0;
            }
            return (int) level;
        }
        return 0;
    }

    public int getDestroySpeed(){
        int addition = 0;
        AttributeInstance instance = this.getAttribute(SAttributes.GRINDING.get());
        if (instance != null){
            double value = instance.getValue();
            if (value > 5){
                addition = (int) (value - 5);
            }
        }
        return SConfig.SERVER.calamity_bd.get()+addition;
    }

    @Override
    public float amountOfDamage(float value) {
        float extra = 0;
        AttributeInstance penetration = this.getAttribute(SAttributes.LACERATION.get());
        if (penetration != null){
            double e = penetration.getValue();
            if (e >= 1){
                extra = (float) (e * 0.1f);
            }
        }
        AttributeInstance attack = this.getAttribute(Attributes.ATTACK_DAMAGE);
        return attack == null ? value : (float) (attack.getValue() * (0.2f + extra));
    }

    @Override
    public String getChunkId() {
        UUID ownerId = this.getUUID();
        return "calamity_" + ownerId + "_";
    }

    @Override
    public boolean shouldLoadChunk() {
        return SConfig.SERVER.calamity_chunk.get() && !BlockPos.ZERO.equals(this.getSearchArea());
    }

    @Override
    public int chunkLifeTicks() {
        return 20 * 30;
    }

    @Override
    public ColdEndurance getEndurance() {
        return ColdEndurance.CALAMITY;
    }

    public static class GoToLocation extends Goal {
        public final Calamity infected;
        public final double speed;
        public int tryTicks;

        public GoToLocation(Calamity infected1, double speed) {
            this.infected = infected1;
            this.speed = speed;
            this.setFlags(EnumSet.of(Flag.MOVE));
        }

        protected void moveMobToBlock() {
            if (this.infected.getNavigation() instanceof CalamityPathNavigation navigation && navigation.hasActiveDetour()) {
                return;
            }
            this.infected.getNavigation().moveTo((double) ((float) this.infected.getSearchArea().getX()) + 0.5D, (double) (this.infected.getSearchArea().getY() + 1), (double) ((float) this.infected.getSearchArea().getZ()) + 0.5D, 1);
        }

        @Override
        public boolean canUse() {
            return !BlockPos.ZERO.equals(this.infected.getSearchArea()) && infected.getTarget() == null;
        }

        @Override
        public void start() {
            this.moveMobToBlock();
            this.tryTicks = 0;
            super.start();
        }

        @Override
        public boolean canContinueToUse() {
            return !BlockPos.ZERO.equals(this.infected.getSearchArea()) && infected.getTarget() == null;
        }


        @Override
        public void tick() {
            super.tick();
            ++this.tryTicks;
            if (!BlockPos.ZERO.equals(this.infected.getSearchArea()) && shouldRecalculatePath()) {
                this.moveMobToBlock();
            }
            if (!BlockPos.ZERO.equals(this.infected.getSearchArea()) && this.infected.getSearchArea().distToCenterSqr(this.infected.position()) < 80.0) {
                infected.setSearchArea(BlockPos.ZERO);
                infected.SummonMound(infected);
                ChunkLoaderHelper.removeRequestsByPrefix(infected.getChunkId());
            }
        }

        public boolean shouldRecalculatePath() {
            return this.tryTicks % 40 == 0;
        }


        @Override
        public boolean requiresUpdateEveryTick() {
            return true;
        }
    }

    @Override
    public void die(DamageSource source) {
        if (SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this) > 0.0f) {
            return;
        }
        specialDee(source);
        this.discard();
    }

    @Override
    public void tickDeath() {
        if (SporeEntityHeeaafastthManager.INSTANCE.getHeeaafastth(this) > 0.0f) {
            return;
        }
        this.die(this.lastDamageSource != null ? this.lastDamageSource : this.damageSources().cactus());
    }

    @Override
    public boolean isSpecialDefasd() {
        return isSpecialDeaf;
    }

    @Override
    public boolean hasLegalPosition() {
        if (Double.isNaN(this.position.x) || Double.isNaN(this.position.y) || Double.isNaN(this.position.z)) {
            return false;
        }
        return this.lastLegalPosition().distanceTo(this.position) <= 5000.0F;
    }

    @Override
    public Vec3 lastLegalPosition() {
        return lastLegalPosition;
    }

    @Override
    public void setLegalPosition(Vec3 position) {
        this.lastLegalPosition = position;
    }

    @Override
    public void specialDee(DamageSource source) {
        isSpecialDeaf = true;
        if (this.level() instanceof ServerLevel serverLevel){
            double x0 = this.getX() - (random.nextFloat() - 0.1) * 3.2D;
            double y0 = this.getY() + (random.nextFloat() - 0.25) * 3.25D * 5;
            double z0 = this.getZ() + (random.nextFloat() - 0.1) * 3.2D;
            serverLevel.sendParticles(ParticleTypes.EXPLOSION_EMITTER, x0, y0, z0, 4, 0, 0, 0, 1);
        }
        this.playSound(Ssounds.CALAMITY_DEATH.get());
        super.die(source);
        summonBiomass();
    }
    private void SummonMound(Entity entity){
        Mound mound = new Mound(Sentities.MOUND.get(),entity.level());
        mound.moveTo(entity.getX(),entity.getY(),entity.getZ());
        mound.setMaxAge(4);
        entity.level().addFreshEntity(mound);
    }
    public SoundEvent getHurtSound(DamageSource p_34327_) {
        return Ssounds.CALAMITY_DAMAGE.get();
    }

    @Nullable
    @Override
    public SpawnGroupData finalizeSpawn(ServerLevelAccessor serverLevelAccessor, DifficultyInstance p_21435_, MobSpawnType p_21436_, @Nullable SpawnGroupData p_21437_, @Nullable CompoundTag p_21438_) {
        this.setDefaultAdaptation(serverLevelAccessor);
        this.setMutationColor();
        this.syncAtFinalizeSpawn();
        return super.finalizeSpawn(serverLevelAccessor, p_21435_, p_21436_, p_21437_, p_21438_);
    }

    public void setDefaultAdaptation(ServerLevelAccessor level){
        if (!MatriarchConfig.SERVER.evolveCalamities_wd.get()){
            return;
        }
        if (!(level instanceof ServerLevel serverLevel)){
            return;
        }
        SporeSavedData data = SporeSavedData.getDataLocation(serverLevel);
        boolean protoWorld = data != null && data.getAmountOfHiveminds() >= SConfig.SERVER.proto_spawn_world_mod.get();
        boolean matriarch = !MatriarchDataStorage.MATRIARCH_LIST.isEmpty();
        if (protoWorld || matriarch){
            ActivateAdaptation();
        }
    }
    @Override
    public boolean addEffect(MobEffectInstance instance, @org.jetbrains.annotations.Nullable Entity entity) {
        if (instance.getEffect().getCategory() == MobEffectCategory.HARMFUL && instance.getAmplifier() < 1){
            return false;
        }
        return super.addEffect(instance, entity);
    }
    public List<ItemStack> getDroppedItems(int val) {
        List<ItemStack> drops = new ArrayList<>();

        if (getDropList() == null || getDropList().isEmpty()) {
            return drops;
        }

        for (String str : getDropList()) {
            String[] parts = str.split("\\|");
            if (parts.length < 4) continue; // Safety check

            ResourceLocation itemId = new ResourceLocation(parts[0]);
            Item item = ForgeRegistries.ITEMS.getValue(itemId);
            if (item == null) continue;

            ItemStack stack = new ItemStack(item);
            int minCount = Integer.parseUnsignedInt(parts[2]);
            int maxCount = Integer.parseUnsignedInt(parts[3]);
            int chancePercent = Integer.parseUnsignedInt(parts[1]) + (val * 10);

            int quantity;
            if (minCount == maxCount) {
                quantity = val > 0 ? random.nextInt(maxCount, maxCount + val) : maxCount;
            } else if (minCount >= 1 && maxCount >= 1) {
                float scale = 1.0f + (0.15f * val);
                int adjustedMax = (int) (maxCount * scale);
                quantity = random.nextInt(minCount, adjustedMax + 1);
            } else {
                quantity = 1;
            }

            if (random.nextFloat() < (chancePercent / 100F)) {
                stack.setCount(quantity);
                drops.add(stack);
            }
        }

        return drops;
    }
    public List<HitboxesForParts> parts() {
        return List.of();
    }
    public boolean getAdaptation() {
        return false;
    }

    @Override
    public void dropCustomDeathLoot(DamageSource source, int val, boolean bool) {
        if (level().isClientSide()) {
            return;
        }

        List<ItemStack> loot = getDroppedItems(val);
        List<HitboxesForParts> partList = parts();
        if (partList.isEmpty() || loot.isEmpty()) {
            return;
        }

        int partCount = partList.size();

        List<List<ItemStack>> distributedLoot = new ArrayList<>();
        for (int i = 0; i < partCount; i++) {
            distributedLoot.add(new ArrayList<>());
        }

        for (ItemStack stack : loot) {
            int baseAmount = stack.getCount() / partCount;
            int remainder = stack.getCount() % partCount;

            for (int i = 0; i < partCount; i++) {
                int amount = baseAmount + (i < remainder ? 1 : 0);
                if (amount > 0) {
                    distributedLoot.get(i).add(stack.copyWithCount(amount));
                }
            }
        }
        summonCorpsePart(partCount,distributedLoot,partList);
    }
    public void summonCorpsePart(int partCount,List<List<ItemStack>> distributedLoot,List<HitboxesForParts> partList){
        for (int i = 0; i < partCount; i++) {
            CorpseEntity partEntity = new CorpseEntity(Sentities.CORPSE_PIECE.get(), level());
            for (ItemStack stack : distributedLoot.get(i)) {
                partEntity.addToInventory(stack);
            }
            partEntity.setColor(this.getMutationColor());
            partEntity.moveTo(this.position());
            partEntity.setDeltaMovement(new Vec3(
                    (random.nextDouble() - random.nextDouble()) * 0.9,
                    random.nextDouble() * 0.6 + 0.3,
                    (random.nextDouble() - random.nextDouble()) * 0.9
            ));

            partEntity.setOwnerAda(getAdaptation());
            partEntity.setCorpseType(partList.get(i).getID());

            level().addFreshEntity(partEntity);
        }
    }
    public HitboxesForParts calculateChance(HitboxesForParts part,float val){
        if (Math.random() < val){
            return part;
        }else {
            return null;
        }
    }
    private void summonBiomass(){
        if (level().isClientSide){
            return;
        }
        if (!hasLegalPosition()) {
            this.setPos(this.lastLegalPosition());
        }
        AABB aabb = this.getBoundingBox().inflate(1);
        for (BlockPos blockpos : BlockPos.betweenClosed(Mth.floor(aabb.minX), Mth.floor(aabb.minY), Mth.floor(aabb.minZ), Mth.floor(aabb.maxX), Mth.floor(aabb.maxY), Mth.floor(aabb.maxZ))) {
            BlockState blockState = level().getBlockState(blockpos);
            if (blockState.isAir() && Math.random() < 0.1f){
                BlockState state = states.get(random.nextInt(states.size()));
                FallingBlockEntity.fall(level(),blockpos,state);
            }
        }
    }
    private static final List<BlockState> states = List.of(Sblocks.BIOMASS_BLOCK.get().defaultBlockState()
    ,Sblocks.ROOTED_BIOMASS.get().defaultBlockState(),Sblocks.CALCIFIED_BIOMASS_BLOCK.get().defaultBlockState()
            ,Sblocks.SICKEN_BIOMASS_BLOCK.get().defaultBlockState(),Sblocks.REMAINS.get().defaultBlockState());

    @Override
    public LivingEntity self() {
        return this;
    }

    @Override
    public LivingEntity _this() {
        return this;
    }

    @Override
    public void setDefault0HllealthDelta(float delta) {
        this.entityData.set(DATA_HEALTH, delta);
    }

    @Override
    public float getDefault0HllealthDelta() {
        return this.entityData.get(DATA_HEALTH);
    }

    @Override
    public boolean isProtoOrCalamity() {
        return true;
    }
}
