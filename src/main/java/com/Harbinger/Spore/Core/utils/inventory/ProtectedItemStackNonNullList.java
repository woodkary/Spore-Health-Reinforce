package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Sitems.BaseWeapons.IBlockableSwordItem;
import net.minecraft.core.NonNullList;
import net.minecraft.world.item.ItemStack;
import org.apache.commons.lang3.Validate;
import org.jetbrains.annotations.NotNull;

import java.lang.invoke.MethodHandle;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

public final class ProtectedItemStackNonNullList extends NonNullList<ItemStack> implements IProtectedItemStackList {
    @SuppressWarnings("unchecked")
    public static final Class<? extends NonNullList<ItemStack>> LIST_CLASS =
            ClassUtil.isHiddenOrFallbackCopy(ProtectedItemStackNonNullList.class)
                    ? ProtectedItemStackNonNullList.class
                    : (Class<? extends NonNullList<ItemStack>>) BytecodeUtil.resolveHiddenClassOrSelf(
                    ProtectedItemStackNonNullList.class,
                    ItemStack[].class
            );

    private static volatile MethodHandle constructor;

    static {
        if (!ClassUtil.isHiddenOrFallbackCopy(ProtectedItemStackNonNullList.class)) {
            constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    null,
                    LIST_CLASS,
                    ProtectedItemStackNonNullList.class,
                    ItemStack[].class
            );
            if (LIST_CLASS != ProtectedItemStackNonNullList.class) {
                ClassReflectionUtil.removeCachedReflectionData(LIST_CLASS);
            }
            ClassReflectionUtil.removeCachedReflectionData(ProtectedItemStackNonNullList.class);
        }
    }

    private final ItemStack[] slots;

    public ProtectedItemStackNonNullList(ItemStack[] slots) {
        super(SilentReadOnlyItemStackList.ofSlots(slots), ItemStack.EMPTY);
        this.slots = slots;
    }

    public static boolean isProtectedStack(ItemStack stack) {
        return stack != null && stack.getItem() instanceof IBlockableSwordItem;
    }

    public static NonNullList<ItemStack> copyOf(List<ItemStack> source, int defaultSize) {
        int minSize = Math.max(0, defaultSize);
        int targetSize = source != null ? Math.max(minSize, source.size()) : minSize;
        ItemStack[] copied = new ItemStack[targetSize];
        for (int i = 0; i < targetSize; ++i) {
            ItemStack value = (source != null && i < source.size()) ? source.get(i) : ItemStack.EMPTY;
            copied[i] = value != null ? value : ItemStack.EMPTY;
        }
        return newInstance(copied);
    }

    public static NonNullList<ItemStack> newInstance(ItemStack[] slots) {
        MethodHandle ctor = constructor;
        if (ctor == null && !ClassUtil.isHiddenOrFallbackCopy(ProtectedItemStackNonNullList.class)) {
            ctor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    null,
                    LIST_CLASS,
                    ProtectedItemStackNonNullList.class,
                    ItemStack[].class
            );
            constructor = ctor;
        }
        if (ctor != null) {
            try {
                return (NonNullList<ItemStack>) ctor.invoke(slots);
            } catch (Throwable t) {
                LogUtil.errorf("failed to instantiate ProtectedItemStackNonNullList: %s", t.getMessage());
            }
        }
        return new ProtectedItemStackNonNullList(slots);
    }

    @Override
    public @NotNull ItemStack get(int index) {
        return this.slots[index];
    }

    @Override
    public ItemStack set(int index, ItemStack element) {
        ItemStack existing = this.slots[index];
        if (isProtectedStack(existing)) {
            return existing;
        }
        Validate.notNull(element);
        this.slots[index] = element;
        return existing;
    }

    @Override
    public void add(int index, ItemStack element) {

    }

    @Override
    public ItemStack remove(int index) {
        return get(index);
    }

    @Override
    public int size() {
        return this.slots.length;
    }

    @Override
    public void clear() {
        for (int i = 0; i < this.slots.length; ++i) {
            if (!isProtectedStack(this.slots[i])) {
                this.slots[i] = ItemStack.EMPTY;
            }
        }
    }

    @Override
    protected void removeRange(int fromIndex, int toIndex) {
        int start = Math.max(0, fromIndex);
        int end = Math.min(this.slots.length, toIndex);
        for (int i = start; i < end; ++i) {
            if (!isProtectedStack(this.slots[i])) {
                this.slots[i] = ItemStack.EMPTY;
            }
        }
    }

    @Override
    public boolean remove(Object o) {
        if (o instanceof ItemStack stack && isProtectedStack(stack)) {
            return false;
        }
        for (int i = 0; i < this.slots.length; ++i) {
            ItemStack current = this.slots[i];
            if (!isProtectedStack(current) && !current.isEmpty() && Objects.equals(current, o)) {
                this.slots[i] = ItemStack.EMPTY;
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean removeAll(@NotNull Collection<?> c) {
        Objects.requireNonNull(c);
        boolean modified = false;
        for (int i = 0; i < this.slots.length; ++i) {
            ItemStack current = this.slots[i];
            if (!isProtectedStack(current) && !current.isEmpty() && c.contains(current)) {
                this.slots[i] = ItemStack.EMPTY;
                modified = true;
            }
        }
        return modified;
    }

    @Override
    public boolean retainAll(@NotNull Collection<?> c) {
        Objects.requireNonNull(c);
        boolean modified = false;
        for (int i = 0; i < this.slots.length; ++i) {
            ItemStack current = this.slots[i];
            if (!isProtectedStack(current) && !current.isEmpty() && !c.contains(current)) {
                this.slots[i] = ItemStack.EMPTY;
                modified = true;
            }
        }
        return modified;
    }

    @Override
    public boolean removeIf(@NotNull Predicate<? super ItemStack> filter) {
        Objects.requireNonNull(filter);
        boolean modified = false;
        for (int i = 0; i < this.slots.length; ++i) {
            ItemStack current = this.slots[i];
            if (!isProtectedStack(current) && !current.isEmpty() && filter.test(current)) {
                this.slots[i] = ItemStack.EMPTY;
                modified = true;
            }
        }
        return modified;
    }

    @Override
    public void replaceAll(@NotNull UnaryOperator<ItemStack> operator) {
        if (operator == null) {
            return;
        }
        for (int i = 0; i < this.slots.length; ++i) {
            ItemStack current = this.slots[i];
            if (!isProtectedStack(current)) {
                ItemStack replacement = operator.apply(current);
                this.slots[i] = replacement == null ? ItemStack.EMPTY : replacement;
            }
        }
    }

    @Override
    public void sort(Comparator<? super ItemStack> c) {
        // Disallow sorting fixed-slot inventory lists to prevent slot corruption or tampering.
    }

    @Override
    public @NotNull Iterator<ItemStack> iterator() {
        return new ProtectedItemStackListIterator(this, this.slots, 0);
    }

    @Override
    public @NotNull ListIterator<ItemStack> listIterator() {
        return new ProtectedItemStackListIterator(this, this.slots, 0);
    }

    @Override
    public @NotNull ListIterator<ItemStack> listIterator(int index) {
        if (index < 0 || index > this.slots.length) {
            throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + this.slots.length);
        }
        return new ProtectedItemStackListIterator(this, this.slots, index);
    }
}
