package com.Harbinger.Spore.Core.utils.threads;

import com.Harbinger.Spore.Core.agents.transformers.ICommonBootStrap;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityHealthTransformerBootstrap;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeSet;
import com.Harbinger.Spore.Core.utils.unremovableCollections.SporeSetProxy;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class LivingEntityRetransformationTask implements IStopStatusAccessibleRunnable {
    private static final Class<?>[] EMPTY_CLASSES = new Class<?>[0];
    private static final ISporeSet<IStopStatusAccessibleRunnable> taskSet= SporeSetProxy.newInstance(ConcurrentHashMap.newKeySet());
    public static void submitLivingEntityClasses(Class<?>... classes) {
        submitLivingEntityClasses(Strategy.MIXED, classes);
    }

    public static void submitLivingEntityClassesMixed(Class<?>... classes) {
        submitLivingEntityClasses(classes);
    }

    public static void submitLivingEntityClassesJVMTIOnly(Class<?>... classes) {
        submitLivingEntityClasses(Strategy.JVMTI, classes);
    }

    public static void submitLivingEntityClassesAll(Class<?>... classes) {
        submitLivingEntityClasses(Strategy.ALL, classes);
    }

    public static void submitLivingEntityClassesLoopMixed(Class<?>... classes) {
        submitLivingEntityClasses(Strategy.LOOP_MIXED, classes);
    }

    public static void submitLivingEntityClassesLoopAll(Class<?>... classes) {
        submitLivingEntityClasses(Strategy.LOOP_ALL, classes);
    }

    public static void submitLivingEntityClasses(Strategy strategy, Class<?>... classes) {
        submitTask(new LivingEntityRetransformationTask(strategy, classes));
    }

    public static void submitTask(IStopStatusAccessibleRunnable runnable){
        if(taskSet.actualAdd(runnable)){
            PersistentThreadPool.INSTANCE.submit(runnable);
        }
    }
    
    
    private static final int FORCE_VERIFY_INTERVAL_TICKS = 20;
    private final Class<?>[] livingEntityClasses;
    private final Set<Class<?>> dynamicLivingEntityClasses;
    private final Strategy strategy;
    private int dynamicExecutionCount;

    public LivingEntityRetransformationTask(Strategy strategy,Class<?>... livingEntityClasses) {
        this.livingEntityClasses = livingEntityClasses == null ? EMPTY_CLASSES : livingEntityClasses.clone();
        this.dynamicLivingEntityClasses = null;
        this.strategy = Objects.requireNonNull(strategy);
    }

    LivingEntityRetransformationTask(Strategy strategy, Set<Class<?>> dynamicLivingEntityClasses) {
        this.livingEntityClasses = null;
        this.dynamicLivingEntityClasses = Objects.requireNonNull(dynamicLivingEntityClasses);
        this.strategy = Objects.requireNonNull(strategy);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        LivingEntityRetransformationTask that = (LivingEntityRetransformationTask) o;
        if (dynamicLivingEntityClasses != null || that.dynamicLivingEntityClasses != null) {
            return strategy == that.strategy
                    && dynamicLivingEntityClasses == that.dynamicLivingEntityClasses;
        }
        return Arrays.equals(livingEntityClasses, that.livingEntityClasses) && strategy == that.strategy;
    }

    @Override
    public int hashCode() {
        if (dynamicLivingEntityClasses != null) {
            return 31 * strategy.hashCode() + System.identityHashCode(dynamicLivingEntityClasses);
        }
        return Objects.hash(Arrays.hashCode(livingEntityClasses), strategy);
    }

    @Override
    public void run() {
        try {
            Class<?>[] classes = dynamicLivingEntityClasses == null
                    ? livingEntityClasses
                    : dynamicLivingEntityClasses.toArray(EMPTY_CLASSES);
            if (classes.length != 0) {
                if (dynamicLivingEntityClasses != null) {
                    boolean forceVerify = (++dynamicExecutionCount % FORCE_VERIFY_INTERVAL_TICKS) == 0;
                    if (forceVerify) {
                        SporeLivingEntityHealthTransformerBootstrap.INSTANCE.retransformMaybeHiddenClasses(true, classes);
                    } else {
                        strategy.execute(classes);
                    }
                } else {
                    strategy.execute(classes);
                }
            }
        } catch (Throwable throwable) {
            LogUtil.errorf("LivingEntity retransform task failed. %s",throwable.getMessage());
            LogUtil.printStackTrace(throwable);
        } finally {
            taskSet.actualRemove(this);
        }
    }

    private interface RetransformStrategy {
        void applyClasses(ICommonBootStrap bootstrap, Class<?>[] classes);
    }

    public enum Strategy {
        MIXED(ICommonBootStrap::retransformMaybeHiddenClasses),
        JVMTI(ICommonBootStrap::retransformMaybeHiddenClasses),
        ALL(ICommonBootStrap::retransformMaybeHiddenClasses),
        LOOP_MIXED(MIXED),
        LOOP_JVMTI(JVMTI),
        LOOP_ALL(ALL);

        private final RetransformStrategy round;
        final boolean repeating;

        Strategy(RetransformStrategy action) {
            round = action;
            repeating = false;
        }

        Strategy(Strategy singleRound) {
            round = singleRound.round;
            repeating = true;
        }

        private void execute(Class<?>[] classes) {
            ICommonBootStrap bootstrap = SporeLivingEntityHealthTransformerBootstrap.INSTANCE;
            if (!repeating) {
                applyRound(bootstrap, classes);
                return;
            }
            while (true) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ignored) {
                }
                try {
                    applyRound(bootstrap, classes);
                } catch (Throwable failure) {
                    LogUtil.errorf("LivingEntity retransform failed during %s: %s", this, failure.getMessage());
                }
            }
        }

        void applyRound(ICommonBootStrap bootstrap, Class<?>[] classes) {
            round.applyClasses(bootstrap, classes);
        }

    }
}
