package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Sitems.BaseWeapons.IBlockableSwordItem;
import com.google.common.collect.ImmutableList;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Container;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.StackedContents;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.function.Predicate;

public final class SimpleProtectedInventory2 extends Inventory implements Predicate<ItemStack>, ISporeInventory {
    private final NonNullList<ItemStack> items1;
    private final NonNullList<ItemStack> armor1;
    private final NonNullList<ItemStack> offhand1;
    private final List<NonNullList<ItemStack>> compartments1;

    public SimpleProtectedInventory2(Inventory old) {
        super(old.player);
        this.items1 = ProtectedItemStackNonNullList.copyOf(old.items, INVENTORY_SIZE);
        this.armor1 = ProtectedItemStackNonNullList.copyOf(old.armor, 4);
        this.offhand1 = ProtectedItemStackNonNullList.copyOf(old.offhand, 1);
        this.compartments1 = ImmutableList.of(this.items1, this.armor1, this.offhand1);

        for (Field field : ClassReflectionUtil.getDeclaredFields(Inventory.class)) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            Object v = ClassUtil.getFieldValue(field, old);
            if (v == null || v == old.items || v == old.armor || v == old.offhand || v == old.compartments || v == old.player) {
                continue;
            }
            ClassUtil.setFieldValue(field, this, v);
        }

        this.selected = old.selected;
        this.syncSuperFields();
    }

    private boolean isProtectedItem(ItemStack itemStack) {
        return itemStack != null && itemStack.getItem() instanceof IBlockableSwordItem;
    }

    private void syncSuperFields() {
        if (this.items != this.items1) {
            this.items = this.items1;
        }
        if (this.armor != this.armor1) {
            this.armor = this.armor1;
        }
        if (this.offhand != this.offhand1) {
            this.offhand = this.offhand1;
        }
        if (this.compartments != this.compartments1) {
            this.compartments = this.compartments1;
        }
    }

    @Override
    public void syncOldInventoryStorage(Inventory old) {
        if (old != null && old != this) {
            old.items = this.items1;
            old.armor = this.armor1;
            old.offhand = this.offhand1;
            old.compartments = this.compartments1;
        }
    }

    private boolean hasRemainingSpaceForItem1(ItemStack existing, ItemStack incoming) {
        return !existing.isEmpty()
                && ItemStack.isSameItemSameTags(existing, incoming)
                && existing.isStackable()
                && existing.getCount() < existing.getMaxStackSize()
                && existing.getCount() < this.getMaxStackSize();
    }

    private int addResource1(ItemStack stack) {
        int slot = this.getSlotWithRemainingSpace(stack);
        if (slot == -1) {
            slot = this.getFreeSlot();
        }
        return slot == -1 ? stack.getCount() : this.addResource1(slot, stack);
    }

    private int addResource1(int slot, ItemStack incoming) {
        if (slot < 0 || slot >= this.getContainerSize()) {
            return incoming.getCount();
        }
        int remaining = incoming.getCount();
        ItemStack existing = this.getItem(slot);
        if (isProtectedItem(existing)) {
            return remaining;
        }
        if (existing.isEmpty()) {
            existing = incoming.copy();
            existing.setCount(0);
            if (incoming.hasTag()) {
                existing.setTag(incoming.getTag().copy());
            }
            this.setItem(slot, existing);
        }

        int toAdd = remaining;
        if (remaining > existing.getMaxStackSize() - existing.getCount()) {
            toAdd = existing.getMaxStackSize() - existing.getCount();
        }
        if (toAdd > this.getMaxStackSize() - existing.getCount()) {
            toAdd = this.getMaxStackSize() - existing.getCount();
        }
        if (toAdd <= 0) {
            return remaining;
        }
        remaining -= toAdd;
        existing.grow(toAdd);
        existing.setPopTime(5);
        return remaining;
    }

    @Override
    public ItemStack getSelected() {
        return isHotbarSlot(this.selected) ? this.items1.get(this.selected) : ItemStack.EMPTY;
    }

    @Override
    public int getFreeSlot() {
        for (int i = 0; i < this.items1.size(); ++i) {
            if (this.items1.get(i).isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public void setPickedItem(ItemStack p_36013_) {
        this.syncSuperFields();
        if (p_36013_ == null) {
            return;
        }
        int i = this.findSlotMatchingItem(p_36013_);
        if (isHotbarSlot(i)) {
            this.selected = i;
        } else if (i == -1) {
            this.selected = this.getSuitableHotbarSlot();
            ItemStack stack = this.items1.get(this.selected);
            if (!stack.isEmpty() && !isProtectedItem(stack)) {
                int j = this.getFreeSlot();
                if (j != -1 && !isProtectedItem(this.items1.get(j))) {
                    this.items1.set(j, stack);
                }
            }
            if (!isProtectedItem(this.items1.get(this.selected))) {
                this.items1.set(this.selected, p_36013_);
            }
        } else {
            this.pickSlot(i);
        }
    }

    @Override
    public void pickSlot(int p_36039_) {
        this.syncSuperFields();
        if (p_36039_ < 0 || p_36039_ >= this.items1.size()) {
            return;
        }
        this.selected = this.getSuitableHotbarSlot();
        ItemStack selectedStack = this.items1.get(this.selected);
        ItemStack sourceStack = this.items1.get(p_36039_);
        if (isProtectedItem(selectedStack) || isProtectedItem(sourceStack)) {
            return;
        }
        this.items1.set(this.selected, sourceStack);
        this.items1.set(p_36039_, selectedStack);
    }

    @Override
    public int findSlotMatchingItem(ItemStack p_36031_) {
        if (p_36031_ == null) {
            return -1;
        }
        for (int i = 0; i < this.items1.size(); ++i) {
            if (!this.items1.get(i).isEmpty() && ItemStack.isSameItemSameTags(p_36031_, this.items1.get(i))) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int findSlotMatchingUnusedItem(ItemStack p_36044_) {
        if (p_36044_ == null) {
            return -1;
        }
        for (int i = 0; i < this.items1.size(); ++i) {
            ItemStack itemstack = this.items1.get(i);
            if (!itemstack.isEmpty()
                    && ItemStack.isSameItemSameTags(p_36044_, itemstack)
                    && !itemstack.isDamaged()
                    && !itemstack.isEnchanted()
                    && !itemstack.hasCustomHoverName()) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int getSuitableHotbarSlot() {
        for (int i = 0; i < 9; ++i) {
            int j = Math.floorMod(this.selected + i, 9);
            if (this.items1.get(j).isEmpty()) {
                return j;
            }
        }
        for (int k = 0; k < 9; ++k) {
            int l = Math.floorMod(this.selected + k, 9);
            ItemStack stack = this.items1.get(l);
            if (!isProtectedItem(stack) && !stack.isNotReplaceableByPickAction(this.player, l)) {
                return l;
            }
        }
        for (int m = 0; m < 9; ++m) {
            int n = Math.floorMod(this.selected + m, 9);
            if (!isProtectedItem(this.items1.get(n))) {
                return n;
            }
        }
        return Math.floorMod(this.selected, 9);
    }

    @Override
    public int clearOrCountMatchingItems(Predicate<ItemStack> p_36023_, int p_36024_, Container p_36025_) {
        this.syncSuperFields();
        Predicate<ItemStack> guarded = InventoryClasses.filterUnprotected(p_36023_);
        int i = 0;
        boolean flag = p_36024_ == 0;
        i += ContainerHelper.clearOrCountMatchingItems(this, guarded, p_36024_ - i, flag);
        if (p_36025_ != null) {
            i += ContainerHelper.clearOrCountMatchingItems(p_36025_, guarded, p_36024_ - i, flag);
        }
        if (this.player != null && this.player.containerMenu != null) {
            ItemStack itemstack = this.player.containerMenu.getCarried();
            if (!isProtectedItem(itemstack)) {
                i += ContainerHelper.clearOrCountMatchingItems(itemstack, guarded, p_36024_ - i, flag);
                if (itemstack.isEmpty()) {
                    this.player.containerMenu.setCarried(ItemStack.EMPTY);
                }
            }
        }
        return i;
    }

    @Override
    public int getSlotWithRemainingSpace(ItemStack p_36051_) {
        if (this.hasRemainingSpaceForItem1(this.getItem(this.selected), p_36051_)) {
            return this.selected;
        } else if (this.hasRemainingSpaceForItem1(this.getItem(SLOT_OFFHAND), p_36051_)) {
            return SLOT_OFFHAND;
        } else {
            for (int i = 0; i < this.items1.size(); ++i) {
                if (this.hasRemainingSpaceForItem1(this.items1.get(i), p_36051_)) {
                    return i;
                }
            }
            return -1;
        }
    }

    @Override
    public void tick() {
        this.syncSuperFields();
        if (InventoryClasses.INVENTORY_CLASS != null) {
            ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.INVENTORY_CLASS);
        }
        ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.class);
        InventoryClasses.tickInventory(this.player, this.compartments1, this.armor1, this.selected);
        this.syncSuperFields();
    }

    @Override
    public boolean add(int p_36041_, ItemStack p_36042_) {
        this.syncSuperFields();
        if (p_36042_ == null || p_36042_.isEmpty()) {
            return false;
        }
        if (p_36041_ >= 0 && isProtectedItem(this.getItem(p_36041_))) {
            return false;
        }
        try {
            if (p_36042_.isDamaged()) {
                if (p_36041_ == -1) {
                    p_36041_ = this.getFreeSlot();
                }
                if (p_36041_ >= 0 && p_36041_ < this.items1.size()) {
                    if (isProtectedItem(this.items1.get(p_36041_))) {
                        return false;
                    }
                    this.items1.set(p_36041_, p_36042_.copyAndClear());
                    this.items1.get(p_36041_).setPopTime(5);
                    return true;
                } else if (this.player != null && this.player.getAbilities().instabuild) {
                    p_36042_.setCount(0);
                    return true;
                } else {
                    return false;
                }
            } else {
                int i;
                do {
                    i = p_36042_.getCount();
                    if (p_36041_ == -1) {
                        p_36042_.setCount(this.addResource1(p_36042_));
                    } else {
                        p_36042_.setCount(this.addResource1(p_36041_, p_36042_));
                    }
                } while (!p_36042_.isEmpty() && p_36042_.getCount() < i);

                if (p_36042_.getCount() == i && this.player != null && this.player.getAbilities().instabuild) {
                    p_36042_.setCount(0);
                    return true;
                } else {
                    return p_36042_.getCount() < i;
                }
            }
        } catch (Throwable throwable) {
            throw InventoryClasses.createAddCrashException(throwable, p_36042_);
        }
    }

    @Override
    public ItemStack removeItem(int p_35993_, int p_35994_) {
        if (p_35993_ < 0) {
            return ItemStack.EMPTY;
        }
        List<ItemStack> list = null;
        for (NonNullList<ItemStack> nonnulllist : this.compartments1) {
            if (p_35993_ < nonnulllist.size()) {
                list = nonnulllist;
                break;
            }
            p_35993_ -= nonnulllist.size();
        }
        if (list == null || list.isEmpty()) {
            return ItemStack.EMPTY;
        }
        ItemStack stack = list.get(p_35993_);
        if (isProtectedItem(stack)) {
            return ItemStack.EMPTY;
        }
        return !stack.isEmpty() ? ContainerHelper.removeItem(list, p_35993_, p_35994_) : ItemStack.EMPTY;
    }

    @Override
    public void removeItem(ItemStack p_36058_) {
        if (isProtectedItem(p_36058_)) {
            return;
        }
        for (NonNullList<ItemStack> nonnulllist : this.compartments1) {
            for (int i = 0; i < nonnulllist.size(); ++i) {
                if (nonnulllist.get(i) == p_36058_ && !isProtectedItem(nonnulllist.get(i))) {
                    nonnulllist.set(i, ItemStack.EMPTY);
                    break;
                }
            }
        }
    }

    @Override
    public ItemStack removeItemNoUpdate(int p_36029_) {
        if (p_36029_ < 0) {
            return ItemStack.EMPTY;
        }
        NonNullList<ItemStack> nonnulllist = null;
        for (NonNullList<ItemStack> nonnulllist1 : this.compartments1) {
            if (p_36029_ < nonnulllist1.size()) {
                nonnulllist = nonnulllist1;
                break;
            }
            p_36029_ -= nonnulllist1.size();
        }
        if (nonnulllist == null || nonnulllist.isEmpty()) {
            return ItemStack.EMPTY;
        }
        ItemStack stack = nonnulllist.get(p_36029_);
        if (isProtectedItem(stack)) {
            return ItemStack.EMPTY;
        }
        if (!stack.isEmpty()) {
            nonnulllist.set(p_36029_, ItemStack.EMPTY);
            return stack;
        }
        return ItemStack.EMPTY;
    }

    @Override
    public void setItem(int p_35999_, ItemStack p_36000_) {
        this.syncSuperFields();
        if (p_35999_ < 0) {
            return;
        }
        NonNullList<ItemStack> nonnulllist = null;
        for (NonNullList<ItemStack> nonnulllist1 : this.compartments1) {
            if (p_35999_ < nonnulllist1.size()) {
                nonnulllist = nonnulllist1;
                break;
            }
            p_35999_ -= nonnulllist1.size();
        }
        if (nonnulllist == null || nonnulllist.isEmpty()) {
            return;
        }
        if (isProtectedItem(nonnulllist.get(p_35999_))) {
            return;
        }
        nonnulllist.set(p_35999_, p_36000_ == null ? ItemStack.EMPTY : p_36000_);
    }

    @Override
    public float getDestroySpeed(BlockState p_36021_) {
        return this.getSelected().getDestroySpeed(p_36021_);
    }

    @Override
    public ListTag save(ListTag p_36027_) {
        for (int i = 0; i < this.items1.size(); ++i) {
            if (!this.items1.get(i).isEmpty()) {
                CompoundTag compoundtag = new CompoundTag();
                compoundtag.putByte("Slot", (byte) i);
                this.items1.get(i).save(compoundtag);
                p_36027_.add(compoundtag);
            }
        }
        for (int j = 0; j < this.armor1.size(); ++j) {
            if (!this.armor1.get(j).isEmpty()) {
                CompoundTag compoundtag1 = new CompoundTag();
                compoundtag1.putByte("Slot", (byte) (j + 100));
                this.armor1.get(j).save(compoundtag1);
                p_36027_.add(compoundtag1);
            }
        }
        for (int k = 0; k < this.offhand1.size(); ++k) {
            if (!this.offhand1.get(k).isEmpty()) {
                CompoundTag compoundtag2 = new CompoundTag();
                compoundtag2.putByte("Slot", (byte) (k + 150));
                this.offhand1.get(k).save(compoundtag2);
                p_36027_.add(compoundtag2);
            }
        }
        return p_36027_;
    }

    @Override
    public void load(ListTag p_36036_) {
        this.syncSuperFields();
        this.items1.clear();
        this.armor1.clear();
        this.offhand1.clear();
        if (p_36036_ == null) {
            return;
        }

        for (int i = 0; i < p_36036_.size(); ++i) {
            CompoundTag compoundtag = p_36036_.getCompound(i);
            int j = compoundtag.getByte("Slot") & 255;
            ItemStack itemstack = ItemStack.of(compoundtag);
            if (!itemstack.isEmpty()) {
                if (j >= 0 && j < this.items1.size()) {
                    this.items1.set(j, itemstack);
                } else if (j >= 100 && j < this.armor1.size() + 100) {
                    this.armor1.set(j - 100, itemstack);
                } else if (j >= 150 && j < this.offhand1.size() + 150) {
                    this.offhand1.set(j - 150, itemstack);
                }
            }
        }
    }

    @Override
    public int getContainerSize() {
        return this.items1.size() + this.armor1.size() + this.offhand1.size();
    }

    @Override
    public boolean isEmpty() {
        for (ItemStack itemstack : this.items1) {
            if (!itemstack.isEmpty()) {
                return false;
            }
        }
        for (ItemStack itemstack1 : this.armor1) {
            if (!itemstack1.isEmpty()) {
                return false;
            }
        }
        for (ItemStack itemstack2 : this.offhand1) {
            if (!itemstack2.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public ItemStack getItem(int p_35991_) {
        if (p_35991_ < 0) {
            return ItemStack.EMPTY;
        }
        List<ItemStack> list = null;
        for (NonNullList<ItemStack> nonnulllist : this.compartments1) {
            if (p_35991_ < nonnulllist.size()) {
                list = nonnulllist;
                break;
            }
            p_35991_ -= nonnulllist.size();
        }
        return list == null ? ItemStack.EMPTY : list.get(p_35991_);
    }

    @Override
    public ItemStack getArmor(int p_36053_) {
        return p_36053_ >= 0 && p_36053_ < this.armor1.size() ? this.armor1.get(p_36053_) : ItemStack.EMPTY;
    }

    @Override
    public void hurtArmor(DamageSource p_150073_, float p_150074_, int[] p_150075_) {
        if (!(p_150074_ <= 0.0F)) {
            p_150074_ /= 4.0F;
            if (p_150074_ < 1.0F) {
                p_150074_ = 1.0F;
            }
            for (int i : p_150075_) {
                if (i < 0 || i >= this.armor1.size()) {
                    continue;
                }
                ItemStack itemstack = this.armor1.get(i);
                if ((!p_150073_.is(DamageTypeTags.IS_FIRE) || !itemstack.getItem().isFireResistant())
                        && itemstack.getItem() instanceof ArmorItem) {
                    itemstack.hurtAndBreak((int) p_150074_, this.player, InventoryClasses.armorBreakCallback(i));
                }
            }
        }
    }

    @Override
    public void dropAll() {
        this.syncSuperFields();
        for (List<ItemStack> list : this.compartments1) {
            for (int i = 0; i < list.size(); ++i) {
                ItemStack itemstack = list.get(i);
                if (!isProtectedItem(itemstack) && !itemstack.isEmpty()) {
                    this.player.drop(itemstack, true, false);
                    list.set(i, ItemStack.EMPTY);
                }
            }
        }
    }

    @Override
    public boolean contains(ItemStack p_36064_) {
        if (p_36064_ == null) {
            return false;
        }
        if (isProtectedItem(p_36064_)) {
            return true;
        }
        for (List<ItemStack> list : this.compartments1) {
            for (ItemStack itemstack : list) {
                if (!itemstack.isEmpty() && ItemStack.isSameItemSameTags(itemstack, p_36064_)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean contains(TagKey<Item> p_204076_) {
        if (p_204076_ == null) {
            return false;
        }
        for (List<ItemStack> list : this.compartments1) {
            for (ItemStack itemstack : list) {
                if (!itemstack.isEmpty() && itemstack.is(p_204076_)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public void replaceWith(Inventory p_36007_) {
        this.syncSuperFields();
        if (p_36007_ == null) {
            return;
        }
        for (int i = 0; i < this.getContainerSize(); ++i) {
            this.setItem(i, p_36007_.getItem(i));
        }
        this.selected = p_36007_.selected;
    }

    @Override
    public void clearContent() {
        this.syncSuperFields();
        for (NonNullList<ItemStack> list : this.compartments1) {
            list.clear();
        }
    }

    @Override
    public void fillStackedContents(StackedContents p_36011_) {
        for (ItemStack itemstack : this.items1) {
            p_36011_.accountSimpleStack(itemstack);
        }
    }

    @Override
    public ItemStack removeFromSelected(boolean p_182404_) {
        ItemStack itemstack = this.getSelected();
        if (itemstack.isEmpty() || isProtectedItem(itemstack)) {
            return ItemStack.EMPTY;
        }
        return this.removeItem(this.selected, p_182404_ ? itemstack.getCount() : 1);
    }

    @Override
    public boolean test(ItemStack itemStack) {
        return !isProtectedItem(itemStack);
    }
}
