package com.Harbinger.Spore.Core.utils.entityCollection;

import com.Harbinger.Spore.Core.agents.ReferenceBatch;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Unbound handles live for one batch. Never use the current value as the CAS witness. */
final class EntityReferenceAccess {
    private static final VarHandle ELEMENT = MethodHandles.arrayElementVarHandle(Object[].class);
    private final Map<Field, VarHandle> handles = new HashMap<>();
    final IdentityHashMap<Object, Boolean> targets = new IdentityHashMap<>();
    private final IdentityHashMap<Class<?>, Boolean> stableKeys = new IdentityHashMap<>();
    int indexed, instances, statics, arrays, players, collections, finals, special, stale, alreadyNull, failed;
    int sporeInstances, sporeStatics;

    private static boolean internal(Object owner) {
        return owner instanceof Reference<?> || owner instanceof Class<?> || owner instanceof ClassLoader ||
                owner instanceof Thread || owner instanceof ThreadGroup || owner instanceof Module ||
                owner instanceof MethodHandle || owner instanceof VarHandle ||
                owner instanceof CleanJob || owner instanceof IEntityCollectionCleaner ||
                owner instanceof ReferenceBatch || owner instanceof ReferenceBatch.EntityReferences ||
                owner instanceof ReferenceBatch.Candidate || owner instanceof ReferenceBatch.Location;
    }

    private final IdentityHashMap<Class<?>, Boolean> containerTypes = new IdentityHashMap<>();

    private boolean container(Class<?> type) {
        Boolean cached = containerTypes.get(type);
        if (cached != null) return cached;
        boolean result = false;
        for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
            if (Collection.class.isAssignableFrom(c) || Map.class.isAssignableFrom(c) ||
                    Map.Entry.class.isAssignableFrom(c)) {
                result = true;
                break;
            }
        }
        containerTypes.put(type, result);
        return result;
    }

    // getAllEntities returns a HashSet. Vanilla Entity equality and hashing only
    // read a primitive id. Never call either method or infer this for overrides.
    private boolean stableEntityKey(Object owner) throws NoSuchMethodException {
        if (!(owner instanceof Entity)) return false;
        Class<?> type = owner.getClass();
        Boolean stable = stableKeys.get(type);
        if (stable == null) {
            stable = type.getMethod("hashCode").getDeclaringClass() == Entity.class &&
                    type.getMethod("equals", Object.class).getDeclaringClass() == Entity.class;
            stableKeys.put(type, stable);
        }
        return stable;
    }

    private static boolean specialField(Field field) {
        Class<?> type = field.getDeclaringClass();
        return type.getModule() == Object.class.getModule() && type != AtomicReference.class;
    }

    private static boolean isSporeReference(Object owner, Field field) {
        return SporeJudge.isSporeClass(Modifier.isStatic(field.getModifiers())
                ? field.getDeclaringClass() : owner.getClass());
    }

    // Resolve unbound access on the worker. Authorization and the actual CAS
    // are per location on the server, including for owners sharing a Field.
    void prepare(ReferenceBatch.EntityReferences refs) {
        for (int i = 0; i < refs.size(); i++) {
            Field field = refs.field(i);
            if (field == null || Modifier.isFinal(field.getModifiers()) || specialField(field)) continue;
            try {
                Object owner = refs.owner(i);
                if (SporeJudge.isRealPlayer(owner) || isSporeReference(owner, field) || (!Modifier.isStatic(field.getModifiers()) &&
                        (internal(owner) || container(owner.getClass())))) continue;
                if (refs.hashKey(i) && !Modifier.isStatic(field.getModifiers()) && !stableEntityKey(owner)) continue;
                if (handles.containsKey(field)) continue;
                VarHandle handle = ClassUtil.getLookup().unreflectVarHandle(field);
                if (handle.isAccessModeSupported(VarHandle.AccessMode.COMPARE_AND_SET)) handles.put(field, handle);
            } catch (Throwable unavailable) {
                // Leave this field without write capability. The tick accounts for each rejected slot.
            }
        }
    }

    void clear(ReferenceBatch.EntityReferences refs, int i) {
        try {
            Object owner = refs.owner(i);
            Object expected = refs.expected(i);
            if (SporeJudge.isRealPlayer(owner) || SporeJudge.isRealPlayer(expected)) {
                players++;
                return;
            }
            if (!(expected instanceof Entity) || !targets.containsKey(expected) ||
                    owner == null || owner.getClass() != refs.ownerType(i)) {
                failed++;
                return;
            }
            int index = refs.index(i);
            Field field = refs.field(i);
            if (field == null) {
                if (!(owner instanceof Object[] array) || index < 0 || index >= array.length ||
                        !array.getClass().getComponentType().isInstance(expected)) {
                    failed++;
                } else if (ELEMENT.compareAndSet(array, index, expected, null)) arrays++;
                else missed(ELEMENT.getVolatile(array, index));
                return;
            }
            int modifiers = field.getModifiers();
            boolean stat = Modifier.isStatic(modifiers);
            Class<?> declaring = field.getDeclaringClass();
            if (index != -1 || field.getType().isPrimitive() || !field.getType().isInstance(expected) ||
                    (stat ? owner != declaring : !declaring.isInstance(owner))) {
                failed++;
                return;
            }
            // An inherited Field can have a cached handle from an external sibling.
            if (isSporeReference(owner, field)) {
                if (stat) sporeStatics++;
                else sporeInstances++;
                return;
            }
            if (!stat && container(owner.getClass())) {
                collections++;
                return;
            }
            if ((!stat && internal(owner)) || specialField(field)) {
                special++;
                return;
            }
            if (Modifier.isFinal(modifiers)) {
                finals++;
                return;
            }
            if (!stat && refs.hashKey(i) && !stableEntityKey(owner)) {
                indexed++;
                return;
            }
            VarHandle handle = handles.get(field);
            if (handle == null) {
                failed++;
                return;
            }
            if (stat) {
                if (handle.compareAndSet(expected, null)) statics++;
                else missed(handle.getVolatile());
            } else if (handle.compareAndSet(owner, expected, null)) instances++;
            else missed(handle.getVolatile(owner));
        } catch (Throwable inaccessible) {
            failed++;
        }
    }

    // Diagnostic read only. A failed CAS is never retried, even for a different target.
    private void missed(Object current) {
        if (current == null) alreadyNull++;
        else stale++;
    }
}
