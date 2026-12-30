package com.Harbinger.Spore.Core.agents.transformers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Thread-local callback confirmation channel shared between
 * {@link SporeLivingEntityHealthTransformerBootstrap} and {@link SporeLivingEntityHealthTransformer}
 * (including across hidden-class instances).
 *
 * <p>Distinguishes genuine JVMTI {@code ClassFileLoadHook} execution from silent no-op returns
 * (e.g., when an external native library clears {@code JvmtiExport::_should_post_class_file_load_hook}).
 */
public final class RetransformCallbackObserver {
    private static final ThreadLocal<Observation> ACTIVE = new ThreadLocal<>();

    private RetransformCallbackObserver() {
    }

    public static final class Observation {
        private final Observation previous;
        private final Set<Class<?>> expected = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<String, List<Class<?>>> expectedByInternalName = new HashMap<>();
        private final Set<Class<?>> confirmed = Collections.newSetFromMap(new IdentityHashMap<>());
        private int totalCallbacks;

        private Observation(Observation previous, Collection<Class<?>> targets) {
            this.previous = previous;
            if (targets != null) {
                for (Class<?> target : targets) {
                    if (target == null) {
                        continue;
                    }
                    expected.add(target);
                    String internal = target.getName().replace('.', '/');
                    indexName(internal, target);
                    String normalizedHidden = internal.replace("+0x", "/0x");
                    if (!normalizedHidden.equals(internal)) {
                        indexName(normalizedHidden, target);
                    }
                    int hiddenIdx = normalizedHidden.indexOf("/0x");
                    if (hiddenIdx > 0) {
                        indexName(normalizedHidden.substring(0, hiddenIdx), target);
                    }
                }
            }
        }

        private void indexName(String key, Class<?> target) {
            expectedByInternalName.computeIfAbsent(key, ignored -> new ArrayList<>(2)).add(target);
        }

        public boolean wasConfirmed(Class<?> clazz) {
            return clazz != null && confirmed.contains(clazz);
        }

        public int totalCallbacks() {
            return totalCallbacks;
        }

        void record(ClassLoader loader, String internalName) {
            totalCallbacks++;
            if (internalName == null || internalName.isEmpty()) {
                return;
            }
            String normalized = internalName.replace('.', '/');
            if (matchName(loader, normalized)) {
                return;
            }
            String normalizedHidden = normalized.replace("+0x", "/0x");
            if (!normalizedHidden.equals(normalized) && matchName(loader, normalizedHidden)) {
                return;
            }
            int hiddenIdx = normalizedHidden.indexOf("/0x");
            if (hiddenIdx > 0) {
                matchName(loader, normalizedHidden.substring(0, hiddenIdx));
            }
        }

        private boolean matchName(ClassLoader loader, String key) {
            List<Class<?>> candidates = expectedByInternalName.get(key);
            if (candidates == null || candidates.isEmpty()) {
                return false;
            }
            boolean matchedExactLoader = false;
            for (Class<?> candidate : candidates) {
                if (candidate.getClassLoader() == loader) {
                    confirmed.add(candidate);
                    matchedExactLoader = true;
                }
            }
            if (!matchedExactLoader && candidates.size() == 1) {
                confirmed.add(candidates.get(0));
                return true;
            }
            return matchedExactLoader;
        }

        void recordExact(Class<?> target) {
            totalCallbacks++;
            if (target != null && expected.contains(target)) {
                confirmed.add(target);
            }
        }
    }

    public static Observation begin(Collection<Class<?>> targets) {
        Observation previous = ACTIVE.get();
        Observation current = new Observation(previous, targets);
        ACTIVE.set(current);
        return current;
    }

    public static void end(Observation observation) {
        if (observation == null) {
            return;
        }
        if (observation.previous == null) {
            ACTIVE.remove();
        } else {
            ACTIVE.set(observation.previous);
        }
    }

    public static boolean isObserving() {
        return ACTIVE.get() != null;
    }

    public static void recordCallback(ClassLoader loader, String internalName, boolean modified) {
        Observation current = ACTIVE.get();
        if (current != null) {
            current.record(loader, internalName);
        }
    }

    public static void recordConfirmedClass(Class<?> target) {
        Observation current = ACTIVE.get();
        if (current != null) {
            current.recordExact(target);
        }
    }
}
