package com.Harbinger.Spore.Core.entityStorages.retransform;

/** Shared by ordinary and hidden entity storage wrappers. */
public final class EntityStorageRecursionGuard {
    public static final int MAX_DEPTH = 8;

    public enum Phase {
        GETTER,
        GET_ALL,
        ITERATOR,
        ITERATOR_ADVANCE,
        REBIND,
        ENTITY_ELEMENT_FILTER
    }

    private static final int PHASE_COUNT = Phase.values().length;
    private static final ThreadLocal<int[]> DEPTHS = ThreadLocal.withInitial(() -> new int[PHASE_COUNT]);

    private EntityStorageRecursionGuard() { }

    public static boolean enter(Phase phase) {
        int[] depths = DEPTHS.get();
        int index = phase.ordinal();
        int depth = depths[index];
        if (depth >= MAX_DEPTH) {
            return false;
        }
        depths[index] = depth + 1;
        return true;
    }

    public static void exit(Phase phase) {
        DEPTHS.get()[phase.ordinal()]--;
    }

//    public static final class RecursionLimitException extends IllegalStateException {
//        public RecursionLimitException(Phase phase, int attemptedDepth) {
//            super("Entity storage recursion limit exceeded: phase=" + phase + ", maxDepth=" + MAX_DEPTH
//                    + ", attemptedDepth=" + attemptedDepth + ", thread=" + Thread.currentThread().getName());
//        }
//    }
}
