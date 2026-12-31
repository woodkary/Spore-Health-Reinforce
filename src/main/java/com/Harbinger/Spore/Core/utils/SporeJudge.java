package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.entities.ISporePlayer;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TieredItem;
import net.minecraftforge.common.util.FakePlayer;

import javax.annotation.Nullable;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author karywoodOyo
 */
public class SporeJudge {
    private static final Class<?> LOCAL_PLAYER_CLASS = resolveOptionalClass("net.minecraft.client.player.LocalPlayer");
    private static final Class<?> REMOTE_PLAYER_CLASS = resolveOptionalClass("net.minecraft.client.player.RemotePlayer");
    private static final Set<Class<?>> GENERATED_REAL_PLAYER_WRAPPERS = ConcurrentHashMap.newKeySet();

    static void registerRealPlayerWrapper(Class<?> wrapperClass) {
        if (wrapperClass != null
                && REMOTE_PLAYER_CLASS != null
                && ClassUtil.isHiddenOrFallbackCopy(wrapperClass)
                && wrapperClass.getSuperclass() == REMOTE_PLAYER_CLASS) {
            GENERATED_REAL_PLAYER_WRAPPERS.add(wrapperClass);
        }
    }

    private static Class<?> resolveOptionalClass(String className) {
        try {
            ClassLoader loader = Player.class.getClassLoader();
            if (loader == null) {
                loader = SporeJudge.class.getClassLoader();
            }
            return Class.forName(className, false, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isRealPlayer(Object target) {
        if (!(target instanceof Player)) {
            return false;
        }
        Class<?> clazz = target.getClass();
        if (clazz == ServerPlayer.class
                || clazz == LOCAL_PLAYER_CLASS
                || clazz == FakePlayer.class
                || clazz == REMOTE_PLAYER_CLASS
                || (!GENERATED_REAL_PLAYER_WRAPPERS.isEmpty() && GENERATED_REAL_PLAYER_WRAPPERS.contains(clazz))) {
            return true;
        }
        if (target instanceof ISporePlayer && isSporeClass(clazz)) {
            return true;
        }
        return hasRealPlayerSuperclass(clazz);
    }

    public static boolean isRealPlayer(Class<?> clazz) {
        if (clazz == null || !Player.class.isAssignableFrom(clazz)) {
            return false;
        }
        if (clazz == ServerPlayer.class
                || clazz == LOCAL_PLAYER_CLASS
                || clazz == FakePlayer.class
                || clazz == REMOTE_PLAYER_CLASS
                || (!GENERATED_REAL_PLAYER_WRAPPERS.isEmpty() && GENERATED_REAL_PLAYER_WRAPPERS.contains(clazz))) {
            return true;
        }
        if (ISporePlayer.class.isAssignableFrom(clazz) && isSporeClass(clazz)) {
            return true;
        }
        return hasRealPlayerSuperclass(clazz);
    }

    @Nullable
    public static Player asRealPlayer(Object target) {
        return isRealPlayer(target) ? (Player) target : null;
    }

    private static boolean hasRealPlayerSuperclass(Class<?> clazz) {
        for (Class<?> current = clazz;
             current != null && current != Player.class;
             current = current.getSuperclass()) {
            if (current == ServerPlayer.class || current == LOCAL_PLAYER_CLASS) {
                return true;
            }
        }
        return false;
    }

    public static boolean isSporeEntity(Entity entity) {
        if(entity == null) return false;
        return isSporeClass(entity.getClass());
    }
    public static boolean isSporeClass(Class<?> clazz) {
        return clazz != null && clazz.getName().startsWith("com.Harbinger.Spore");
    }
    public static boolean isSporeItem(ItemStack item) {
        return isSporeItem(item.getItem());
    }
    public static boolean isSporeTieredItem(ItemStack item) {
        return isSporeTieredItem(item.getItem());
    }
    public static boolean isSporeTieredItem(Item item) {
        return item instanceof TieredItem &&isSporeClass(item.getClass());
    }
    public static boolean isSporeItem(Item item){
        return isSporeClass(item.getClass());
    }
    public static boolean isSporeDamageSource(DamageSource source){
        Holder<DamageType> holder = source.typeHolder();
        Optional<ResourceKey<DamageType>> keyOpt = holder.unwrapKey();
        return keyOpt.map(damageTypeResourceKey -> damageTypeResourceKey.location().toString().contains("Spore")).orElse(false);

    }
}
