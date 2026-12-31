package com.Harbinger.Spore.Core.asmHooks;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Pure-JDK, zero-Minecraft-linkage call-site bridge for {@code Iterable.forEach(Consumer)}
 * rewrites installed during native class definition.
 *
 * <p>Both SERVICE/PLUGIN and GAME ClassLoaders share the same underlying
 * {@link AtomicReference} holder via native process-wide state so that early-rewritten call
 * sites transparently activate once the GAME layer binds the entity removal predicate.
 */
public final class SporeIterableForEachHook {
    private static volatile AtomicReference<Predicate<Object>> filterHolder = new AtomicReference<>();
    private static final ThreadLocal<Boolean> IN_FILTER = new ThreadLocal<>();

    private SporeIterableForEachHook() {
    }

    public static void attachFilterHolder(AtomicReference<Predicate<Object>> sharedHolder) {
        if (sharedHolder == null) {
            return;
        }
        AtomicReference<Predicate<Object>> previous = filterHolder;
        if (previous == sharedHolder) {
            return;
        }
        Predicate<Object> existing = previous.get();
        if (existing != null) {
            sharedHolder.compareAndSet(null, existing);
        }
        filterHolder = sharedHolder;
    }

    public static AtomicReference<Predicate<Object>> getFilterHolder() {
        return filterHolder;
    }

    public static void setEntityFilter(Predicate<Object> filter) {
        filterHolder.set(filter);
    }

    public static boolean isEntityFilterInstalled() {
        return filterHolder.get() != null;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static void forEach(Iterable<?> self, Consumer action) {
        Objects.requireNonNull(self);
        Predicate<Object> filter = filterHolder.get();
        if (filter == null) {
            self.forEach(action);
            return;
        }
        Objects.requireNonNull(action);
        if (action instanceof FilteringConsumer<?>) {
            self.forEach(action);
            return;
        }
        self.forEach(new FilteringConsumer<>(filter, action));
    }

    @SuppressWarnings("unchecked")
    public static <T> Consumer<T> wrapConsumer(Consumer<T> action) {
        if (action == null || action instanceof FilteringConsumer<?>) {
            return action;
        }
        Predicate<Object> filter = filterHolder.get();
        if (filter == null) {
            return action;
        }
        return new FilteringConsumer<>(filter, action);
    }

    private static boolean shouldSkip(Predicate<Object> filter, Object element) {
        if (element == null || Boolean.TRUE.equals(IN_FILTER.get())) {
            return false;
        }
        IN_FILTER.set(Boolean.TRUE);
        try {
            return filter.test(element);
        } catch (Throwable ignored) {
            return false;
        } finally {
            IN_FILTER.remove();
        }
    }

    private static final class FilteringConsumer<T> implements Consumer<T> {
        private final Predicate<Object> filter;
        private final Consumer<T> delegate;

        private FilteringConsumer(Predicate<Object> filter, Consumer<T> delegate) {
            this.filter = filter;
            this.delegate = delegate;
        }

        @Override
        public void accept(T value) {
            if (!shouldSkip(filter, value)) {
                delegate.accept(value);
            }
        }
    }
}
