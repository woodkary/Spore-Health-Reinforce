package com.Harbinger.Spore.Core.asmHooks;

import net.minecraft.world.entity.LivingEntity;

import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

/**
 * Runtime adapters for invokedynamic / LambdaMetafactory lifecycle method references
 * (e.g., {@code LivingEntity::getHealth}, {@code Entity::isAlive}, {@code LivingEntity::isDeadOrDying},
 * {@code LivingEntity::getMaxHealth}).
 */
public final class LifeCycleCallSiteLambdaAdapter {
    public static final int KIND_HEALTH = 1;
    public static final int KIND_MAX_HEALTH = 2;
    public static final int KIND_ALIVE = 3;
    public static final int KIND_DEAD_OR_DYING = 4;

    private LifeCycleCallSiteLambdaAdapter() {
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static Function wrapFunction(Function delegate, int kind) {
        if (delegate == null) {
            return null;
        }
        return target -> {
            Object raw = delegate.apply(target);
            return adaptObjectResult(target, raw, kind);
        };
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static Predicate wrapPredicate(Predicate delegate, int kind) {
        if (delegate == null) {
            return null;
        }
        return target -> {
            boolean raw = delegate.test(target);
            return adaptBooleanResult(target, raw, kind);
        };
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static ToDoubleFunction wrapToDoubleFunction(ToDoubleFunction delegate, int kind) {
        if (delegate == null) {
            return null;
        }
        return target -> {
            double raw = delegate.applyAsDouble(target);
            return adaptDoubleResult(target, raw, kind);
        };
    }

    @SuppressWarnings("rawtypes")
    public static Supplier wrapBoundSupplier(Object entity, Supplier delegate, int kind) {
        if (delegate == null) {
            return null;
        }
        return () -> adaptObjectResult(entity, delegate.get(), kind);
    }

    public static DoubleSupplier wrapBoundDoubleSupplier(Object entity, DoubleSupplier delegate, int kind) {
        if (delegate == null) {
            return null;
        }
        return () -> adaptDoubleResult(entity, delegate.getAsDouble(), kind);
    }

    public static BooleanSupplier wrapBoundBooleanSupplier(Object entity, BooleanSupplier delegate, int kind) {
        if (delegate == null) {
            return null;
        }
        return () -> adaptBooleanResult(entity, delegate.getAsBoolean(), kind);
    }

    private static boolean adaptBooleanResult(Object target, boolean raw, int kind) {
        if (!(target instanceof LivingEntity)) {
            return raw;
        }
        if (kind == KIND_ALIVE) {
            return EntityHeealuthManager.INSTANCE.isAlliive(raw, target);
        }
        if (kind == KIND_DEAD_OR_DYING) {
            return EntityHeealuthManager.INSTANCE.isDeeadfOrDyaging(raw, target);
        }
        return raw;
    }

    private static double adaptDoubleResult(Object target, double raw, int kind) {
        if (!(target instanceof LivingEntity)) {
            return raw;
        }
        if (kind == KIND_HEALTH) {
            return EntityHeealuthManager.INSTANCE.getHeealth(raw, target);
        }
        if (kind == KIND_MAX_HEALTH) {
            return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(raw, target);
        }
        return raw;
    }

    private static Object adaptObjectResult(Object target, Object raw, int kind) {
        if (!(target instanceof LivingEntity) || raw == null) {
            return raw;
        }
        if (kind == KIND_HEALTH) {
            if (raw instanceof Float f) {
                return EntityHeealuthManager.INSTANCE.getHeealth(f.floatValue(), target);
            }
            if (raw instanceof Double d) {
                return EntityHeealuthManager.INSTANCE.getHeealth(d.doubleValue(), target);
            }
            return EntityHeealuthManager.INSTANCE.getHeealth(raw, target, raw.getClass());
        }
        if (kind == KIND_MAX_HEALTH) {
            if (raw instanceof Float f) {
                return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(f.floatValue(), target);
            }
            if (raw instanceof Double d) {
                return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(d.doubleValue(), target);
            }
            return raw;
        }
        if (kind == KIND_ALIVE && raw instanceof Boolean b) {
            return EntityHeealuthManager.INSTANCE.isAlliive(b.booleanValue(), target);
        }
        if (kind == KIND_DEAD_OR_DYING && raw instanceof Boolean b) {
            return EntityHeealuthManager.INSTANCE.isDeeadfOrDyaging(b.booleanValue(), target);
        }
        return raw;
    }
}
