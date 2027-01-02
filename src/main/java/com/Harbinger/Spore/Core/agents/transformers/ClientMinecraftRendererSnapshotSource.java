package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Direct read-only snapshot collector for Minecraft.getInstance() -> EntityRenderDispatcher
 * -> renderers (f_114362_) and playerRenderers (f_114363_).
 *
 * Uses reflection / Unsafe field reads rather than bytecode GETFIELD so third-party field
 * redirects on EntityRenderDispatcher.renderers are bypassed, and keeps all client class
 * references reflective so dedicated servers never link client classes.
 */
public final class ClientMinecraftRendererSnapshotSource implements IRendererSnapshotSource {
    private static final String MINECRAFT_CLASS_NAME = "net.minecraft.client.Minecraft";
    private static final String DISPATCHER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderDispatcher";
    private static final String RENDERER_CLASS_NAME = "net.minecraft.client.renderer.entity.EntityRenderer";

    private volatile Class<?> minecraftClass;
    private volatile Class<?> dispatcherClass;
    private volatile Class<?> rendererClass;
    private volatile Field minecraftInstanceField;
    private volatile Method minecraftGetInstanceMethod;
    private volatile Field minecraftDispatcherField;
    private volatile Field dispatcherRenderersField;
    private volatile Field dispatcherPlayerRenderersField;

    @Override
    public Snapshot capture() {
        Class<?> mcClass = resolveMinecraftClass();
        Class<?> dispClass = resolveDispatcherClass();
        Class<?> rendClass = resolveRendererClass();
        if (mcClass == null || dispClass == null || rendClass == null) {
            return Snapshot.EMPTY;
        }
        Object minecraft = readMinecraftInstance(mcClass);
        if (minecraft == null || !mcClass.isInstance(minecraft)) {
            return Snapshot.EMPTY;
        }
        Object dispatcher = readDispatcher(mcClass, dispClass, minecraft);
        if (dispatcher == null || !dispClass.isInstance(dispatcher)) {
            return Snapshot.EMPTY;
        }

        Set<Class<?>> classes = Collections.newSetFromMap(new IdentityHashMap<>());
        addClassChain(dispatcher.getClass(), dispClass, classes);

        boolean populated = false;
        Object renderersObj = readField(dispClass, dispatcher, true);
        if (renderersObj instanceof Map<?, ?> renderersMap) {
            List<Object> values = snapshotMapValues(renderersMap);
            if (!values.isEmpty()) {
                populated = true;
                for (Object renderer : values) {
                    if (renderer != null) {
                        addClassChain(renderer.getClass(), rendClass, classes);
                    }
                }
            }
        }

        Object playerRenderersObj = readField(dispClass, dispatcher, false);
        if (playerRenderersObj instanceof Map<?, ?> playerRenderersMap) {
            List<Object> values = snapshotMapValues(playerRenderersMap);
            if (!values.isEmpty()) {
                populated = true;
                for (Object renderer : values) {
                    if (renderer != null) {
                        addClassChain(renderer.getClass(), rendClass, classes);
                    }
                }
            }
        }

        return new Snapshot(classes, populated);
    }

    private static void addClassChain(Class<?> leaf, Class<?> rootBase, Set<Class<?>> out) {
        for (Class<?> current = leaf; current != null && current != Object.class; current = current.getSuperclass()) {
            if (!rootBase.isAssignableFrom(current)) {
                break;
            }
            // Skip own classes (com/Harbinger/Spore/...) while preserving their external/vanilla superclasses.
            if (!SporeClassFilter.isOwnInternalName(current.getName().replace('.', '/'))) {
                out.add(current);
            }
        }
    }

    private static List<Object> snapshotMapValues(Map<?, ?> map) {
        List<Object> best = List.of();
        for (int attempt = 0; attempt < 2; attempt++) {
            List<Object> snapshot = new ArrayList<>();
            try {
                for (Object value : map.values()) {
                    if (value != null) {
                        snapshot.add(value);
                    }
                }
                return snapshot;
            } catch (Throwable ignored) {
                if (snapshot.size() > best.size()) {
                    best = snapshot;
                }
            }
        }
        return best;
    }

    private Object readMinecraftInstance(Class<?> mcClass) {
        Field instanceField = minecraftInstanceField;
        if (instanceField == null) {
            instanceField = findField(mcClass, "f_90981_", "instance");
            if (instanceField != null && Modifier.isStatic(instanceField.getModifiers())) {
                minecraftInstanceField = instanceField;
            } else {
                instanceField = null;
            }
        }
        if (instanceField != null) {
            try {
                Object value = ClassUtil.getFieldValue(instanceField, (Object) null);
                if (value != null) {
                    return value;
                }
            } catch (Throwable ignored) {
            }
        }
        Method getter = minecraftGetInstanceMethod;
        if (getter == null) {
            getter = findNoArgStaticMethod(mcClass, "m_91087_", "getInstance");
            if (getter != null) {
                minecraftGetInstanceMethod = getter;
            }
        }
        if (getter != null) {
            try {
                return getter.invoke(null);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private Object readDispatcher(Class<?> mcClass, Class<?> dispClass, Object minecraft) {
        Field field = minecraftDispatcherField;
        if (field == null) {
            field = findField(mcClass, "f_90994_", "entityRenderDispatcher");
            if (field == null) {
                field = findFieldByType(mcClass, dispClass);
            }
            if (field != null) {
                minecraftDispatcherField = field;
            }
        }
        if (field == null) {
            return null;
        }
        try {
            return ClassUtil.getFieldValue(field, minecraft);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object readField(Class<?> dispClass, Object dispatcher, boolean primaryRenderers) {
        Field field = primaryRenderers ? dispatcherRenderersField : dispatcherPlayerRenderersField;
        if (field == null) {
            field = primaryRenderers
                    ? findField(dispClass, "f_114362_", "renderers")
                    : findField(dispClass, "f_114363_", "playerRenderers");
            if (field != null) {
                if (primaryRenderers) {
                    dispatcherRenderersField = field;
                } else {
                    dispatcherPlayerRenderersField = field;
                }
            }
        }
        if (field == null) {
            return null;
        }
        try {
            return ClassUtil.getFieldValue(field, dispatcher);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Class<?> resolveMinecraftClass() {
        Class<?> cached = minecraftClass;
        if (cached != null) {
            return cached;
        }
        Class<?> loaded = loadClientClass(MINECRAFT_CLASS_NAME);
        if (loaded != null) {
            minecraftClass = loaded;
        }
        return loaded;
    }

    private Class<?> resolveDispatcherClass() {
        Class<?> cached = dispatcherClass;
        if (cached != null) {
            return cached;
        }
        Class<?> loaded = loadClientClass(DISPATCHER_CLASS_NAME);
        if (loaded != null) {
            dispatcherClass = loaded;
        }
        return loaded;
    }

    private Class<?> resolveRendererClass() {
        Class<?> cached = rendererClass;
        if (cached != null) {
            return cached;
        }
        Class<?> loaded = loadClientClass(RENDERER_CLASS_NAME);
        if (loaded != null) {
            rendererClass = loaded;
        }
        return loaded;
    }

    private Class<?> loadClientClass(String name) {
        try {
            return Class.forName(name, false, getClass().getClassLoader());
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                return ClassReflectionUtil.getDeclaredField(owner, name);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        return null;
    }

    private static Field findFieldByType(Class<?> owner, Class<?> targetType) {
        try {
            for (Field candidate : ClassReflectionUtil.getDeclaredFields(owner)) {
                if (!Modifier.isStatic(candidate.getModifiers()) && targetType.isAssignableFrom(candidate.getType())) {
                    return candidate;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Method findNoArgStaticMethod(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                Method m = owner.getDeclaredMethod(name);
                if (Modifier.isStatic(m.getModifiers())) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        return null;
    }
}
