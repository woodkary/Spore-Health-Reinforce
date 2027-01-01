package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ItemLike;

import java.lang.reflect.Constructor;

public final class InventoryClasses {
    public static final Class<? extends ItemStack> ENTITY_REMOVER = (Class<? extends ItemStack>) BytecodeUtil.resolveHiddenClassByName(
         "com.Harbinger.Spore.Core.utils.inventory.RemoverItemStack",
            ItemStack.class
    );
    public static final Class<? extends ItemStack> ENTITY_KILLER = (Class<? extends ItemStack>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.inventory.KillerItemStack",
            ItemStack.class
    );
    public static final Class<? extends Inventory> INVENTORY_CLASS= (Class<? extends Inventory>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Core.utils.inventory.SimpleProtectedInventory",
            Inventory.class
    );
    public static final Constructor<? extends Inventory> INVENTORY_CONSTRUCTOR;
    public static final Constructor<? extends ItemStack> ENTITY_REMOVER_CONSTRUCTOR;
    public static final Constructor<? extends ItemStack> ENTITY_KILLER_CONSTRUCTOR;
    public static ItemStack newInstance(ItemStack delegate,Items itemEnum) {
        if(itemEnum==Items.ENTITY_REMOVER){
            try{
                return ENTITY_REMOVER_CONSTRUCTOR.newInstance(delegate);
            }catch (Throwable ignored){}
            return new RemoverItemStack2(delegate);
        }
        if(itemEnum==Items.ENTITY_KILLER){
            try{
                return ENTITY_KILLER_CONSTRUCTOR.newInstance(delegate);
            }catch (Throwable ignored){}
            return new KillerItemStack2(delegate);
        }
        return delegate;
    }
    public static Inventory copyOf(Inventory inventory) {
        if(INVENTORY_CONSTRUCTOR==null){
            return new SimpleProtectedInventory2(inventory);
        }
        try{
            return INVENTORY_CONSTRUCTOR.newInstance(inventory);
        }catch (Throwable ignored){}
        return new SimpleProtectedInventory2(inventory);
    }
    public enum Items{
        ENTITY_REMOVER,
        ENTITY_KILLER
    }
    static{
        Constructor<? extends ItemStack> constructor;
        try{
            constructor=ENTITY_REMOVER.getDeclaredConstructor(ItemStack.class);
        } catch (Throwable e) {
            constructor=null;
        }
        ENTITY_KILLER_CONSTRUCTOR=constructor;

        try{
            constructor=ENTITY_KILLER.getDeclaredConstructor(ItemStack.class);
        }catch (Throwable e) {
            constructor=null;
        }
        ENTITY_REMOVER_CONSTRUCTOR=constructor;

        Constructor<? extends Inventory> constructor2;
        try{
            constructor2=INVENTORY_CLASS.getDeclaredConstructor(Inventory.class);
        } catch (Throwable e) {
            constructor2=null;
        }
        INVENTORY_CONSTRUCTOR=constructor2;

        ClassReflectionUtil.removeCachedReflectionData(ENTITY_REMOVER);
        ClassReflectionUtil.removeCachedReflectionData(ENTITY_KILLER);
        ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.INVENTORY_CLASS);
        ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.class);
    }

}
