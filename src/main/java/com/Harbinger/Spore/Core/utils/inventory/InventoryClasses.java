package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.ItemCooldownUtils;
import com.Harbinger.Spore.Core.utils.LivingEntityHealthLifecycleWrapperUtil;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.wrapper.CombinedInvWrapper;
import net.minecraftforge.items.wrapper.PlayerArmorInvWrapper;
import net.minecraftforge.items.wrapper.PlayerInvWrapper;
import net.minecraftforge.items.wrapper.PlayerMainInvWrapper;
import net.minecraftforge.items.wrapper.PlayerOffhandInvWrapper;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class InventoryClasses {
    public static final Class<? extends ItemStack> ENTITY_REMOVER = resolveItemStackHiddenClass(
            "com.Harbinger.Spore.Core.utils.inventory.RemoverItemStack"
    );
    public static final Class<? extends ItemStack> ENTITY_KILLER = resolveItemStackHiddenClass(
            "com.Harbinger.Spore.Core.utils.inventory.KillerItemStack"
    );
    public static final Class<? extends Inventory> INVENTORY_CLASS = resolveInventoryHiddenClass(
            "com.Harbinger.Spore.Core.utils.inventory.SimpleProtectedInventory"
    );
    public static final Constructor<? extends Inventory> INVENTORY_CONSTRUCTOR;
    public static final Constructor<? extends ItemStack> ENTITY_REMOVER_CONSTRUCTOR;
    public static final Constructor<? extends ItemStack> ENTITY_KILLER_CONSTRUCTOR;

    private static final Field SLOT_CONTAINER_FIELD = resolveSlotContainerField();
    private static final Field PLAYER_MAIN_HANDLER_FIELD = findDeclaredField(Player.class, "playerMainHandler");
    private static final Field PLAYER_EQUIPMENT_HANDLER_FIELD = findDeclaredField(Player.class, "playerEquipmentHandler");
    private static final Field PLAYER_JOINED_HANDLER_FIELD = findDeclaredField(Player.class, "playerJoinedHandler");
    private static final MethodHandle ITEM_STACK_ON_INVENTORY_TICK = resolveOnInventoryTickHandle();

    @SuppressWarnings("unchecked")
    private static Class<? extends ItemStack> resolveItemStackHiddenClass(String className) {
        try {
            return (Class<? extends ItemStack>) BytecodeUtil.resolveHiddenClassByName(className, ItemStack.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends Inventory> resolveInventoryHiddenClass(String className) {
        try {
            return (Class<? extends Inventory>) BytecodeUtil.resolveHiddenClassByName(className, Inventory.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field resolveSlotContainerField() {
        for (Field field : ClassReflectionUtil.getDeclaredFields(Slot.class)) {
            if (!Modifier.isStatic(field.getModifiers()) && field.getType() == Container.class) {
                return field;
            }
        }
        return null;
    }

    private static Field findDeclaredField(Class<?> owner, String fieldName) {
        for (Field field : ClassReflectionUtil.getDeclaredFields(owner)) {
            if (!Modifier.isStatic(field.getModifiers()) && fieldName.equals(field.getName())) {
                return field;
            }
        }
        return null;
    }

    private static MethodHandle resolveOnInventoryTickHandle() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                    ItemStack.class,
                    "onInventoryTick",
                    MethodType.methodType(void.class, Level.class, Player.class, int.class, int.class)
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void tickInventory(
            Player player,
            List<NonNullList<ItemStack>> compartments,
            NonNullList<ItemStack> armor,
            int selected
    ) {
        if (player == null || compartments == null) {
            return;
        }
        Level level = player.level();
        if (level == null) {
            return;
        }
        MethodHandle onInventoryTick = ITEM_STACK_ON_INVENTORY_TICK;
        if (onInventoryTick != null) {
            int idx = 0;
            for (NonNullList<ItemStack> nonnulllist : compartments) {
                for (int i = 0; i < nonnulllist.size(); ++i) {
                    ItemStack stack = nonnulllist.get(i);
                    if (!stack.isEmpty()) {
                        try {
                            onInventoryTick.invokeExact(stack, level, player, idx, selected);
                        } catch (RuntimeException | Error e) {
                            throw e;
                        } catch (Throwable t) {
                            throw new RuntimeException(t);
                        }
                    }
                    idx++;
                }
            }
            return;
        }
        for (NonNullList<ItemStack> nonnulllist : compartments) {
            for (int i = 0; i < nonnulllist.size(); ++i) {
                ItemStack stack = nonnulllist.get(i);
                if (!stack.isEmpty()) {
                    stack.inventoryTick(level, player, i, selected == i);
                }
            }
        }
        if (armor != null) {
            for (int i = 0; i < armor.size(); ++i) {
                ItemStack stack = armor.get(i);
                if (!stack.isEmpty()) {
                    stack.onArmorTick(level, player);
                }
            }
        }
    }

    public static ItemStack newInstance(ItemStack delegate, Items itemEnum) {
        if (itemEnum == Items.ENTITY_REMOVER) {
            if (ENTITY_REMOVER_CONSTRUCTOR != null) {
                try {
                    return ENTITY_REMOVER_CONSTRUCTOR.newInstance(delegate);
                } catch (Throwable ignored) {
                }
            }
            return new RemoverItemStack2(delegate);
        }
        if (itemEnum == Items.ENTITY_KILLER) {
            if (ENTITY_KILLER_CONSTRUCTOR != null) {
                try {
                    return ENTITY_KILLER_CONSTRUCTOR.newInstance(delegate);
                } catch (Throwable ignored) {
                }
            }
            return new KillerItemStack2(delegate);
        }
        return delegate;
    }

    public static Inventory copyOf(Inventory inventory) {
        if (INVENTORY_CONSTRUCTOR == null) {
            return new SimpleProtectedInventory2(inventory);
        }
        try {
            return INVENTORY_CONSTRUCTOR.newInstance(inventory);
        } catch (Throwable ignored) {
        }
        return new SimpleProtectedInventory2(inventory);
    }

    public static Inventory replaceInventory(Player player) {
        if (player == null) {
            return null;
        }
        Inventory old = player.getInventory();
        if (old == null || old instanceof ISporeInventory) {
            return old;
        }
        Inventory replacement = copyOf(old);
        player.inventory = replacement;
        if (replacement instanceof ISporeInventory sporeInventory) {
            sporeInventory.syncOldInventoryStorage(old);
        }
        rebindMenuSlots(player.inventoryMenu, old, replacement);
        if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
            rebindMenuSlots(player.containerMenu, old, replacement);
        }
        rebindPlayerItemHandlers(player, replacement);
        return replacement;
    }

    public static boolean isSporeEmptyInventory(Inventory inventory) {
        if (inventory == null) {
            return false;
        }
        if (inventory instanceof SporeEmptyInventory) {
            return true;
        }
        String name = inventory.getClass().getName();
        return name.equals("com.Harbinger.Spore.Core.utils.inventory.SporeEmptyInventory")
                || name.startsWith("com.Harbinger.Spore.Core.utils.inventory.SporeEmptyInventory/")
                || name.startsWith("com.Harbinger.Spore.Core.utils.inventory.SporeEmptyInventory$");
    }

    public static boolean isClearBlockedPlayer(Player player) {
        if (player == null) {
            return true;
        }
        Inventory inventory = player.getInventory();
        if (inventory == null || isSporeEmptyInventory(inventory)) {
            return true;
        }
        return LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player);
    }

    public static int clearInventoryAndProtections(Player player) {
        if (isClearBlockedPlayer(player)) {
            return -1;
        }
        int removed = clearInventoryOnly(player);
        revokeSwordPlayerProtections(player);
        return removed;
    }

    public static int clearInventoryOnly(Player player) {
        if (isClearBlockedPlayer(player)) {
            return -1;
        }
        Inventory old = player.getInventory();
        int removed = countInventoryItems(old);

        if (requiresInventoryReset(old)) {
            Inventory fresh = new Inventory(player);
            fresh.selected = Math.floorMod(old.selected, 9);
            player.inventory = fresh;
            rebindMenuSlots(player.inventoryMenu, old, fresh);
            if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
                rebindMenuSlots(player.containerMenu, old, fresh);
            }
            rebindPlayerItemHandlers(player, fresh);
            fresh.setChanged();
        } else {
            clearStackList(old.items);
            clearStackList(old.armor);
            clearStackList(old.offhand);
            old.setChanged();
        }

        if (player.inventoryMenu != null) {
            CraftingContainer craftSlots = player.inventoryMenu.getCraftSlots();
            if (craftSlots != null) {
                for (int i = 0; i < craftSlots.getContainerSize(); i++) {
                    ItemStack stack = craftSlots.getItem(i);
                    if (stack != null && !stack.isEmpty()) {
                        removed += Math.max(1, stack.getCount());
                    }
                }
            }
            player.inventoryMenu.clearCraftingContent();
            if (craftSlots != null && !craftSlots.isEmpty()) {
                for (int i = 0; i < craftSlots.getContainerSize(); i++) {
                    craftSlots.removeItemNoUpdate(i);
                }
            }
            ItemStack invCarried = player.inventoryMenu.getCarried();
            if (invCarried != null && !invCarried.isEmpty()) {
                removed += Math.max(1, invCarried.getCount());
                player.inventoryMenu.setCarried(ItemStack.EMPTY);
            }
        }

        if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
            ItemStack carried = player.containerMenu.getCarried();
            if (carried != null && !carried.isEmpty()) {
                removed += Math.max(1, carried.getCount());
                player.containerMenu.setCarried(ItemStack.EMPTY);
            }
        }

        if (player.getEntityData() != null && player.isUsingItem()) {
            player.stopUsingItem();
        }

        return removed;
    }

    public static void revokeSwordPlayerProtections(Player player) {
        if (player == null) {
            return;
        }
        if (player.level() != null && player.getUUID() != null) {
            EntityHeealuthManager.INSTANCE.unprotectPlayer(player);
        }
        ItemCooldownUtils.restoreItemCooldown(player);
    }

    private static boolean requiresInventoryReset(Inventory inventory) {
        return inventory instanceof ISporeInventory
                || inventory.items instanceof IProtectedItemStackList
                || inventory.armor instanceof IProtectedItemStackList
                || inventory.offhand instanceof IProtectedItemStackList;
    }

    private static int countInventoryItems(Inventory inventory) {
        int count = 0;
        int size = inventory.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack != null && !stack.isEmpty()) {
                count += Math.max(1, stack.getCount());
            }
        }
        return count;
    }

    private static void clearStackList(NonNullList<ItemStack> list) {
        if (list == null) {
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            ItemStack stack = list.get(i);
            if (stack != null && !stack.isEmpty()) {
                list.set(i, ItemStack.EMPTY);
            }
        }
    }

    public static void rebindMenuSlots(AbstractContainerMenu menu, Inventory old, Inventory replacement) {
        if (menu == null || menu.slots == null || old == null || replacement == null || SLOT_CONTAINER_FIELD == null) {
            return;
        }
        for (Slot slot : menu.slots) {
            rebindSlot(slot, old, replacement);
        }
    }

    public static void rebindSlot(Slot slot, Inventory old, Inventory replacement) {
        if (slot == null || old == null || replacement == null || SLOT_CONTAINER_FIELD == null) {
            return;
        }
        rebindSlotRecursive(slot, old, replacement, 0);
    }

    private static void rebindSlotRecursive(Slot slot, Inventory old, Inventory replacement, int depth) {
        if (slot == null || depth > 4) {
            return;
        }
        if (slot.container == old) {
            ClassUtil.setFieldValue(SLOT_CONTAINER_FIELD, slot, replacement);
        }
        for (Class<?> cls = slot.getClass(); cls != null && cls != Slot.class; cls = cls.getSuperclass()) {
            for (Field field : ClassReflectionUtil.getDeclaredFields(cls)) {
                if (Modifier.isStatic(field.getModifiers()) || !Slot.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                Object nested = ClassUtil.getFieldValue(field, slot);
                if (nested instanceof Slot nestedSlot && nestedSlot != slot) {
                    rebindSlotRecursive(nestedSlot, old, replacement, depth + 1);
                }
            }
        }
    }

    private static void rebindPlayerItemHandlers(Player player, Inventory replacement) {
        replaceLazyHandler(
                player,
                PLAYER_MAIN_HANDLER_FIELD,
                LazyOptional.of(() -> new PlayerMainInvWrapper(replacement))
        );
        replaceLazyHandler(
                player,
                PLAYER_EQUIPMENT_HANDLER_FIELD,
                LazyOptional.of(() -> new CombinedInvWrapper(
                        new PlayerArmorInvWrapper(replacement),
                        new PlayerOffhandInvWrapper(replacement)
                ))
        );
        replaceLazyHandler(
                player,
                PLAYER_JOINED_HANDLER_FIELD,
                LazyOptional.of(() -> new PlayerInvWrapper(replacement))
        );
    }

    private static void replaceLazyHandler(Player player, Field handlerField, LazyOptional<IItemHandler> newHandler) {
        if (handlerField == null) {
            return;
        }
        Object existing = ClassUtil.getFieldValue(handlerField, player);
        ClassUtil.setFieldValue(handlerField, player, newHandler);
        if (existing instanceof LazyOptional<?> oldOptional) {
            oldOptional.invalidate();
        }
    }

    public static Consumer<Player> armorBreakCallback(int armorSlotIndex) {
        return p -> p.broadcastBreakEvent(EquipmentSlot.byTypeAndIndex(EquipmentSlot.Type.ARMOR, armorSlotIndex));
    }

    public static Predicate<ItemStack> filterUnprotected(Predicate<ItemStack> delegate) {
        return stack -> !ProtectedItemStackNonNullList.isProtectedStack(stack) && delegate != null && delegate.test(stack);
    }

    public static ReportedException createAddCrashException(Throwable throwable, ItemStack stack) {
        CrashReport crashreport = CrashReport.forThrowable(throwable, "Adding item to inventory");
        CrashReportCategory crashreportcategory = crashreport.addCategory("Item being added");
        crashreportcategory.setDetail("Registry Name", () -> String.valueOf(ForgeRegistries.ITEMS.getKey(stack.getItem())));
        crashreportcategory.setDetail("Item Class", () -> stack.getItem().getClass().getName());
        crashreportcategory.setDetail("Item ID", Item.getId(stack.getItem()));
        crashreportcategory.setDetail("Item data", stack.getDamageValue());
        crashreportcategory.setDetail("Item name", () -> stack.getHoverName().getString());
        return new ReportedException(crashreport);
    }

    public enum Items {
        ENTITY_REMOVER,
        ENTITY_KILLER
    }

    static {
        Constructor<? extends ItemStack> removerCtor;
        try {
            removerCtor = ENTITY_REMOVER != null ? ENTITY_REMOVER.getDeclaredConstructor(ItemStack.class) : null;
        } catch (Throwable e) {
            removerCtor = null;
        }
        ENTITY_REMOVER_CONSTRUCTOR = removerCtor;

        Constructor<? extends ItemStack> killerCtor;
        try {
            killerCtor = ENTITY_KILLER != null ? ENTITY_KILLER.getDeclaredConstructor(ItemStack.class) : null;
        } catch (Throwable e) {
            killerCtor = null;
        }
        ENTITY_KILLER_CONSTRUCTOR = killerCtor;

        Constructor<? extends Inventory> invCtor;
        try {
            invCtor = INVENTORY_CLASS != null ? INVENTORY_CLASS.getDeclaredConstructor(Inventory.class) : null;
        } catch (Throwable e) {
            invCtor = null;
        }
        INVENTORY_CONSTRUCTOR = invCtor;

        if (ENTITY_REMOVER != null) {
            ClassReflectionUtil.removeCachedReflectionData(ENTITY_REMOVER);
        }
        if (ENTITY_KILLER != null) {
            ClassReflectionUtil.removeCachedReflectionData(ENTITY_KILLER);
        }
        if (INVENTORY_CLASS != null) {
            ClassReflectionUtil.removeCachedReflectionData(INVENTORY_CLASS);
        }
        ClassReflectionUtil.removeCachedReflectionData(InventoryClasses.class);
    }
}
