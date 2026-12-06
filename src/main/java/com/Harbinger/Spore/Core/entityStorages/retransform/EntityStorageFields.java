package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;

import java.lang.reflect.Field;

/** Targeted Mojmap/SRG field access, also usable for hidden runtime classes. */
public final class EntityStorageFields {
    public Object read(Class<?> owner, Object receiver, String... names) {
        Field field = find(owner, names);
        if (field == null) throw new IllegalStateException("Missing storage field in " + owner.getName());
        return ClassUtil.getFieldValue(field, receiver);
    }

    public void write(Class<?> owner, Object receiver, Object value, String... names) {
        Field field = find(owner, names);
        if (field == null) throw new IllegalStateException("Missing storage field in " + owner.getName());
        if (ClassUtil.getFieldValue(field, receiver) == value) return;
        ClassUtil.setFieldValue(field, receiver, value);
        if (ClassUtil.getFieldValue(field, receiver) != value) {
            throw new IllegalStateException("Storage field write did not take effect: " + field);
        }
    }

    public Field find(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                return ClassReflectionUtil.getDeclaredField(owner, name);
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }
}
