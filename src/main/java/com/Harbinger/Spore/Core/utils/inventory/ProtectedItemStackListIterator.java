package com.Harbinger.Spore.Core.utils.inventory;

import net.minecraft.core.NonNullList;
import net.minecraft.world.item.ItemStack;

import java.util.ListIterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Consumer;

public final class ProtectedItemStackListIterator implements ListIterator<ItemStack> {
    private final NonNullList<ItemStack> owner;
    private final ItemStack[] slots;
    private int cursor;
    private int lastRet = -1;

    public ProtectedItemStackListIterator(NonNullList<ItemStack> owner, ItemStack[] slots, int cursor) {
        this.owner = owner;
        this.slots = slots;
        this.cursor = cursor;
    }

    @Override
    public boolean hasNext() {
        return this.cursor < this.slots.length;
    }

    @Override
    public ItemStack next() {
        if (this.cursor >= this.slots.length) {
            throw new NoSuchElementException();
        }
        this.lastRet = this.cursor;
        return this.slots[this.cursor++];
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
        this.lastRet = --this.cursor;
        return this.slots[this.lastRet];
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
        int index = this.lastRet;
        if (index >= 0 && index < this.slots.length) {
            if (!ProtectedItemStackNonNullList.isProtectedStack(this.slots[index])) {
                this.slots[index] = ItemStack.EMPTY;
            }
            this.lastRet = -1;
        }
    }

    @Override
    public void set(ItemStack itemStack) {
        int index = this.lastRet;
        if (index >= 0 && index < this.slots.length) {
            this.owner.set(index, itemStack);
        }
    }

    @Override
    public void add(ItemStack itemStack) {
        // Fixed-slot inventory list: ignore structural insertion without throwing or advancing cursor.
    }

    @Override
    public void forEachRemaining(Consumer<? super ItemStack> action) {
        Objects.requireNonNull(action);
        while (this.cursor < this.slots.length) {
            this.lastRet = this.cursor;
            action.accept(this.slots[this.cursor++]);
        }
    }
}
