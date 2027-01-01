package com.Harbinger.Spore.Core.utils.inventory;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Live read-through {@link List} view passed to {@link net.minecraft.core.NonNullList#NonNullList(List, Object)}
 * so direct bypass mutations against {@code NonNullList.list} ({@code f_122773_}) are silently ignored
 * without throwing {@link UnsupportedOperationException}.
 */
public final class SilentReadOnlyItemStackList extends AbstractList<ItemStack> implements RandomAccess {
    private static final ItemStack[] EMPTY_SLOTS = new ItemStack[0];

    @SuppressWarnings("unchecked")
    public static final Class<? extends List<ItemStack>> LIST_CLASS =
            ClassUtil.isHiddenOrFallbackCopy(SilentReadOnlyItemStackList.class)
                    ? SilentReadOnlyItemStackList.class
                    : (Class<? extends List<ItemStack>>) BytecodeUtil.resolveHiddenClassOrSelf(
                    SilentReadOnlyItemStackList.class,
                    ItemStack[].class,
                    int.class,
                    int.class
            );

    private static volatile MethodHandle constructor;
    public static final List<ItemStack> EMPTY;

    static {
        if (!ClassUtil.isHiddenOrFallbackCopy(SilentReadOnlyItemStackList.class)) {
            constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    null,
                    LIST_CLASS,
                    SilentReadOnlyItemStackList.class,
                    ItemStack[].class,
                    int.class,
                    int.class
            );
            if (LIST_CLASS != SilentReadOnlyItemStackList.class) {
                ClassReflectionUtil.removeCachedReflectionData(LIST_CLASS);
            }
            ClassReflectionUtil.removeCachedReflectionData(SilentReadOnlyItemStackList.class);
            EMPTY = newInstance(EMPTY_SLOTS, 0, 0);
        } else {
            EMPTY = new SilentReadOnlyItemStackList(EMPTY_SLOTS, 0, 0);
        }
    }

    private final ItemStack[] slots;
    private final int offset;
    private final int length;

    public SilentReadOnlyItemStackList(ItemStack[] slots) {
        this(slots, 0, slots == null ? 0 : slots.length);
    }

    public SilentReadOnlyItemStackList(ItemStack[] slots, int offset, int length) {
        ItemStack[] safeSlots = slots == null ? EMPTY_SLOTS : slots;
        int safeOffset = Math.max(0, Math.min(offset, safeSlots.length));
        int safeLength = Math.max(0, Math.min(length, safeSlots.length - safeOffset));
        this.slots = safeSlots;
        this.offset = safeOffset;
        this.length = safeLength;
    }

    public static List<ItemStack> ofSlots(ItemStack[] slots) {
        if (slots == null || slots.length == 0) {
            return EMPTY;
        }
        return newInstance(slots, 0, slots.length);
    }

    public static List<ItemStack> singleton(ItemStack stack) {
        return newInstance(new ItemStack[]{stack}, 0, 1);
    }

    @SuppressWarnings("unchecked")
    public static List<ItemStack> newInstance(ItemStack[] slots, int offset, int length) {
        MethodHandle ctor = constructor;
        if (ctor == null && !ClassUtil.isHiddenOrFallbackCopy(SilentReadOnlyItemStackList.class)) {
            ctor = MethodHandleUtil.INSTANCE.ensureConstructor(
                    null,
                    LIST_CLASS,
                    SilentReadOnlyItemStackList.class,
                    ItemStack[].class,
                    int.class,
                    int.class
            );
            constructor = ctor;
        }
        if (ctor != null) {
            try {
                return (List<ItemStack>) ctor.invoke(slots, offset, length);
            } catch (Throwable t) {
                LogUtil.errorf("failed to instantiate SilentReadOnlyItemStackList: %s", t.getMessage());
            }
        }
        return new SilentReadOnlyItemStackList(slots, offset, length);
    }

    @Override
    public ItemStack get(int index) {
        if (index < 0 || index >= this.length) {
            throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + this.length);
        }
        return this.slots[this.offset + index];
    }

    @Override
    public int size() {
        return this.length;
    }

    @Override
    public boolean isEmpty() {
        return this.length == 0;
    }

    @Override
    public int indexOf(Object o) {
        for (int i = 0; i < this.length; ++i) {
            if (Objects.equals(o, this.slots[this.offset + i])) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int lastIndexOf(Object o) {
        for (int i = this.length - 1; i >= 0; --i) {
            if (Objects.equals(o, this.slots[this.offset + i])) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public boolean contains(Object o) {
        return indexOf(o) >= 0;
    }

    @Override
    public Object @NotNull [] toArray() {
        return Arrays.copyOfRange(this.slots, this.offset, this.offset + this.length, Object[].class);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T @NotNull [] toArray(T @NotNull [] a) {
        if (a.length < this.length) {
            return (T[]) Arrays.copyOfRange(this.slots, this.offset, this.offset + this.length, a.getClass());
        }
        System.arraycopy(this.slots, this.offset, a, 0, this.length);
        if (a.length > this.length) {
            a[this.length] = null;
        }
        return a;
    }

    @Override
    public void forEach(Consumer<? super ItemStack> action) {
        Objects.requireNonNull(action);
        for (int i = 0; i < this.length; ++i) {
            action.accept(this.slots[this.offset + i]);
        }
    }

    @Override
    public @NotNull Spliterator<ItemStack> spliterator() {
        return Spliterators.spliterator(
                this.slots,
                this.offset,
                this.offset + this.length,
                Spliterator.ORDERED | Spliterator.SIZED | Spliterator.SUBSIZED
        );
    }

    @Override
    public @NotNull Iterator<ItemStack> iterator() {
        return new SilentReadOnlyItemStackIterator(this.slots, this.offset, this.length, 0);
    }

    @Override
    public @NotNull ListIterator<ItemStack> listIterator() {
        return new SilentReadOnlyItemStackIterator(this.slots, this.offset, this.length, 0);
    }

    @Override
    public @NotNull ListIterator<ItemStack> listIterator(int index) {
        if (index < 0 || index > this.length) {
            throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + this.length);
        }
        return new SilentReadOnlyItemStackIterator(this.slots, this.offset, this.length, index);
    }

    @Override
    public @NotNull List<ItemStack> subList(int fromIndex, int toIndex) {
        if (fromIndex < 0) {
            throw new IndexOutOfBoundsException("fromIndex = " + fromIndex);
        }
        if (toIndex > this.length) {
            throw new IndexOutOfBoundsException("toIndex = " + toIndex);
        }
        if (fromIndex > toIndex) {
            throw new IllegalArgumentException("fromIndex(" + fromIndex + ") > toIndex(" + toIndex + ")");
        }
        return newInstance(this.slots, this.offset + fromIndex, toIndex - fromIndex);
    }

    @Override
    public ItemStack set(int index, ItemStack element) {
        if (index >= 0 && index < this.length) {
            return this.slots[this.offset + index];
        }
        return ItemStack.EMPTY;
    }

    @Override
    public boolean add(ItemStack element) {
        return false;
    }

    @Override
    public void add(int index, ItemStack element) {
        // Silent no-op.
    }

    @Override
    public boolean addAll(@NotNull Collection<? extends ItemStack> c) {
        return false;
    }

    @Override
    public boolean addAll(int index, @NotNull Collection<? extends ItemStack> c) {
        return false;
    }

    @Override
    public ItemStack remove(int index) {
        if (index >= 0 && index < this.length) {
            return this.slots[this.offset + index];
        }
        return ItemStack.EMPTY;
    }

    @Override
    public boolean remove(Object o) {
        return false;
    }

    @Override
    public boolean removeAll(@NotNull Collection<?> c) {
        return false;
    }

    @Override
    public boolean retainAll(@NotNull Collection<?> c) {
        return false;
    }

    @Override
    public boolean removeIf(@NotNull Predicate<? super ItemStack> filter) {
        return false;
    }

    @Override
    public void replaceAll(@NotNull UnaryOperator<ItemStack> operator) {
        // Silent no-op: block direct NonNullList.list bypass writes without throwing.
    }

    @Override
    public void clear() {
        // Silent no-op.
    }

    @Override
    protected void removeRange(int fromIndex, int toIndex) {
        // Silent no-op.
    }

    @Override
    public void sort(@Nullable Comparator<? super ItemStack> c) {
        // Silent no-op.
    }
}
