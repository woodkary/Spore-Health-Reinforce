package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageRecursionGuard.Phase;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.util.AbortableIterationConsumer;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Named adapters keep exception and abort semantics at the original call site. */
public final class EntityStorageViews {
    private EntityStorageViews() { }

    public static final class VisiblePredicate<T> implements Predicate<T> {
        private final IEntityStorageHooks hooks;
        private final Predicate<T> delegate;

        public VisiblePredicate(IEntityStorageHooks hooks, Predicate<T> delegate) {
            this.hooks = hooks;
            this.delegate = delegate;
        }

        @Override public boolean test(T value) {
            return !hooks.shouldFilterConsumed(value) && (delegate == null || delegate.test(value));
        }
    }

    public static final class FilteringConsumer<T> implements Consumer<T> {
        private final IEntityStorageHooks hooks;
        private final Consumer<T> delegate;

        public FilteringConsumer(IEntityStorageHooks hooks, Consumer<T> delegate) {
            this.hooks = hooks;
            this.delegate = Objects.requireNonNull(delegate);
        }

        @Override public void accept(T value) {
            if (!hooks.shouldFilterConsumed(value)) delegate.accept(value);
        }
    }

    public static final class EntityFilteringConsumer<T> implements Consumer<T> {
        private final IEntityStorageHooks hooks;
        private final Consumer<T> delegate;

        public EntityFilteringConsumer(IEntityStorageHooks hooks, Consumer<T> delegate) {
            this.hooks = hooks;
            this.delegate = Objects.requireNonNull(delegate);
        }

        @Override public void accept(T value) {
            if (!hooks.shouldFilterEntityElement(value)) delegate.accept(value);
        }
    }

    public static final class FilteringAbortableConsumer<T> implements AbortableIterationConsumer<T> {
        private final IEntityStorageHooks hooks;
        private final AbortableIterationConsumer<T> delegate;

        public FilteringAbortableConsumer(IEntityStorageHooks hooks, AbortableIterationConsumer<T> delegate) {
            this.hooks = hooks;
            this.delegate = Objects.requireNonNull(delegate);
        }

        @Override public Continuation accept(T value) {
            return hooks.shouldFilterConsumed(value) ? Continuation.CONTINUE : delegate.accept(value);
        }
    }

    public static final class FilteringIterable<T> implements Iterable<T> {
        private final IEntityStorageHooks hooks;
        private final Iterable<T> source;

        public FilteringIterable(IEntityStorageHooks hooks, Iterable<T> source) {
            this.hooks = hooks;
            this.source = source;
        }

        @Override public Iterator<T> iterator() {
            if(!EntityStorageRecursionGuard.enter(Phase.ITERATOR)){
                return Collections.emptyIterator();
            }
            try {
                return new FilteringIterator<>(hooks, source.iterator());
            } finally {
                EntityStorageRecursionGuard.exit(Phase.ITERATOR);
            }
        }
    }

    /** Read-only iterator: never forwards remove after hasNext has advanced the source. */
    public static class FilteringIterator<T> implements Iterator<T> {
        private final IEntityStorageHooks hooks;
        private final Iterator<T> source;
        private T pending;
        private boolean ready;

        public FilteringIterator(IEntityStorageHooks hooks, Iterator<T> source) {
            this.hooks = hooks;
            this.source = source;
        }

        @Override public boolean hasNext() {
            if(!EntityStorageRecursionGuard.enter(Phase.ITERATOR_ADVANCE)){
                return false;
            }
            try {
                if (ready && hooks.shouldFilterConsumed(pending)) {
                    pending = null;
                    ready = false;
                }
                while (!ready && source.hasNext()) {
                    T value = source.next();
                    if (!hooks.shouldFilterConsumed(value)) {
                        pending = value;
                        ready = true;
                    }
                }
                return ready;
            } finally {
                EntityStorageRecursionGuard.exit(Phase.ITERATOR_ADVANCE);
            }
        }

        @Override public T next() {
            if (!hasNext()) throw new NoSuchElementException();
            T value = pending;
            pending = null;
            ready = false;
            return value;
        }

        @Override public void remove() {
            throw new UnsupportedOperationException("Read-only filtered entity iterator");
        }
    }

    public static final class FilteringObjectIterator<T> extends FilteringIterator<T> implements ObjectIterator<T> {
        public FilteringObjectIterator(IEntityStorageHooks hooks, ObjectIterator<T> source) { super(hooks, source); }
    }

    /** Preserves ordering, backing-list changes and the original list's supported mutations. */
    public static final class VisibleList<T> extends AbstractList<T> {
        private final IEntityStorageHooks hooks;
        private final List<T> source;

        public VisibleList(IEntityStorageHooks hooks, List<T> source) {
            this.hooks = hooks;
            this.source = source;
        }

        private int sourceIndex(int index, boolean insertion) {
            if (index < 0) throw new IndexOutOfBoundsException(index);
            int visible = 0;
            for (int i = 0; i < source.size(); ++i) {
                if (!hooks.shouldFilterConsumed(source.get(i)) && visible++ == index) return i;
            }
            if (insertion && index == visible) return source.size();
            throw new IndexOutOfBoundsException(index);
        }

        @Override public int size() { return hooks.visibleIterableCount(source); }
        @Override public Iterator<T> iterator() { return new CollectionIterator<>(hooks, source); }
        @Override public T get(int index) { return source.get(sourceIndex(index, false)); }
        @Override public T set(int index, T value) { return source.set(sourceIndex(index, false), value); }
        @Override public T remove(int index) { return source.remove(sourceIndex(index, false)); }
        @Override public void add(int index, T value) { source.add(sourceIndex(index, true), value); }
        @Override public boolean remove(Object value) { return source.remove(value); }
        @Override public void clear() { source.clear(); }
        @Override public boolean removeAll(Collection<?> values) { return source.removeAll(values); }
        @Override public boolean retainAll(Collection<?> values) { return source.retainAll(values); }
    }

    /** Live collection view; its snapshot cursor removes the last returned source identity. */
    public static final class VisibleCollection<T> extends AbstractCollection<T> {
        private final IEntityStorageHooks hooks;
        private final Collection<T> source;

        public VisibleCollection(IEntityStorageHooks hooks, Collection<T> source) {
            this.hooks = hooks;
            this.source = source;
        }

        @Override public int size() { return hooks.visibleIterableCount(source); }
        @Override public boolean add(T value) { return source.add(value); }
        @Override public boolean contains(Object value) {
            return !hooks.shouldFilterConsumed(value) && source.contains(value);
        }
        @Override public boolean remove(Object value) {
            return source.remove(value);
        }
        @Override public void clear() { source.clear(); }
        @Override public boolean removeAll(Collection<?> values) { return source.removeAll(values); }
        @Override public boolean retainAll(Collection<?> values) { return source.retainAll(values); }
        @Override public Iterator<T> iterator() { return new CollectionIterator<>(hooks, source); }
    }

    public static final class CollectionIterator<T> implements Iterator<T> {
        private final Collection<T> source;
        private final Iterator<T> snapshot;
        private T last;
        private boolean removable;

        public CollectionIterator(IEntityStorageHooks hooks, Collection<T> source) {
            this.source = source;
            this.snapshot = new FilteringIterator<>(hooks, new ArrayList<>(source).iterator());
        }

        @Override public boolean hasNext() { return snapshot.hasNext(); }
        @Override public T next() {
            last = snapshot.next();
            removable = true;
            return last;
        }
        @Override public void remove() {
            if (!removable) throw new IllegalStateException();
            Iterator<T> actual = source.iterator();
            while (actual.hasNext()) {
                if (actual.next() == last) {
                    actual.remove();
                    removable = false;
                    return;
                }
            }
            removable = false;
        }
    }

    public static final class SectionNormalizer<T> implements Consumer<T> {
        private final IEntityStorageHooks hooks;
        public SectionNormalizer(IEntityStorageHooks hooks) { this.hooks = hooks; }
        @Override public void accept(T section) { hooks.normalizeEntitySectionObject(section); }
    }
}
