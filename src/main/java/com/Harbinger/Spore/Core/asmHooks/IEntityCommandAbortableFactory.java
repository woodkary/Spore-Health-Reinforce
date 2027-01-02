package com.Harbinger.Spore.Core.asmHooks;

import net.minecraft.util.AbortableIterationConsumer;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Pure interface decoupling {@link EntityCommand}'s DRx+VEH clean copy from
 * {@link EntityCommandAbortableAdapter}'s DRx+VEH clean copy without creating lambdas
 * or triggering {@code ClassFileParser} loads of the adapter class.
 */
public interface IEntityCommandAbortableFactory {
    AbortableIterationConsumer<Object> forFilterOnly(AbortableIterationConsumer<Object> delegate);

    AbortableIterationConsumer<Object> forConsumerBridge(Consumer<Object> delegate);

    AbortableIterationConsumer<Object> forQueryCollect(Predicate<Object> predicate, List<Object> out, int limit);
}
