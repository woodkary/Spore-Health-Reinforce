package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.utils.transformation.plugins.LifeCycleCallSiteHookResolver;
import net.minecraft.world.entity.LivingEntity;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;
import java.util.Objects;

public final class HealthTargetInvocationHandler implements InvocationHandler, IHealthInvocationHandler {
    private static final Class<? extends InvocationHandler> handlerClass = (Class<? extends InvocationHandler>) BytecodeUtil.resolveHiddenClassOrSelf(
            HealthTargetInvocationHandler.class,
            Object.class,
            Object.class
    );
    private static MethodHandle constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            handlerClass,
            HealthTargetInvocationHandler.class,
            Object.class,
            Object.class
    );

    public static InvocationHandler newInstance(Object target, Object entity) {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor,
                handlerClass,
                HealthTargetInvocationHandler.class,
                Object.class,
                Object.class
        );
        if (constructor != null) {
            try {
                return (InvocationHandler) constructor.invoke(target, entity);
            } catch (Throwable e) {
                LogUtil.errorf("failed to create health target handler: %s", e.getMessage());
            }
        }
        return new HealthTargetInvocationHandler(target, entity);
    }

    private final Object target;
    private final Object entity;

    HealthTargetInvocationHandler(Object target, Object entity) {
        this.target = target;
        this.entity = entity;
    }

    @Override
    public Object unwrapHealthTarget() {
        return target;
    }

    @Override
    public Object boundHealthEntity() {
        return entity;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            String objectMethod = method.getName();
            if ("equals".equals(objectMethod) && args != null && args.length == 1) {
                Object other = args[0];
                if (other == proxy) {
                    return Boolean.TRUE;
                }
                Object unwrappedOther = HeasdalthUtil.INSTANCE.unwrapHealthProxy(other);
                return Objects.equals(target, unwrappedOther);
            }
            if ("hashCode".equals(objectMethod) && (args == null || args.length == 0)) {
                return target.hashCode();
            }
            if ("toString".equals(objectMethod) && (args == null || args.length == 0)) {
                return target.toString();
            }
        }

        Object res = invokeTarget(method, args);
        if (res == null) {
            return null;
        }
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class || returnType == boolean.class || returnType == Boolean.class) {
            return res;
        }
        String methodName = method.getName();
        if (LifeCycleCallSiteHookResolver.nameLooksLikeMaxHealth(methodName)) {
            if (entity instanceof LivingEntity living) {
                if (res instanceof Float fMax) {
                    return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(living, fMax);
                }
                if (res instanceof Double dMax) {
                    return EntityHeealuthManager.INSTANCE.getMaaxxHeaaltsh(living, dMax);
                }
            }
            return res;
        }
        if (!shouldWrapMethodResult(method)) {
            return res;
        }
        if (res instanceof Float fHealth) {
            return EntityHeealuthManager.INSTANCE.getHeealth(fHealth, entity);
        }
        if (res instanceof Double dHealth) {
            return EntityHeealuthManager.INSTANCE.getHeealth(dHealth, entity);
        }
        return EntityHeealuthManager.INSTANCE.getHeealth(res, entity, returnType);
    }

    private Object invokeTarget(Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (IllegalAccessException accessDenied) {
            try {
                method.setAccessible(true);
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    private boolean shouldWrapMethodResult(Method method) {
        Class<?> declaring = method.getDeclaringClass();
        if (isSingleAbstractMethodInterface(declaring)) {
            return true;
        }
        String name = method.getName();
        if (LifeCycleCallSiteHookResolver.nameLooksLikeHealth(name)) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("hp")
                || "get".equals(lower)
                || lower.startsWith("getas")
                || "value".equals(lower)
                || "getvalue".equals(lower)
                || "apply".equals(lower)
                || "call".equals(lower)
                || "invoke".equals(lower)
                || "read".equals(lower)
                || "current".equals(lower)
                || "amount".equals(lower);
    }

    private boolean isSingleAbstractMethodInterface(Class<?> iface) {
        if (iface == null || !iface.isInterface()) {
            return false;
        }
        int abstractCount = 0;
        for (Method candidate : iface.getMethods()) {
            int mod = candidate.getModifiers();
            if (!Modifier.isAbstract(mod) || Modifier.isStatic(mod)) {
                continue;
            }
            if (isObjectPublicMethod(candidate)) {
                continue;
            }
            abstractCount++;
            if (abstractCount > 1) {
                return false;
            }
        }
        return abstractCount == 1;
    }

    private boolean isObjectPublicMethod(Method method) {
        String name = method.getName();
        int params = method.getParameterCount();
        if ("toString".equals(name) && params == 0) {
            return true;
        }
        if ("hashCode".equals(name) && params == 0) {
            return true;
        }
        return "equals".equals(name) && params == 1 && method.getParameterTypes()[0] == Object.class;
    }
}
