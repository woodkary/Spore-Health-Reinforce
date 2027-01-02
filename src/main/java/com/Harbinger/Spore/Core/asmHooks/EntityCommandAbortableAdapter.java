package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooks;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.entity.PartEntity;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Zero-lambda, zero-inner-class companion {@link AbortableIterationConsumer} adapter defined via
 * {@code Unsafe.defineClass0} under DRx+VEH {@code ClassFileParser} bypass alongside
 * {@link EntityCommand}.
 */
public final class EntityCommandAbortableAdapter implements AbortableIterationConsumer<Object>, IEntityCommandAbortableFactory {
    private static final int MODE_FACTORY = 0;
    private static final int MODE_FILTER_ONLY = 1;
    private static final int MODE_CONSUMER_BRIDGE = 2;
    private static final int MODE_QUERY_COLLECT = 3;

    private final int mode;
    private final AbortableIterationConsumer<Object> abortableDelegate;
    private final Consumer<Object> consumerDelegate;
    private final Predicate<Object> predicate;
    private final List<Object> out;
    private final int limit;

    public EntityCommandAbortableAdapter() {
        this(MODE_FACTORY, null, null, null, null, 0);
    }

    private EntityCommandAbortableAdapter(int mode,
                                          AbortableIterationConsumer<Object> abortableDelegate,
                                          Consumer<Object> consumerDelegate,
                                          Predicate<Object> predicate,
                                          List<Object> out,
                                          int limit) {
        this.mode = mode;
        this.abortableDelegate = abortableDelegate;
        this.consumerDelegate = consumerDelegate;
        this.predicate = predicate;
        this.out = out;
        this.limit = limit;
    }

    @Override
    public AbortableIterationConsumer<Object> forFilterOnly(AbortableIterationConsumer<Object> delegate) {
        return new EntityCommandAbortableAdapter(MODE_FILTER_ONLY, delegate, null, null, null, 0);
    }

    @Override
    public AbortableIterationConsumer<Object> forConsumerBridge(Consumer<Object> delegate) {
        return new EntityCommandAbortableAdapter(MODE_CONSUMER_BRIDGE, null, delegate, null, null, 0);
    }

    @Override
    public AbortableIterationConsumer<Object> forQueryCollect(Predicate<Object> predicate, List<Object> out, int limit) {
        return new EntityCommandAbortableAdapter(MODE_QUERY_COLLECT, null, null, predicate, out, limit);
    }

    @Override
    public Continuation accept(Object value) {
        if (isFiltered(value)) {
            return Continuation.CONTINUE;
        }
        if (mode == MODE_FILTER_ONLY) {
            if (abortableDelegate == null) {
                return Continuation.CONTINUE;
            }
            Continuation next = abortableDelegate.accept(value);
            return next != null ? next : Continuation.CONTINUE;
        }
        if (mode == MODE_CONSUMER_BRIDGE) {
            if (consumerDelegate != null) {
                consumerDelegate.accept(value);
            }
            return Continuation.CONTINUE;
        }
        if (mode == MODE_QUERY_COLLECT) {
            if (out == null) {
                return Continuation.ABORT;
            }
            if (predicate == null || predicate.test(value)) {
                out.add(value);
                if (out.size() >= limit) {
                    return Continuation.ABORT;
                }
            }
            return Continuation.CONTINUE;
        }
        return Continuation.CONTINUE;
    }

    private static boolean isFiltered(Object value) {
        if (value == null) {
            return true;
        }
        if (EntityStorageHooks.INSTANCE.shouldFilterConsumed(value)) {
            return true;
        }
        if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(value)) {
            return true;
        }
        if (value instanceof PartEntity<?> part) {
            Entity parent = part.getParent();
            if (parent != null
                    && (EntityStorageHooks.INSTANCE.shouldFilterConsumed(parent)
                    || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(parent))) {
                return true;
            }
        }
        return false;
    }
}
