package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.SelfTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeHiddenCallSiteTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeHiddenDefineHookTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityDeathTimeTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityEffectApplicationTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityHealthTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeDiscoveredLifeCycleMethodTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeEntityRenderDispatcherTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeUnsafePutTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.SporeEntityStorageEntityLookupTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.SporeEntityStorageEntityTickListTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.SporeEntityStoragePersistentManagerTransformer;
import com.Harbinger.Spore.Core.agents.transformers.storage.SporeEntityStorageTransientManagerTransformer;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.WeakHashMap;

public final class HiddenDefineHook implements SelfTransformer {
    private static final MethodType DEFINE_CLASS0_TYPE = MethodType.methodType(
            Class.class,
            ClassLoader.class,
            Class.class,
            String.class,
            byte[].class, int.class, int.class,
            ProtectionDomain.class,
            boolean.class,
            int.class,
            Object.class
    );
    private static volatile MethodHandle hookDefineClass0;
    private static volatile MethodHandle rawDefineClass0;
    private static volatile MethodHandle findLoadedClass;
    private static volatile MethodHandle findBootstrapClassOrNull;
    private static final ThreadLocal<Boolean> TRANSFORMING_CLASS_BYTES = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> LOADING_ORIGINAL_CLASS = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_JAVA_DEFINE0_WRAPPER = new ThreadLocal<>();
    public static final SelfTransformer INSTANCE;
    private static final Class<? extends SelfTransformer> UTIL_CLASS;

    static {
        if (ClassUtil.isHiddenOrFallbackCopy(HiddenDefineHook.class)) {
            UTIL_CLASS = HiddenDefineHook.class;
            INSTANCE = new HiddenDefineHook();
        } else {
            @SuppressWarnings("unchecked")
            Class<? extends SelfTransformer>[] impl = (Class<? extends SelfTransformer>[]) new Class<?>[1];
            INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
                    impl, SelfTransformer.class, HiddenDefineHook.class, new Class<?>[0]);
            UTIL_CLASS = impl[0] != null ? impl[0] : HiddenDefineHook.class;
            if (UTIL_CLASS != HiddenDefineHook.class) {
                ClassReflectionUtil.removeCachedReflectionData(UTIL_CLASS);
            }
            ClassReflectionUtil.removeCachedReflectionData(HiddenDefineHook.class);
        }
    }

    private final SelfTransformer[] transformers = {
            SporeLivingEntityHealthTransformer.newSelfTransformer(),
            SporeLivingEntityDeathTimeTransformer.newSelfTransformer(),
            SporeLivingEntityEffectApplicationTransformer.newSelfTransformer(),
            SporeDiscoveredLifeCycleMethodTransformer.newSelfTransformer(),
            SporeHiddenCallSiteTransformer.newHiddenDefineSelfTransformer(),
            SporeUnsafePutTransformer.newHiddenDefineSelfTransformer(),
            new SporeEntityStoragePersistentManagerTransformer(),
            new SporeEntityStorageTransientManagerTransformer(),
            new SporeEntityStorageEntityLookupTransformer(),
            new SporeEntityStorageEntityTickListTransformer(),
    };
    // Transform dispatcher overrides before hidden definition; do not alter JVM hidden flags for these targets.
    private final SelfTransformer dispatcherTransformer = isClientDistSafe()
            ? SporeEntityRenderDispatcherTransformer.newSelfTransformer() : null;

    private static boolean isClientDistSafe() {
        try {
            return FMLEnvironment.dist == Dist.CLIENT;
        } catch (Throwable ignored) {
            return false;
        }
    }
    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        byte[] res=classfileBuffer;
        boolean modified=false;
        for (SelfTransformer transformer : transformers) {
            byte[] temp=transformer.transformClassByte(loader, className, res);
            if(temp!=null&&temp.length>0) {
                res=temp;
                modified=true;
            }
        }
        if (dispatcherTransformer != null) {
            byte[] transformed = dispatcherTransformer.transformClassByte(loader, className, res);
            if (transformed != null && transformed.length > 0) {
                res = transformed;
                modified = true;
            }
        }
        return modified ? res : null;
    }
    private static boolean jvmtiInstalled;
    private static boolean nativeDefineClass0Installed;
    private static SelfTransformer definitionListener;
    private static final Map<Class<?>, String[]> possibleHiddenToOriginalName =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Class<?>> actualHiddenToOriginal =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, byte[]> observedHiddenClassBytes =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static synchronized void inspectHiddenDefine() {
        IJVNTIPointer jvmti = JVMTIPointerUtil.newInstance();
        if (jvmti == null) {
            return;
        }
        if (!nativeDefineClass0Installed) {
            nativeDefineClass0Installed = jvmti.installDefineClass0Hook(new NativeDefineClass0Bridge());
        }
        if (!jvmtiInstalled) {
            if (definitionListener == null) {
                definitionListener = SporeHiddenDefineHookTransformer.newSelfTransformer();
            }
            jvmti.addTransformer(SporeHiddenDefineHookTransformer.class, definitionListener);
            jvmtiInstalled = jvmti.isTransformerHookInstalled();
        }
    }

    public static boolean isNativeDefineClass0Installed() {
        return nativeDefineClass0Installed;
    }

    public static byte[] getObservedHiddenClassBytes(Class<?> clazz) {
        if (clazz == null) {
            return null;
        }
        byte[] bytes = observedHiddenClassBytes.get(clazz);
        return bytes == null ? null : bytes.clone();
    }

    public static void recordObservedHiddenClassBytes(Class<?> clazz, byte[] bytes) {
        if (clazz == null || bytes == null || bytes.length == 0) {
            return;
        }
        observedHiddenClassBytes.put(clazz, bytes.clone());
    }

    /**
     * Bytecode-level fallback hook for {@code sun.misc.Unsafe.defineClass} / {@code jdk.internal.misc.Unsafe.defineClass}.
     */
    public static byte[] unsafeDefineClassHook(ClassLoader loader, String name, byte[] b, int off, int len) {
        byte[] sliced = sliceClassBytes(b, off, len);
        if (sliced == null || sliced.length == 0) {
            return b;
        }
        String internalName = resolveClassName(null, sliced);
        if (internalName == null && name != null) {
            internalName = name.replace('.', '/');
        }
        if (internalName != null && SporeClassFilter.isOwnInternalName(internalName)) {
            return sliced;
        }
        byte[] transformed = transformClassBytes(loader, internalName, sliced);
        return (transformed != null && transformed.length > 0) ? transformed : sliced;
    }

    static final class NativeDefineClass0Bridge implements IJVNTIPointer.DefineClass0Callback {
        @Override
        public byte[] onBeforeDefine(ClassLoader loader,
                                     Class<?> lookup,
                                     String name,
                                     byte[] bytes,
                                     int off,
                                     int len,
                                     boolean initialize,
                                     int flags) {
            if (Boolean.TRUE.equals(IN_JAVA_DEFINE0_WRAPPER.get())) {
                return null;
            }
            if (lookup != null && SporeClassFilter.isOwnInternalName(lookup.getName().replace('.', '/'))) {
                return null;
            }
            byte[] sliced = sliceClassBytes(bytes, off, len);
            if (sliced == null || sliced.length == 0) {
                return null;
            }
            String className = resolveClassName(lookup, sliced);
            if (className != null && SporeClassFilter.isOwnInternalName(className)) {
                return null;
            }
            if (className != null && !SporeClassFilter.isInspectableHiddenDefineName(className)) {
                return null;
            }
            ClassLoader effectiveLoader = loader != null ? loader : (lookup == null ? null : lookup.getClassLoader());
            return transformClassBytes(effectiveLoader, className, sliced);
        }

        @Override
        public void onAfterDefine(Class<?> definedClass,
                                  String name,
                                  byte[] effectiveBytes,
                                  int off,
                                  int len) {
            if (definedClass == null) {
                return;
            }
            String definedInternal = definedClass.getName().replace('.', '/');
            if (SporeClassFilter.isOwnInternalName(definedInternal)) {
                return;
            }
            byte[] sliced = sliceClassBytes(effectiveBytes, off, len);
            String resolved = sliced != null ? resolveClassName(null, sliced) : null;
            String resolvedBinary = resolved != null ? resolved.replace('/', '.') : name;
            recordHidden(definedClass, resolvedBinary, name);
            if (sliced != null && sliced.length > 0 && (definedClass.isHidden() || !SporeClassFilter.isOwnInternalName(definedInternal))) {
                recordObservedHiddenClassBytes(definedClass, sliced);
            }
        }
    }
    //直接调用lookup.defineHiddenClass(...)的改调用钩子，需要调用者lookup，和参数byte[]
    public static byte[] lookupDefineHiddenClassHook(MethodHandles.Lookup hostLookup,byte[] original){
        if (original == null || original.length == 0) {
            return original;
        }
        Class<?> lookupClass = hostLookup == null ? null : hostLookup.lookupClass();
        String className = resolveClassName(lookupClass, original);
        ClassLoader classLoader = lookupClass == null ? null : lookupClass.getClassLoader();
        byte[] transformed = transformClassBytes(classLoader, className, original);
        return transformed == null || transformed.length == 0 ? original : transformed;
    }
    public static MethodHandles.Lookup recordHiddenLookup(MethodHandles.Lookup hiddenLookup){
        if (hiddenLookup != null) {
            recordHidden(hiddenLookup.lookupClass());
        }
        return hiddenLookup;
    }
    //lookup.findStatic的结果重定向到这里，接收lookup.findStatic的结果
    public static MethodHandle lookupFindDefineClass0StaticHook(MethodHandle original){
        if(!isDefineClass0(original)) {
            return original;
        }
        try {
            return ensureHookDefineClass0();
        }catch (Throwable ignored){}
        return original;
    }
    private static boolean isDefineClass0(MethodHandle handle){
        if (handle == null || !DEFINE_CLASS0_TYPE.equals(handle.type())) {
            return false;
        }
        try {
            MethodHandleInfo info = ClassUtil.getLookup().revealDirect(handle);
            return info != null
                    && info.getDeclaringClass() == ClassLoader.class
                    && "defineClass0".equals(info.getName())
                    && info.getReferenceKind() == MethodHandleInfo.REF_invokeStatic;
        } catch (Throwable ignored) {
            return false;
        }
    }
    //改目标的methodHandle为这个
    public static Class<?> myDefineClass0(ClassLoader loader,
                                 Class<?> lookup,
                                 String name,
                                 byte[] b, int off, int len,
                                 ProtectionDomain pd,
                                 boolean initialize,
                                 int flags,
                                 Object classData) throws Throwable {
        byte[] original = sliceClassBytes(b, off, len);
        byte[] transformed = null;
        String className=null;
        if (original != null && original.length > 0) {
            className = resolveClassName(lookup, original);
            transformed = transformClassBytes(loader, className, original);
        }
        String cn=className!=null?className.replace("/","."):name;
        MethodHandle defineClass0 = ensureRawDefineClass0();
        IN_JAVA_DEFINE0_WRAPPER.set(Boolean.TRUE);
        try {
            if (transformed != null && transformed.length > 0) {
                Class<?> defined = (Class<?>) defineClass0.invoke(loader, lookup, name, transformed, 0, transformed.length, pd, initialize, flags, classData);
                recordObservedHiddenClassBytes(defined, transformed);
                return recordHidden(defined, cn, name);
            }
            Class<?> defined = (Class<?>) defineClass0.invoke(loader, lookup, name, b, off, len, pd, initialize, flags, classData);
            if (original != null && original.length > 0) {
                recordObservedHiddenClassBytes(defined, original);
            }
            return recordHidden(defined, cn, name);
        } finally {
            IN_JAVA_DEFINE0_WRAPPER.remove();
        }
    }
    public static Class<?> recordHidden(Class<?> hidden,String... possibleNames){
        if(hidden==null||!hidden.isHidden()){
            return hidden;
        }
        LinkedHashSet<String> normalizedNames = new LinkedHashSet<>();
        addNormalizedClassName(normalizedNames, hidden.getName());
        if (possibleNames != null) {
            for (String possibleName : possibleNames) {
                addNormalizedClassName(normalizedNames, possibleName);
            }
        }
        if (normalizedNames.isEmpty()) {
            return hidden;
        }
        synchronized (possibleHiddenToOriginalName) {
            String[] oldNames = possibleHiddenToOriginalName.get(hidden);
            if (oldNames != null) {
                normalizedNames.addAll(Arrays.asList(oldNames));
            }
            possibleHiddenToOriginalName.put(hidden, normalizedNames.toArray(String[]::new));
        }
        return hidden;
    }
    public static Class<?> tryGetOriginalClass(Class<?> hidden){
        if(hidden==null||!hidden.isHidden()){
            return hidden;
        }
        Class<?> cached = actualHiddenToOriginal.get(hidden);
        if (cached != null && isCompatibleOriginal(hidden, cached)) {
            return cached;
        }
        if (cached != null) {
            actualHiddenToOriginal.remove(hidden);
        }
        String[] possibleNames;
        synchronized (possibleHiddenToOriginalName) {
            String[] recordedNames = possibleHiddenToOriginalName.get(hidden);
            possibleNames = recordedNames == null ? null : recordedNames.clone();
        }
        if(possibleNames==null){
            String inferredName = normalizeBinaryClassName(hidden.getName());
            possibleNames = inferredName == null ? null : new String[]{inferredName};
        }
        if (possibleNames == null) {
            return hidden;
        }
        for (String possibleName : possibleNames) {
            Class<?> originalClass=findAlreadyLoadedClass(hidden.getClassLoader(), possibleName);
            if (isCompatibleOriginal(hidden, originalClass)) {
                actualHiddenToOriginal.put(hidden,originalClass);
                return originalClass;
            }
        }
        if (Boolean.TRUE.equals(TRANSFORMING_CLASS_BYTES.get())
                || Boolean.TRUE.equals(LOADING_ORIGINAL_CLASS.get())) {
            return hidden;
        }
        LOADING_ORIGINAL_CLASS.set(Boolean.TRUE);
        try {
            for (String possibleName : possibleNames) {
                Class<?> originalClass = tryLoadOriginalClass(hidden.getClassLoader(), possibleName);
                if (isCompatibleOriginal(hidden, originalClass)) {
                    actualHiddenToOriginal.put(hidden, originalClass);
                    return originalClass;
                }
            }
        } finally {
            LOADING_ORIGINAL_CLASS.remove();
        }
        return hidden;
    }

    private static Class<?> tryLoadOriginalClass(ClassLoader loader, String binaryName) {
        if (binaryName == null) {
            return null;
        }
        try {
            return Class.forName(binaryName, false, loader);
        } catch (ClassNotFoundException | LinkageError | SecurityException ignored) {
            // A circular or incomplete definition may become loadable after this call stack unwinds.
            return null;
        }
    }

    private static Class<?> findAlreadyLoadedClass(ClassLoader loader, String binaryName) {
        if (binaryName == null) {
            return null;
        }
        try {
            if (loader == null) {
                MethodHandle handle = findBootstrapClassOrNull;
                if (handle == null) {
                    synchronized (HiddenDefineHook.class) {
                        handle = findBootstrapClassOrNull;
                        if (handle == null) {
                            handle = ClassUtil.getLookup().findStatic(
                                    ClassLoader.class,
                                    "findBootstrapClassOrNull",
                                    MethodType.methodType(Class.class, String.class)
                            );
                            findBootstrapClassOrNull = handle;
                        }
                    }
                }
                return (Class<?>) handle.invoke(binaryName);
            }
            MethodHandle handle = findLoadedClass;
            if (handle == null) {
                synchronized (HiddenDefineHook.class) {
                    handle = findLoadedClass;
                    if (handle == null) {
                        handle = ClassUtil.getLookup().findVirtual(
                                ClassLoader.class,
                                "findLoadedClass",
                                MethodType.methodType(Class.class, String.class)
                        );
                        findLoadedClass = handle;
                    }
                }
            }
            return (Class<?>) handle.invoke(loader, binaryName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void addNormalizedClassName(LinkedHashSet<String> names, String name) {
        String normalized = normalizeBinaryClassName(name);
        if (normalized != null) {
            names.add(normalized);
        }
    }

    private static String normalizeBinaryClassName(String name) {
        if (name == null) {
            return null;
        }
        String normalized = name.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        int hiddenSuffix = normalized.indexOf("/0x");
        if (hiddenSuffix < 0) {
            hiddenSuffix = normalized.indexOf("+0x");
        }
        if (hiddenSuffix >= 0) {
            normalized = normalized.substring(0, hiddenSuffix);
        }
        normalized = normalized.replace('/', '.');
        return normalized.isEmpty() || normalized.indexOf('[') >= 0 || normalized.indexOf(';') >= 0
                ? null
                : normalized;
    }

    private static boolean isCompatibleOriginal(Class<?> hidden, Class<?> candidate) {
        if (candidate == null
                || candidate == hidden
                || candidate.isHidden()
                || candidate.getClassLoader() != hidden.getClassLoader()) {
            return false;
        }
        String hiddenBinaryName = normalizeBinaryClassName(hidden.getName());
        if (hiddenBinaryName == null || !hiddenBinaryName.equals(candidate.getName())) {
            return false;
        }
        if (candidate.getSuperclass() != hidden.getSuperclass()
                || !Arrays.equals(candidate.getInterfaces(), hidden.getInterfaces())) {
            return false;
        }
        try {
            Field[] hiddenFields = ClassReflectionUtil.getDeclaredFields(hidden);
            Field[] candidateFields = ClassReflectionUtil.getDeclaredFields(candidate);
            if (hiddenFields.length != candidateFields.length) {
                return false;
            }
            for (int i = 0; i < hiddenFields.length; i++) {
                Field hiddenField = hiddenFields[i];
                Field candidateField = candidateFields[i];
                if (!hiddenField.getName().equals(candidateField.getName())
                        || hiddenField.getType() != candidateField.getType()
                        || Modifier.isStatic(hiddenField.getModifiers())
                        != Modifier.isStatic(candidateField.getModifiers())) {
                    return false;
                }
            }
            return true;
        } catch (LinkageError | SecurityException ignored) {
            return false;
        }
    }

    private static byte[] transformClassBytes(ClassLoader loader, String className, byte[] original) {
        if (original == null || original.length == 0 || Boolean.TRUE.equals(TRANSFORMING_CLASS_BYTES.get())) {
            return null;
        }
        TRANSFORMING_CLASS_BYTES.set(Boolean.TRUE);
        try {
            return INSTANCE.transformClassByte(loader, className, original);
        } finally {
            TRANSFORMING_CLASS_BYTES.remove();
        }
    }

    private static MethodHandle ensureHookDefineClass0() throws NoSuchMethodException, IllegalAccessException {
        MethodHandle handle = hookDefineClass0;
        if (handle != null) {
            return handle;
        }
        synchronized (HiddenDefineHook.class) {
            handle = hookDefineClass0;
            if (handle == null) {
                handle = ClassUtil.getLookup().findStatic(
                        HiddenDefineHook.class,
                        "myDefineClass0",
                        DEFINE_CLASS0_TYPE
                );
                hookDefineClass0 = handle;
            }
            return handle;
        }
    }

    private static MethodHandle ensureRawDefineClass0() throws NoSuchMethodException, IllegalAccessException {
        MethodHandle handle = rawDefineClass0;
        if (handle != null) {
            return handle;
        }
        synchronized (HiddenDefineHook.class) {
            handle = rawDefineClass0;
            if (handle == null) {
                handle = ClassUtil.getLookup().findStatic(
                        ClassLoader.class,
                        "defineClass0",
                        DEFINE_CLASS0_TYPE
                );
                rawDefineClass0 = handle;
            }
            return handle;
        }
    }

    private static byte[] sliceClassBytes(byte[] bytes, int off, int len) {
        if (bytes == null || len <= 0 || off < 0 || off > bytes.length || off + len > bytes.length) {
            return null;
        }
        if (off == 0 && len == bytes.length) {
            return bytes;
        }
        return Arrays.copyOfRange(bytes, off, off + len);
    }

    private static String resolveClassName(Class<?> lookupClass, byte[] bytes) {
        try {
            ClassReader reader = new ClassReader(bytes);
            String className = reader.getClassName();
            if (className != null && !className.isBlank()) {
                return className;
            }
        } catch (Throwable ignored) {
        }
        if (lookupClass == null) {
            return null;
        }
        return lookupClass.getName().replace('.', '/');
    }
}
