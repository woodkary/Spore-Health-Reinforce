package com.Harbinger.Spore.Sitems.BaseWeapons;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.Seffects;
import com.Harbinger.Spore.Core.Senchantments;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Core.utils.attack.SporeAttackUtil;
import com.Harbinger.Spore.Core.utils.effects.SporeEffectsUtil;
import com.maha_fish.sporesrp.enchantment.ModEnchantments;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.Npc;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

public interface SporeWeaponData {
    String BASE_TAG = "agent";
    String MELEE_TAG = "mutant_damage";
    String MELEE_DURABILITY = "mutant_durability";
    String MAX_DURABILITY = "mutant_max_durability";
    String ENCHANTING = "mutant_enchanting";
    String MUTATION = "mutation";

    default boolean supportsWeaponDataFeatures() {
        return true;
    }

    static boolean hasWeaponDataFeatures(ItemStack stack) {
        return stack.getItem() instanceof SporeWeaponData data && data.supportsWeaponDataFeatures();
    }

    default boolean tooHurt(ItemStack stack){
        return supportsWeaponDataFeatures() && stack.getDamageValue() < stack.getMaxDamage() - 10;
    }
    default void addHealingInhibitRandom(LivingEntity target) {
        addHealingInhibitRandom(target, 0.3, 60);
    }
    default void addHealingInhibitRandom(LivingEntity target, double chance) {
        addHealingInhibitRandom(target, chance, 60);
    }
    default void addHealingInhibitRandom(LivingEntity target, double chance, int duration) {
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        if (target.random.nextDouble() < chance) {
            SporeEffectsUtil.INSTANCE.forceAddEffect(target,new MobEffectInstance(Seffects.HEALING_INHIBITION.get(), duration, 0),null);
        }
    }
    default boolean doASMRangeHurtOnSwing(ItemStack stack, LivingEntity attacker) {
        if (!supportsWeaponDataFeatures()) {
            return false;
        }
        if (!(attacker instanceof Player player)) {
            return false;
        }
        byte flag=0;
        //最低位代表SporeToolsMutations.BEZERK，第二位代表Senchantments.CRYOGENIC_ASPECT
        if(this.getVariant(stack) == SporeToolsMutations.BEZERK){
            flag|=1;
        }
        if(stack.getEnchantmentLevel(Senchantments.CRYOGENIC_ASPECT.get()) > 0){
            flag|=2;
        }
        //第3位代表真伤武器DamagePiercingModifier
        DamagePiercingModifier trueDamageWeapon=null;
        if(stack.getItem() instanceof DamagePiercingModifier mod){
            flag|=4;
            trueDamageWeapon=mod;
        }
        //第4位代表sporesrp的fungal bane附魔，第5位代表sporesrp的frost aspect附魔
        int baneLevel = 0;
        int frostLevel = 0;
        if(ModList.get().isLoaded("sporesrp")){
            baneLevel=stack.getEnchantmentLevel(ModEnchantments.FUNGAL_BANE.get());
            if(baneLevel>0){
                flag|=8;
            }
            frostLevel=stack.getEnchantmentLevel(ModEnchantments.FROST_ASPECT.get());
            if(frostLevel>0){
                flag|=16;
            }
        }
        if(flag==0){
            return false;
        }
        Entity target = SporeAttackUtil.INSTANCE.getTargetedEntity(player, player.getEntityReach());
        if (target == null || target instanceof Npc) {
            return false;
        }
        if((flag&1)!=0) {
            SporeAttackUtil.INSTANCE.attack(player, target, stack);
        }
        if ((flag&2)!=0&&target instanceof LivingEntity living) {
            DamageSource freeze = new DamageSource(target.level.registryAccess().registryOrThrow(Registries.DAMAGE_TYPE).getHolderOrThrow(DamageTypes.FREEZE), player, player);
            SporeAttackUtil.INSTANCE.attack(living, player, freeze, 2.0f);
        }
        if((flag&4)!=0&&target instanceof LivingEntity living) {
            SporeAttackUtil.INSTANCE.dealDamage(living,player,living.damageSources().playerAttack(player),trueDamageWeapon.getMinimalDamage(2.0f));
        }
        if((flag&8)!=0&&target instanceof LivingEntity living&&SporeJudge.isSporeEntity(living)) {
            SporeEntityHeeaafastthManager.INSTANCE.hurrt(living,living.damageSources().playerAttack(player),2.5F * (float)baneLevel);
        }
        if((flag&16)!=0&&target instanceof LivingEntity living) {
            DamageSource freeze = new DamageSource(target.level.registryAccess().registryOrThrow(Registries.DAMAGE_TYPE).getHolderOrThrow(DamageTypes.FREEZE), player, player);
            SporeAttackUtil.INSTANCE.attack(living, player, freeze, frostLevel*0.5f+0.5f);
        }
        return false;
    }
    default double calculateTrueDamage(ItemStack stack,double meleeDamage){
        if (!supportsWeaponDataFeatures()) {
            return meleeDamage;
        }
        double value = getAdditionalDamage(stack) * 0.01;
        if (value > 0){
            return meleeDamage + (meleeDamage * value);
        }
        return meleeDamage;
    }
    default void setAdditionalDamage(double value, ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        tag.putDouble(MELEE_TAG,value);
    }
    default double getAdditionalDamage(ItemStack itemStack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        CompoundTag tag = itemStack.getOrCreateTagElement(BASE_TAG);
        return tag.getDouble(MELEE_TAG);
    }

    default int getMaxAdditionalDurability(ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        return tag.getInt(MAX_DURABILITY);
    }
    default void setMaxAdditionalDurability(int value,ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        tag.putInt(MAX_DURABILITY,value);
    }
    default int getAdditionalDurability(ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        return tag.getInt(MELEE_DURABILITY);
    }
    default void setAdditionalDurability(int value,ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        tag.putInt(MELEE_DURABILITY,value);
    }
    default void hurtTool(ItemStack stack, LivingEntity entity,int value){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        int lostDurability = this.calculateDurabilityLostForMutations(value,stack);
        if (getAdditionalDurability(stack) > 0){
            hurtExtraDurability(stack,lostDurability,entity);
        }else{
            stack.hurtAndBreak(lostDurability, entity, (p_43296_) -> {
                p_43296_.broadcastBreakEvent(EquipmentSlot.MAINHAND);
            });
        }
    }
    default int calculateDurabilityLostForMutations(int value ,ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        if (getVariant(stack) == SporeToolsMutations.TOXIC){
            return value * 2;
        }
        if (getVariant(stack) == SporeToolsMutations.ROTTEN){
            return value * 2;
        }
        return value;
    }

    default void hurtExtraDurability(ItemStack stack,int value,@Nullable LivingEntity living){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        setAdditionalDurability(getAdditionalDurability(stack)-value,stack);
    }

    default void setLuck(int value, ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        tag.putDouble(ENCHANTING,value);
    }
    default int getLuck(ItemStack itemStack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        CompoundTag tag = itemStack.getOrCreateTagElement(BASE_TAG);
        return tag.getInt(ENCHANTING);
    }

    default SporeToolsMutations getVariant(ItemStack stack) {
        return SporeToolsMutations.byId(this.getTypeVariant(stack) & 255);
    }

    default int getTypeVariant(ItemStack stack) {
        CompoundTag tag = stack.getTagElement(BASE_TAG);
        return tag == null ? 0 : tag.getInt(MUTATION);
    }

    default void setVariant(SporeToolsMutations variant,ItemStack stack) {
        CompoundTag tag = stack.getOrCreateTagElement(BASE_TAG);
        tag.putInt(MUTATION,variant.getId() & 255);
    }
    default boolean doesExtraKnockBack(){return false;}
    default boolean reversedKnockback(){return false;}
    default void doEntityHurtAfterEffects(ItemStack stack, LivingEntity victim, LivingEntity entity){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        if (reversedKnockback()){
            victim.knockback(1.2F, -Mth.sin(entity.getYRot() * ((float) Math.PI / 180F)), Mth.cos(entity.getYRot() * ((float) Math.PI / 180F)));
        }
        if (doesExtraKnockBack()){
            victim.knockback(2.2F, Mth.sin(entity.getYRot() * ((float) Math.PI / 180F)), (-Mth.cos(entity.getYRot() * ((float) Math.PI / 180F))));
        }
        if (getVariant(stack) == SporeToolsMutations.TOXIC){
            victim.addEffect(new MobEffectInstance(MobEffects.POISON,60,1));
        }
        if (getVariant(stack) == SporeToolsMutations.ROTTEN){
            victim.addEffect(new MobEffectInstance(MobEffects.WITHER,60,1));
            addHealingInhibitRandom(victim);
        }
        if (getVariant(stack) == SporeToolsMutations.CALCIFIED){
            victim.hurtMarked = true;
            double knockback = reversedKnockback() ? -Mth.sin(entity.getYRot() * ((float) Math.PI / 180F)) : Mth.sin(entity.getYRot() * ((float) Math.PI / 180F));
            double knockback2 = reversedKnockback() ? Mth.cos(entity.getYRot() * ((float) Math.PI / 180F) * ((float) Math.PI / 180F)) : -Mth.cos(entity.getYRot() * ((float) Math.PI / 180F));
            victim.knockback(1.5F, knockback, knockback2);
        }
        if (getVariant(stack) == SporeToolsMutations.VAMPIRIC && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) < entity.getMaxHealth()){
            entity.heal(2f);
        }
        if (getVariant(stack) == SporeToolsMutations.BEZERK && Math.random() < 0.3){
            if (Math.random() < 0.5){
                entity.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SPEED,60,0));
            } else if (Math.random() < 0.5) {
                entity.addEffect(new MobEffectInstance(MobEffects.DAMAGE_BOOST,60,0));
            }else {
                entity.addEffect(new MobEffectInstance(MobEffects.SATURATION,60,0));
            }
        }
    }

    default double modifyDamage(ItemStack stack,double value){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        return (getVariant(stack) == SporeToolsMutations.VAMPIRIC ? (calculateTrueDamage(stack,value) * -0.2) : 0);
    }
    default double modifyRange(ItemStack stack){
        return 0;
    }
    default double modifyRecharge(ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        return getVariant(stack) == SporeToolsMutations.CALCIFIED ? -0.5 : 0;
    }

    default int getMaxTrueAdditionalDurability(ItemStack stack){
        if (!supportsWeaponDataFeatures()) {
            return 0;
        }
        return (int)(stack.getMaxDamage() * (getMaxAdditionalDurability(stack) * 0.01));
    }

    default void healTool(ItemStack stack,int value){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        if (stack.getDamageValue() < stack.getMaxDamage()){
            stack.setDamageValue(stack.getDamageValue()-value);
        }
        if (getMaxTrueAdditionalDurability(stack) > getAdditionalDurability(stack)){
            setAdditionalDurability(getAdditionalDurability(stack)+value,stack);
        }
    }

    default void abstractMutationBuffs(LivingEntity victim , LivingEntity owner , ItemStack stack,SporeWeaponData data){
        if (!supportsWeaponDataFeatures()) {
            return;
        }
        if (data.getVariant(stack) == SporeToolsMutations.TOXIC){
            victim.addEffect(new MobEffectInstance(MobEffects.POISON,60,1));
        }
        if (data.getVariant(stack) == SporeToolsMutations.ROTTEN){
            victim.addEffect(new MobEffectInstance(MobEffects.WITHER,60,1));
            addHealingInhibitRandom(victim);
        }
        if (data.getVariant(stack) == SporeToolsMutations.VAMPIRIC && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(owner) < owner.getMaxHealth()){
            owner.heal(2f);
        }
        if (data.getVariant(stack) == SporeToolsMutations.BEZERK && Math.random() < 0.3){
            if (Math.random() < 0.5){
                owner.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SPEED,60,0));
            } else if (Math.random() < 0.5) {
                owner.addEffect(new MobEffectInstance(MobEffects.DAMAGE_BOOST,60,0));
            }else {
                owner.addEffect(new MobEffectInstance(MobEffects.SATURATION,60,0));
            }
        }
    }

}
