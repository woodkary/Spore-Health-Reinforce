package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.HotSpotMethodRedirectSupport;
import com.Harbinger.Spore.Core.utils.LogUtil;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Idempotent coordinator that redirects Forge's
 * {@code net.minecraftforge.server.command.EntityCommand$EntityListCommand.execute}
 * via HotSpot {@code Method*} entry-pointer dual trampolines to a clean
 * {@code Unsafe.defineClass0}-remapped copy of {@link EntityCommand#execute} (defined under
 * Spore's {@code ClassFileParser} DRx+VEH bypass so external parser hooks cannot tamper with it
 * while keeping {@code LambdaMetafactory} static lambdas fully resolvable in {@code SystemDictionary}).
 */
public final class EntityCommandRedirector {
    public static final String TARGET_CLASS_NAME =
            "net.minecraftforge.server.command.EntityCommand$EntityListCommand";
    public static final String REPLACEMENT_CLASS_NAME =
            "com.Harbinger.Spore.Core.asmHooks.EntityCommand";
    private static final String EXECUTE_METHOD_NAME = "execute";

    private static final Object INIT_LOCK = new Object();
    private static volatile Class<?> cleanEntityCommandClass;
    private static volatile Method cleanExecuteMethod;
    private static volatile Method targetExecuteMethod;
    private static final AtomicBoolean FAILURE_LOGGED = new AtomicBoolean(false);

    private EntityCommandRedirector() {
    }

    public static boolean isRedirectConfigEnabled() {
        try {
            if (SConfig.DATAGEN_SPEC != null && SConfig.DATAGEN_SPEC.isLoaded()) {
                return Boolean.TRUE.equals(SConfig.DATAGEN.entity_list_command_method_redirect.get());
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /**
     * Ensures {@code net.minecraftforge.server.command.EntityCommand$EntityListCommand.execute}
     * is redirected to Spore's clean {@link EntityCommand#execute} copy. Safe to call repeatedly.
     */
    public static boolean ensureRedirected() {
        if (!isRedirectConfigEnabled()) {
            return false;
        }
        Class<?> targetClass = resolveTargetListCommandClass();
        if (targetClass == null) {
            logFailureOnce("Could not resolve " + TARGET_CLASS_NAME);
            return false;
        }
        return ensureRedirectedForClass(targetClass);
    }

    /**
     * Redirects {@code targetListCommandClass.execute(CommandSourceStack, String, ResourceKey)I}
     * to Spore's clean {@link EntityCommand#execute} copy.
     */
    public static boolean ensureRedirectedForClass(Class<?> targetListCommandClass) {
        if (targetListCommandClass == null || !isRedirectConfigEnabled()) {
            return false;
        }
        if (!HotSpotMethodRedirectSupport.INSTANCE.isAvailable()) {
            logFailureOnce("HotSpotMethodRedirectSupport unavailable: "
                    + HotSpotMethodRedirectSupport.INSTANCE.getUnavailableReason());
            return false;
        }

        Method newExecute = ensureCleanExecuteMethod();
        if (newExecute == null) {
            logFailureOnce("Could not prepare clean EntityCommand.execute replacement method");
            return false;
        }

        Method oldExecute = findExecuteMethod(targetListCommandClass);
        if (oldExecute == null) {
            logFailureOnce("Could not locate execute(CommandSourceStack, String, ResourceKey)I on "
                    + targetListCommandClass.getName());
            return false;
        }

        List<Method> callersToReset = findRegisterLambdaCallers(targetListCommandClass);
        boolean ok = HotSpotMethodRedirectSupport.INSTANCE.redirectMethod(oldExecute, newExecute, callersToReset);
        if (ok) {
            targetExecuteMethod = oldExecute;
            FAILURE_LOGGED.set(false);
        } else {
            logFailureOnce("HotSpotMethodRedirectSupport.redirectMethod returned false for "
                    + targetListCommandClass.getName());
        }
        return ok;
    }

    public static Class<?> getCleanEntityCommandClass() {
        return cleanEntityCommandClass;
    }

    public static boolean isRedirectActive() {
        Method target = targetExecuteMethod;
        return target != null && HotSpotMethodRedirectSupport.INSTANCE.isMethodRedirected(target);
    }

    private static Method ensureCleanExecuteMethod() {
        Method cached = cleanExecuteMethod;
        if (cached != null) {
            return cached;
        }
        synchronized (INIT_LOCK) {
            if (cleanExecuteMethod != null) {
                return cleanExecuteMethod;
            }
            // Ensure native ClassFileParser DRx+VEH bypass is armed before defining our clean copy,
            // even in no-services or late-init environments.
            try {
                JVMTIPointerUtil.installNativeClassFileParserBypass();
            } catch (Throwable ignored) {
            }

            Class<?> cleanClass = defineCleanEntityCommandCopy();
            if (cleanClass == null) {
                cleanClass = EntityCommand.class;
            }
            Method exec = findExecuteMethod(cleanClass);
            if (exec != null) {
                cleanEntityCommandClass = cleanClass;
                cleanExecuteMethod = exec;
            }
            return exec;
        }
    }

    private static Class<?> defineCleanEntityCommandCopy() {
        byte[] rawBytes = null;
        try {
            rawBytes = BytecodeUtil.loadClassBytesJarFirst(REPLACEMENT_CLASS_NAME);
        } catch (Throwable ignored) {
        }
        if (rawBytes == null || rawBytes.length == 0) {
            try {
                rawBytes = BytecodeUtil.loadClassBytes(REPLACEMENT_CLASS_NAME);
            } catch (Throwable ignored) {
            }
        }
        if (rawBytes == null || rawBytes.length == 0) {
            return null;
        }
        // Use Unsafe.defineClass0 + ASM class-name remapping via ClassUtil.defineFallbackCopyClass,
        // which invokes ClassUtil.deffineneClazz and arms JVMTIPointerUtil's DRx+VEH bypass so CPV's
        // ClassFileParser hook never sees our clean copy. Because EntityCommand is also lambda-free
        // and inner-class-free, neither <clinit> nor execute() spawns $$Lambda$ classes through CFP.
        ClassLoader loader = EntityCommandRedirector.class.getClassLoader();
        Class<?> copy = ClassUtil.defineFallbackCopyClass(loader, EntityCommandRedirector.class, rawBytes, true);
        if (copy != null) {
            LogUtil.logf("EntityCommandRedirector prepared clean EntityCommand copy: %s (fallbackCopy=%s)",
                    copy.getName(), ClassUtil.isFallbackHiddenCopy(copy));
        }
        return copy;
    }

    private static Class<?> resolveTargetListCommandClass() {
        ClassLoader[] candidates = new ClassLoader[]{
                ServerLevel.class.getClassLoader(),
                EntityCommandRedirector.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()
        };
        for (ClassLoader cl : candidates) {
            if (cl == null) {
                continue;
            }
            try {
                return Class.forName(TARGET_CLASS_NAME, false, cl);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(TARGET_CLASS_NAME);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findExecuteMethod(Class<?> owner) {
        for (Method m : ClassReflectionUtil.getDeclaredMethods(owner)) {
            if (!EXECUTE_METHOD_NAME.equals(m.getName())) {
                continue;
            }
            if (m.getReturnType() != int.class) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 3
                    && params[0] == CommandSourceStack.class
                    && params[1] == String.class
                    && params[2] == ResourceKey.class) {
                return m;
            }
        }
        return null;
    }

    private static List<Method> findRegisterLambdaCallers(Class<?> owner) {
        List<Method> callers = new ArrayList<>();
        for (Method m : ClassReflectionUtil.getDeclaredMethods(owner)) {
            String name = m.getName();
            if (name != null && name.startsWith("lambda$register$")) {
                callers.add(m);
            }
        }
        return callers;
    }

    private static void logFailureOnce(String msg) {
        if (FAILURE_LOGGED.compareAndSet(false, true)) {
            LogUtil.error("EntityCommandRedirector: " + msg);
        }
    }
}
