package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.Sitems;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;

import javax.annotation.Nullable;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

public final class RemoverItemStack extends ItemStack implements IDebugItemStack {
    public RemoverItemStack(ItemStack delegate) {
        super(delegate.item,delegate.count,delegate.capNBT);
    }
    @Override
    public boolean isEmpty() {
        return false;
    }

    @Override
    public boolean isItemEnabled(FeatureFlagSet p_250869_) {
        return true;
    }

    @Override
    public ItemStack split(int p_41621_) {
        return this;
    }

    @Override
    public ItemStack copyAndClear() {
        return this;
    }

    @Override
    public Item getItem() {
        return Sitems.ENTITY_REMOVER.get();
    }

    @Override
    public Holder<Item> getItemHolder() {
        return this.getItem().builtInRegistryHolder();
    }

    @Override
    public boolean is(TagKey<Item> p_204118_) {
        return this.getItem().builtInRegistryHolder().is(p_204118_);
    }

    @Override
    public boolean is(Item p_150931_) {
        return this.getItem() == p_150931_;
    }

    @Override
    public boolean is(Predicate<Holder<Item>> p_220168_) {
        return p_220168_.test(this.getItem().builtInRegistryHolder());
    }

    @Override
    public boolean is(Holder<Item> p_220166_) {
        return this.getItem().builtInRegistryHolder() == p_220166_;
    }

    @Override
    public InteractionResult useOn(UseOnContext p_41662_) {
        return super.useOn(p_41662_);
    }

    @Override
    public InteractionResult onItemUse(UseOnContext p_41662_, Function<UseOnContext, InteractionResult> callback) {
        Player player = p_41662_.getPlayer();
        BlockPos blockpos = p_41662_.getClickedPos();
        BlockInWorld blockinworld = new BlockInWorld(p_41662_.getLevel(), blockpos, false);
        if (player != null && !player.getAbilities().mayBuild && !this.hasAdventureModePlaceTagForBlock(p_41662_.getLevel().registryAccess().registryOrThrow(Registries.BLOCK), blockinworld)) {
            return InteractionResult.PASS;
        } else {
            Item item = this.getItem();
            InteractionResult interactionresult = callback.apply(p_41662_);
            if (player != null && interactionresult.shouldAwardStats()) {
                player.awardStat(Stats.ITEM_USED.get(item));
            }

            return interactionresult;
        }
    }

    @Override
    public boolean hurt(int p_220158_, RandomSource p_220159_, @Nullable ServerPlayer p_220160_) {
        return false;
    }

    @Override
    public <T extends LivingEntity> void hurtAndBreak(int p_41623_, T p_41624_, Consumer<T> p_41625_) {

    }

    @Override
    public ItemStack copy() {
        return this;
    }

    @Override
    public ItemStack copyWithCount(int p_256354_) {
        return this;
    }

    @Override
    public void inventoryTick(Level p_41667_, Entity p_41668_, int p_41669_, boolean p_41670_) {
        if (this.popTime > 0) {
            --this.popTime;
        }
        this.getItem().inventoryTick(this, p_41667_, p_41668_, p_41669_, p_41670_);
    }

    @Override
    public void releaseUsing(Level p_41675_, LivingEntity p_41676_, int p_41677_) {
        this.getItem().releaseUsing(this, p_41675_, p_41676_, p_41677_);
    }

    @Override
    public void shrink(int p_41775_) {

    }

    @Override
    public void onUseTick(Level p_41732_, LivingEntity p_41733_, int p_41734_) {
        this.getItem().onUseTick(p_41732_, p_41733_, this, p_41734_);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level p_41683_, Player p_41684_, InteractionHand p_41685_) {
        return this.getItem().use(p_41683_, p_41684_, p_41685_);
    }

    @Override
    public ItemStack finishUsingItem(Level p_41672_, LivingEntity p_41673_) {
        return this.getItem().finishUsingItem(this, p_41672_, p_41673_);
    }

    @Override
    public boolean isStackable() {
        return false;
    }

    @Override
    public boolean isDamageableItem() {
        return false;
    }

    @Override
    public boolean isDamaged() {
        return false;
    }

    @Override
    public void setCount(int p_41765_) {
        super.setCount(1);
    }

    @Override
    public int getCount() {
        return 1;
    }

    @Override
    public boolean useOnRelease() {
        return this.getItem().useOnRelease(this);
    }
}
