package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Sitems.BaseWeapons.ISporeItemCooldowns;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraft.world.item.ServerItemCooldowns;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

public final class ItemCooldownUtils {
    public static final Class<? extends ItemCooldowns> ITEM_COOLDOWN_CLASS = (Class<? extends ItemCooldowns>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Sitems.BaseWeapons.ProtectedItemCooldowns"
    );
    public static final Class<? extends ServerItemCooldowns> SERVER_ITEM_COOLDOWN_CLASS= (Class<? extends ServerItemCooldowns>) BytecodeUtil.resolveHiddenClassByName(
            "com.Harbinger.Spore.Sitems.BaseWeapons.ProtectedServerItemCooldowns",
            new Class<?>[]{ServerPlayer.class}
    );
    private static final Constructor<? extends ItemCooldowns> ITEM_COOLDOWN_CONSTRUCTOR;
    private static final Constructor<? extends ServerItemCooldowns> SERVER_ITEM_COOLDOWN_CONSTRUCTOR;
    public static void replaceItemCooldown(Player player){
        if(player.cooldowns instanceof ISporeItemCooldowns){
            return;
        }
        if(player instanceof ServerPlayer sp){
            player.cooldowns=getServerItemCooldowns(sp);
        }else{
            player.cooldowns=getItemCooldowns();
        }
    }
    public static boolean restoreItemCooldown(Player player){
        if(player == null || !(player.cooldowns instanceof ISporeItemCooldowns)){
            return false;
        }
        if(player instanceof ServerPlayer sp){
            player.cooldowns = new ServerItemCooldowns(sp);
        }else{
            player.cooldowns = new ItemCooldowns();
        }
        return true;
    }
    private static ItemCooldowns getServerItemCooldowns(ServerPlayer player){
        if(SERVER_ITEM_COOLDOWN_CONSTRUCTOR == null){
            return new ServerItemCooldowns(player);
        }
        try{
            return SERVER_ITEM_COOLDOWN_CONSTRUCTOR.newInstance(player);
        } catch (InvocationTargetException | InstantiationException | IllegalAccessException e) {
            LogUtil.errorf("failed to instantiate ServerItemCooldowns! %s",e.getMessage());
        }
        return new ServerItemCooldowns(player);
    }
    private static ItemCooldowns getItemCooldowns(){
        if(ITEM_COOLDOWN_CONSTRUCTOR == null){
            return new ItemCooldowns();
        }
        try{
            return ITEM_COOLDOWN_CONSTRUCTOR.newInstance();
        }catch (InvocationTargetException | InstantiationException | IllegalAccessException e) {
            LogUtil.errorf("failed to instantiate ItemCooldowns! %s",e.getMessage());
        }
        return new ItemCooldowns();
    }
    static{
        Constructor<? extends ItemCooldowns> itemCooldownConstructor1;
        try {
            itemCooldownConstructor1 =ITEM_COOLDOWN_CLASS.getDeclaredConstructor();
        } catch (NoSuchMethodException e) {
            itemCooldownConstructor1 =null;
        }
        ITEM_COOLDOWN_CONSTRUCTOR = itemCooldownConstructor1;
        ClassReflectionUtil.removeCachedReflectionData(ItemCooldownUtils.ITEM_COOLDOWN_CLASS);

        Constructor<? extends ServerItemCooldowns> serverItemCooldownConstructor1;
        try{
            serverItemCooldownConstructor1=SERVER_ITEM_COOLDOWN_CLASS.getDeclaredConstructor(ServerPlayer.class);
        } catch (NoSuchMethodException e) {
            serverItemCooldownConstructor1 =null;
        }
        SERVER_ITEM_COOLDOWN_CONSTRUCTOR = serverItemCooldownConstructor1;
        ClassReflectionUtil.removeCachedReflectionData(ItemCooldownUtils.SERVER_ITEM_COOLDOWN_CLASS);

        ClassReflectionUtil.removeCachedReflectionData(ItemCooldownUtils.class);
    }
    private ItemCooldownUtils() {}
}
