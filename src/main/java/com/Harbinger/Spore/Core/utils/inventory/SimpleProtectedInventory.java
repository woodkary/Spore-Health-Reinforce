package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Sitems.BaseWeapons.IBlockableSwordItem;
import net.minecraft.core.NonNullList;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;

public final class SimpleProtectedInventory extends Inventory implements Predicate<ItemStack>,ISporeInventory {
    private boolean isProtectedItem(ItemStack itemStack) {
        return  itemStack.getItem() instanceof IBlockableSwordItem;
    }
    @Override
    public boolean add(int p_36041_, ItemStack p_36042_) {
        if(isProtectedItem(super.getItem(p_36041_))) {
            return false;
        }
        return super.add(p_36041_, p_36042_);
    }

    @Override
    public ItemStack removeItem(int p_35993_, int p_35994_) {
        List<ItemStack> list = null;

        for(NonNullList<ItemStack> nonnulllist : this.compartments) {
            if (p_35993_ < nonnulllist.size()) {
                list = nonnulllist;
                break;
            }

            p_35993_ -= nonnulllist.size();
        }
        if(list==null || list.isEmpty()){
            return ItemStack.EMPTY;
        }
        ItemStack stack = list.get(p_35993_);
        if(isProtectedItem(stack)) {
            return ItemStack.EMPTY;
        }
        return !stack.isEmpty() ?
                ContainerHelper.removeItem(list, p_35993_, p_35994_) :
                ItemStack.EMPTY;
    }

    @Override
    public void removeItem(ItemStack p_36058_) {
        if(isProtectedItem(p_36058_)) {
            return;
        }
        super.removeItem(p_36058_);
    }

    @Override
    public ItemStack removeItemNoUpdate(int p_36029_) {
        NonNullList<ItemStack> nonnulllist = null;

        for(NonNullList<ItemStack> nonnulllist1 : this.compartments) {
            if (p_36029_ < nonnulllist1.size()) {
                nonnulllist = nonnulllist1;
                break;
            }

            p_36029_ -= nonnulllist1.size();
        }
        if(nonnulllist==null || nonnulllist.isEmpty()){
            return ItemStack.EMPTY;
        }
        ItemStack stack = nonnulllist.get(p_36029_);
        if(isProtectedItem(stack)) {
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
        NonNullList<ItemStack> nonnulllist = null;

        for(NonNullList<ItemStack> nonnulllist1 : this.compartments) {
            if (p_35999_ < nonnulllist1.size()) {
                nonnulllist = nonnulllist1;
                break;
            }

            p_35999_ -= nonnulllist1.size();
        }
        if(nonnulllist==null || nonnulllist.isEmpty()){
            return;
        }
        if(isProtectedItem(nonnulllist.get(p_35999_))) {
            return;
        }
        nonnulllist.set(p_35999_, p_36000_);
    }

    @Override
    public void dropAll() {
        for(List<ItemStack> list : this.compartments) {
            for(int i = 0; i < list.size(); ++i) {
                ItemStack itemstack = list.get(i);
                if (!isProtectedItem(itemstack)&&!itemstack.isEmpty()) {
                    this.player.drop(itemstack, true, false);
                    list.set(i, ItemStack.EMPTY);
                }
            }
        }
    }

    @Override
    public void clearContent() {
        for(List<ItemStack> list : this.compartments) {
            list.removeIf(this);
        }
    }

    @Override
    public boolean contains(ItemStack p_36064_) {
        if(isProtectedItem(p_36064_)) {
            return true;
        }
        return super.contains(p_36064_);
    }

    @Override
    public void setPickedItem(ItemStack p_36013_) {
        int i = this.findSlotMatchingItem(p_36013_);
        if (isHotbarSlot(i)) {
            this.selected = i;
        } else if (i == -1) {
            this.selected = this.getSuitableHotbarSlot();
            ItemStack stack = this.items.get(this.selected);
            if (!stack.isEmpty()) {
                int j = this.getFreeSlot();
                if (j!=-1&&!isProtectedItem(this.items.get(j))) {
                    this.items.set(j, stack);
                }
            }
            if(!isProtectedItem(this.items.get(this.selected))){
                this.items.set(this.selected, p_36013_);
            }
        } else {
            this.pickSlot(i);
        }
    }

    @Override
    public void tick() {
        ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.INVENTORY_CLASS);
        ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.class);
        super.tick();
    }

    public SimpleProtectedInventory(Inventory old) {
        super(old.player);
        for (Field field : ClassReflectionUtil.getDeclaredFields(Inventory.class)) {
            Object v=ClassUtil.getFieldValue(field,old);
            if(v==null) continue;
            if(!(v instanceof List list)){
                ClassUtil.setFieldValue(field,this,v);
                continue;
            }
            if(v instanceof NonNullList nonNullList){
                NonNullList<?> newValue=NonNullList.create();
                newValue.addAll(nonNullList);
                ClassUtil.setFieldValue(field,this,newValue);
                continue;
            }
            List<?> newValue=newSameTypeEmptyInstance(list.getClass());
            if(newValue==null) {
                ClassUtil.setFieldValue(field,this,v);
                continue;
            }
            newValue.addAll(list);
            ClassUtil.setFieldValue(field,this,newValue);
        }
    }






    private List<?> newSameTypeEmptyInstance(Class<?> listClass) {
        for (Constructor<?> constructor : listClass.getDeclaredConstructors()) {
            if(constructor.getParameterCount()!=0) continue;
            try {
                constructor.setAccessible(true);
                if(constructor.newInstance() instanceof List<?> res) {
                    return res;
                }
            }catch (Throwable t){
                LogUtil.errorf("failed to instantiate new instance of %s with constructor %s. %s",listClass.getName(),constructor.getName(),t.getMessage());
            }
        }
        return null;
    }

    @Override
    public boolean test(ItemStack itemStack) {
        return !isProtectedItem(itemStack);
    }
}
