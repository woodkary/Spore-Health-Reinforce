package com.Harbinger.Spore.Core.utils.inventory;

import net.minecraft.world.item.ItemStack;

import java.util.ListIterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Consumer;

public final class SilentReadOnlyItemStackIterator implements ListIterator<ItemStack> {
    private final ItemStack[] slots;
    private final int offset;
    private final int length;
    private int cursor;

    public SilentReadOnlyItemStackIterator(ItemStack[] slots, int offset, int length, int cursor) {
        this.slots = slots;
        this.offset = offset;
        this.length = length;
        this.cursor = cursor;
    }

    @Override
    public boolean hasNext() {
        return this.cursor < this.length;
    }

    @Override
    public ItemStack next() {
        if (this.cursor >= this.length) {
            throw new NoSuchElementException();
        }
        return this.slots[this.offset + this.cursor++];
    }

    @Override
    public boolean hasPrevious() {
        return this.cursor > 0;
    }

    @Override
    public ItemStack previous() {
        if (this.cursor <= 0) {
            throw new NoSuchElementException();
        }
        return this.slots[this.offset + --this.cursor];
    }

    @Override
    public int nextIndex() {
        return this.cursor;
    }

    @Override
    public int previousIndex() {
        return this.cursor - 1;
    }

    @Override
    public void remove() {
        // Silent no-op: do not mutate slots, do not rewind cursor, and do not throw.
    }

    @Override
    public void set(ItemStack itemStack) {
        // Silent no-op: do not mutate slots and do not throw.
    }

    @Override
    public void add(ItemStack itemStack) {
        // Silent no-op: do not mutate slots, do not advance cursor, and do not throw.
    }

    @Override
    public void forEachRemaining(Consumer<? super ItemStack> action) {
        Objects.requireNonNull(action);
        while (this.cursor < this.length) {
            action.accept(this.slots[this.offset + this.cursor++]);
        }
    }
}
