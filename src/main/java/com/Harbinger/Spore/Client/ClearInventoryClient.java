package com.Harbinger.Spore.Client;

import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.inventory.InventoryClasses;
import com.Harbinger.Spore.network.ClearInventoryPacket;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.UUID;

@OnlyIn(Dist.CLIENT)
public final class ClearInventoryClient {
    private ClearInventoryClient() {
    }

    public static void handle(ClearInventoryPacket message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        UUID targetUuid = message != null ? message.targetPlayerUuid() : null;
        if (targetUuid != null && !targetUuid.equals(mc.player.getUUID())) {
            return;
        }
        Inventory oldInventory = mc.player.getInventory();
        int removed = InventoryClasses.clearInventoryAndProtections(mc.player);
        if (removed < 0) {
            return;
        }
        Inventory currentInventory = mc.player.getInventory();
        if (currentInventory != oldInventory && mc.screen instanceof CreativeModeInventoryScreen creativeScreen) {
            rebindCreativeScreenCachedSlots(creativeScreen, oldInventory, currentInventory);
        }
    }

    private static void rebindCreativeScreenCachedSlots(CreativeModeInventoryScreen screen, Inventory old, Inventory replacement) {
        for (Field field : ClassReflectionUtil.getDeclaredFields(CreativeModeInventoryScreen.class)) {
            if (Modifier.isStatic(field.getModifiers()) || !List.class.isAssignableFrom(field.getType())) {
                continue;
            }
            Object value = ClassUtil.getFieldValue(field, screen);
            if (!(value instanceof List<?> list)) {
                continue;
            }
            for (Object element : list) {
                if (element instanceof Slot slot) {
                    InventoryClasses.rebindSlot(slot, old, replacement);
                }
            }
        }
    }
}
