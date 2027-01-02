package com.Harbinger.Spore.Core.utils;

import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.TypePath;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureWriter;
import sun.misc.Unsafe;
import sun.reflect.ReflectionFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class ClassUtil {
    public static final String FALLBACK_HIDDEN_SUFFIX_MARKER = "$SporeHidden_0x";

    private static volatile MethodHandle DEFINE_CLASS_MH;
    private static volatile MethodHandle ENSURE_CLASS_INITIALIZED_MH;
    private static final AtomicLong FALLBACK_COPY_SEQ = new AtomicLong(0L);
    private static final String FALLBACK_LOADER_SALT = computeFallbackLoaderSalt();
    private static final Object FALLBACK_DEFINE_LOCK = new Object();
    private static final ClassLoader BOOTSTRAP_LOADER_SENTINEL = new ClassLoader(null) {};
    private static final Map<ClassLoader, ConcurrentHashMap<FallbackDefineKey, WeakReference<Class<?>>>> FALLBACK_DEFINE_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<Class<?>> FALLBACK_HIDDEN_CLASSES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final ClassValue<Boolean> FALLBACK_HIDDEN_CLASS_VALUE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (FALLBACK_HIDDEN_CLASSES.contains(type)) {
                return Boolean.TRUE;
            }
            String name = type.getName();
            return name != null && name.contains(FALLBACK_HIDDEN_SUFFIX_MARKER);
        }
    };
    private static volatile Unsafe uns=null;
    private static volatile Object internalUns=null;
    private static volatile ReflectionFactory factory=null;
    private static volatile MethodHandles.Lookup lookup=null;
    private static MethodHandle staticFieldBaseInternal;
    private static MethodHandle staticFieldOffsetInternal;
    private static MethodHandle objectFieldOffsetInternal;
    private static MethodHandle getIntInternal;
    private static MethodHandle getBooleanInternal;
    private static MethodHandle getLongInternal;
    private static MethodHandle getFloatInternal;
    private static MethodHandle getDoubleInternal;
    private static MethodHandle getShortInternal;
    private static MethodHandle getByteInternal;
    private static MethodHandle getCharInternal;
    private static MethodHandle getObjectInternal;
    private static MethodHandle putIntInternal;
    private static MethodHandle putBooleanInternal;
    private static MethodHandle putLongInternal;
    private static MethodHandle putFloatInternal;
    private static MethodHandle putDoubleInternal;
    private static MethodHandle putShortInternal;
    private static MethodHandle putByteInternal;
    private static MethodHandle putCharInternal;
    private static MethodHandle putObjectInternal;
    private static final ClassValue<Map<String, Field>> FIELD_CACHE = new ClassValue<>() {
        @Override
        protected Map<String, Field> computeValue(Class<?> type) {
            return scanClassFields(type);
        }
    };
    private ClassUtil() {
    }
    public static synchronized MethodHandles.Lookup getLookup() {
        if(lookup!=null) {
            return lookup;
        }
        try {
            lookup = _new(MethodHandles.Lookup.class,
                    MethodHandles.Lookup.class.getDeclaredConstructor(Class.class, Class.class, int.class),
                    Object.class, null, -1);
            if(lookup!=null){
                return lookup;
            }
        }catch (NoSuchMethodException e){
            LogUtil.log("failed to instantiate IMPL_LOOKUP,fallback to getFieldValue");
        }
        // fallback 1: use sun.misc.Unsafe directly (no getFieldValue to avoid init cycle)
        try {
            Unsafe unsafe = getUnsafe();
            if (unsafe != null) {
                Field f = ClassReflectionUtil.getDeclaredField(MethodHandles.Lookup.class, "IMPL_LOOKUP");
                Object base = unsafe.staticFieldBase(f);
                long off = unsafe.staticFieldOffset(f);
                Object v = unsafe.getObject(base, off);
                if (v instanceof MethodHandles.Lookup lk) {
                    lookup=lk;
                    return lookup;
                }
            }
        } catch (Throwable t) {
            LogUtil.logf("failed to read IMPL_LOOKUP via Unsafe: %s", t.getMessage());
        }
        // fallback 2: reflective access
        try {
            Field f = ClassReflectionUtil.getDeclaredField(MethodHandles.Lookup.class, "IMPL_LOOKUP");
            f.setAccessible(true);
            Object v = f.get(null);
            if (v instanceof MethodHandles.Lookup lk) {
                lookup=lk;
                return lookup;
            }
        } catch (Throwable t) {
            LogUtil.logf("failed to read IMPL_LOOKUP reflectively: %s", t.getMessage());
        }

        // fallback 3: never return null
        lookup=MethodHandles.lookup();
        return lookup;
    }
    public static synchronized Unsafe getUnsafe() {
        if(uns!=null) {
            return uns;
        }
        try{
            Constructor<Unsafe> unsafeConstructor = Unsafe.class.getDeclaredConstructor();
            unsafeConstructor.setAccessible(true);
            uns=unsafeConstructor.newInstance();
            if(uns!=null) {
                return uns;
            }
        }catch(Throwable e){
            LogUtil.errorf("Failed to new Unsafe instance: %s", e.getMessage());
        }

        try {
            Field theUnsafe = ClassReflectionUtil.getDeclaredField(Unsafe.class, "theUnsafe");
            theUnsafe.setAccessible(true);
            uns = (Unsafe) theUnsafe.get(null);
            if(uns!=null) {
                return uns;
            }
        } catch (Throwable var1) {
            LogUtil.errorf("Failed to get Unsafe.theUnsafe: %s", var1.getMessage());
        }

        try {
            uns = Unsafe.getUnsafe();
            if(uns!=null) {
                return uns;
            }
        } catch (Throwable var1) {
            LogUtil.errorf("Failed to invoke Unsafe.getUnsafe: %s", var1.getMessage());
        }
        return uns;
    }
    static Object getInternalUnsafe() {
        if(internalUns!=null) {
            return internalUns;
        }
        try {
            MethodHandles.Lookup lk = getLookup();
            Class<?> c = lk.findClass("jdk.internal.misc.Unsafe");
            // 1) private ctor
            try {
                MethodHandle ctor = lk.findConstructor(c, MethodType.methodType(void.class));
                internalUns=ctor.invoke();
                if(internalUns!=null) {
                    return internalUns;
                }
            } catch (Throwable t) {
                LogUtil.errorf("Failed to new internal unsafe instance: %s", t.getMessage());
            }

            // 2) sun.misc.Unsafe 读 theUnsafe（不 setAccessible）
            try {
                Field f = ClassReflectionUtil.getDeclaredField(c, "theUnsafe");
                Unsafe unsafe = getUnsafe();
                if (unsafe != null) {
                    Object base = unsafe.staticFieldBase(f);
                    long off = unsafe.staticFieldOffset(f);
                    internalUns=unsafe.getObject(base, off);
                    if (internalUns!=null) {
                        return internalUns;
                    }
                }
            }catch (Throwable t) {
                LogUtil.errorf("Failed to get internal theUnsafe: %s", t.getMessage());
            }

            // 1) getUnsafe()
            try {
                internalUns=lk.findStatic(c, "getUnsafe", MethodType.methodType(c)).invoke();
                if(internalUns!=null) {
                    return internalUns;
                }
            } catch (Throwable t) {
                LogUtil.errorf("Failed to invoke getUnsafe: %s", t.getMessage());
            }
        } catch (Throwable t) {
            LogUtil.errorf("Failed to get internal unsafe: %s", t.getMessage());
        }
        return internalUns;
    }
    public static synchronized ReflectionFactory getReflectionFactory(){
        if(factory!=null){
            return factory;
        }
        try {
            Field soleInstanceField = ClassReflectionUtil.getDeclaredField(ReflectionFactory.class, "soleInstance");
            Unsafe unsafe = getUnsafe();
            if (unsafe != null) {
                Object target = unsafe.staticFieldBase(soleInstanceField);
                long offset = unsafe.staticFieldOffset(soleInstanceField);
                Object soleInstance = unsafe.getObject(target, offset);
                if (soleInstance instanceof ReflectionFactory rf) {
                    factory= rf;
                    return factory;
                }
            }
        }catch (Exception e){
            LogUtil.error("failed to get ReflectionFactory field");
        }
        factory=ReflectionFactory.getReflectionFactory();
        return factory;
    }
    public static <T> T _new(Class<T> clazz, Constructor<T> constructor, Object... args) {

        try{
            Constructor<?> ctr= getReflectionFactory().newConstructorForSerialization(clazz,constructor);
            return (T) ctr.newInstance(args);
        } catch (InvocationTargetException | InstantiationException | IllegalAccessException e) {
            LogUtil.logf("failed to instantiate class %s", clazz.getName());
        }
        return null;
    }
    public static Class<?> deffineneClazz(ClassLoader loader, String name, byte[] data){
        return deffineneClazz(loader, name, data, null);
    }
    public static Class<?> deffineneHiddenClazz(Class<?> hostClass, byte[] data) {
        return deffineneHiddenClazz(hostClass, data, true);
    }
    public static Class<?> deffineneHiddenClazz(Class<?> hostClass, byte[] data, boolean initialize) {
        return deffineneHiddenClazz(hostClass.getClassLoader(),hostClass,data,initialize);
    }
    public static Class<?> deffineneHiddenClazz(ClassLoader loader,Class<?> hostClass, byte[] data, boolean initialize) {
        if (hostClass == null || data == null || data.length == 0) {
            return null;
        }
        String internalName = readInternalClassNameQuietly(data);
        if (LookupDefineClassGuard.shouldFallbackToDefineClass0(internalName)) {
            ClassLoader hostLoader = hostClass.getClassLoader();
            boolean samePkg = isSamePackage(internalName, hostClass);
            ClassLoader primaryLoader = (samePkg && (hostLoader != null || (internalName != null && internalName.startsWith("java/"))))
                    ? hostLoader
                    : loader;
            ClassLoader secondaryLoader = (primaryLoader == loader) ? hostLoader : loader;
            Class<?> fallback = defineFallbackCopyClass(primaryLoader, hostClass, internalName, data, initialize);
            if (fallback != null) {
                return fallback;
            }
            if (secondaryLoader != primaryLoader) {
                fallback = defineFallbackCopyClass(secondaryLoader, hostClass, internalName, data, initialize);
                if (fallback != null) {
                    return fallback;
                }
            }
            LogUtil.errorf("Fallback defineClass0 copy definition failed for %s; refusing to invoke suspicious JVM_LookupDefineClass.",
                    internalName != null ? internalName : hostClass.getName());
            return null;
        }
        MethodHandles.Lookup.ClassOption nestmate = MethodHandles.Lookup.ClassOption.NESTMATE;
        if (!hostClass.isHidden()) {
            try{
                Class<?> res=HiddenClassDefiner.defaneClazz0(loader,hostClass,data,initialize,nestmate);
                if(res!=null&&res.isHidden()){
                    return res;
                }
            }catch (Throwable t){
                LogUtil.errorf("failed to invoke defineClazz0 for %s,%s" , hostClass,t);
            }
            try{
                Class<?> res=HiddenClassDefiner.defaneClazz0(hostClass,data,initialize,nestmate);
                if(res!=null&&res.isHidden()){
                    return res;
                }
            }catch (Throwable t){
                LogUtil.errorf("failed to invoke defineClazz0 for %s,%s" , hostClass,t);
            }
        }
        try {
            MethodHandles.Lookup rootLookup = getLookup();
            MethodHandles.Lookup hostLookup = null;

            // 优先：直接构造 hostClass 的 TRUSTED lookup，尽量绕开 SecurityManager defineClass 权限检查路径
            try {
                hostLookup = _new(
                        MethodHandles.Lookup.class,
                        MethodHandles.Lookup.class.getDeclaredConstructor(Class.class, Class.class, int.class),
                        hostClass,
                        null,
                        -1
                );
            } catch (Throwable t) {
                LogUtil.logf("failed to instantiate trusted host class %s", hostClass.getName());
            }

            if (hostLookup == null) {
                try {
                    hostLookup = MethodHandles.privateLookupIn(hostClass, rootLookup);
                } catch (Throwable t) {
                    LogUtil.logf("failed to instantiate privateLookup host class %s", hostClass.getName());
                    hostLookup = rootLookup.in(hostClass);
                }
            }
            MethodHandles.Lookup hiddenLookup = HiddenClassDefiner.defaneHeddenClazz(
                    hostLookup,
                    data,
                    initialize,
                    nestmate
            );
            return hiddenLookup.lookupClass();
        } catch (Throwable t) {
            LogUtil.errorf("Failed to define hidden class for host %s: %s", hostClass.getName(), t.getMessage());
            LogUtil.printStackTrace(t);
            return null;
        }
    }
    public static Class<?> deffineneClazz(ClassLoader loader, String name, byte[] data, ProtectionDomain domain) {
        if (data == null || data.length == 0) {
            LogUtil.errorf("Class byte data is empty");
            return null;
        }

        try {
            // 懒加载并缓存 defineClass 的 MethodHandle
            if (DEFINE_CLASS_MH == null) {
                synchronized (ClassUtil.class) {
                    if (DEFINE_CLASS_MH == null) {
                        // 1. 获取 jdk.internal.misc.Unsafe 的 Class 对象
                        Class<?> unsafeClazz = getLookup().findClass("jdk.internal.misc.Unsafe");
                        // 2. 定义 defineClass 的方法签名（和 Unsafe 的方法完全匹配）
                        MethodType mt = MethodType.methodType(
                                Class.class,          // 返回值：Class<?>
                                String.class,         // 参数1：类名
                                byte[].class,         // 参数2：字节码数组
                                int.class,            // 参数3：起始偏移
                                int.class,            // 参数4：长度
                                ClassLoader.class,    // 参数5：类加载器
                                ProtectionDomain.class// 参数6：保护域
                        );
                        // 3. 通过 IMPL_LOOKUP 获取 Unsafe.defineClass 的方法句柄（突破访问限制）
                        DEFINE_CLASS_MH = getLookup().findVirtual(
                                unsafeClazz,          // 目标类：jdk.internal.misc.Unsafe
                                "defineClass0",        // 方法名
                                mt                    // 方法签名
                        );
                    }
                }
            }

            // 4. 调用 MethodHandle 执行 deffineneClazz（替代反射 invoke）
            // 入参顺序：Unsafe实例, 类名, 字节码数组, 偏移0, 数组长度, 类加载器, 保护域null
            Object internalUnsafe = getInternalUnsafe();
            if (internalUnsafe == null) {
                throw new IllegalStateException("internalUNSAFE is null");
            }

            int cfpToken = JVMTIPointerUtil.enterClassFileParserBypassIfLoaded(data);
            try {
                return (Class<?>) DEFINE_CLASS_MH.invoke(
                        internalUnsafe,
                        name,
                        data,
                        0,
                        data.length,
                        loader,
                        domain
                );
            } finally {
                JVMTIPointerUtil.leaveClassFileParserBypassIfLoaded(cfpToken);
            }
        } catch (Throwable var5) {
            LogUtil.errorf("Failed to define class: %s, error: %s", name, var5.getMessage());
        }
        return null;
    }

    /**
     * Returns {@code true} if {@code clazz} was defined via {@link #deffineneHiddenClazz}'s
     * {@code Unsafe.defineClass0} fallback copy channel.
     */
    public static boolean isFallbackHiddenCopy(Class<?> clazz) {
        if (clazz == null) {
            return false;
        }
        return Boolean.TRUE.equals(FALLBACK_HIDDEN_CLASS_VALUE.get(clazz));
    }

    /**
     * Returns {@code true} if {@code clazz} is either a genuine JVM hidden class or a
     * Spore fallback copy defined via {@code Unsafe.defineClass0} when {@code JVM_LookupDefineClass}
     * was compromised/unprotected.
     *
     * <p>Use this for Spore's own self-isolation checks and assertions; keep raw
     * {@link Class#isHidden()} for HotSpot VM {@code JVM_ACC_HIDDEN} mechanics and
     * third-party hidden class inspection.
     */
    public static boolean isHiddenOrFallbackCopy(Class<?> clazz) {
        return clazz != null && (clazz.isHidden() || isFallbackHiddenCopy(clazz));
    }

    private static void markFallbackHiddenCopy(Class<?> defined) {
        if (defined == null) {
            return;
        }
        FALLBACK_HIDDEN_CLASSES.add(defined);
        FALLBACK_HIDDEN_CLASS_VALUE.remove(defined);
    }

    private static boolean isSamePackage(String internalName, Class<?> hostClass) {
        if (internalName == null || hostClass == null) {
            return false;
        }
        String hostInternal = hostClass.getName().replace('.', '/');
        int idxA = internalName.lastIndexOf('/');
        int idxB = hostInternal.lastIndexOf('/');
        if (idxA != idxB) {
            return false;
        }
        return idxA < 0 || internalName.regionMatches(0, hostInternal, 0, idxA);
    }

    private static String readInternalClassNameQuietly(byte[] data) {
        try {
            return new ClassReader(data).getClassName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Defines a same-package, same-module renamed copy of {@code data} using
     * {@code jdk.internal.misc.Unsafe.defineClass0} via {@link #deffineneClazz},
     * completely bypassing {@code JVM_LookupDefineClass} and {@code JVM_DefineClassWithSource}.
     */
    public static Class<?> defineFallbackCopyClass(ClassLoader loader,
                                                   Class<?> hostClass,
                                                   byte[] data,
                                                   boolean initialize) {
        if (data == null || data.length == 0) {
            return null;
        }
        return defineFallbackCopyClass(loader, hostClass, readInternalClassNameQuietly(data), data, initialize);
    }

    private static Class<?> defineFallbackCopyClass(ClassLoader loader,
                                                    Class<?> hostClass,
                                                    String origInternalName,
                                                    byte[] data,
                                                    boolean initialize) {
        if (origInternalName == null || origInternalName.isEmpty() || data == null || data.length == 0) {
            return null;
        }
        ClassLoader cacheLoaderKey = loader != null ? loader : BOOTSTRAP_LOADER_SENTINEL;
        ConcurrentHashMap<FallbackDefineKey, WeakReference<Class<?>>> loaderCache;
        synchronized (FALLBACK_DEFINE_CACHE) {
            loaderCache = FALLBACK_DEFINE_CACHE.computeIfAbsent(cacheLoaderKey, k -> new ConcurrentHashMap<>());
        }
        FallbackDefineKey key = FallbackDefineKey.of(origInternalName, data);
        Class<?> cached = getCachedFallbackClass(loaderCache, key);
        if (cached != null) {
            if (initialize) {
                ensureClassInitialized(cached);
            }
            return cached;
        }

        Class<?> defined;
        synchronized (FALLBACK_DEFINE_LOCK) {
            cached = getCachedFallbackClass(loaderCache, key);
            if (cached != null) {
                defined = cached;
            } else {
                String baseInternal = stripFallbackSuffix(origInternalName);
                String newInternal = baseInternal
                        + FALLBACK_HIDDEN_SUFFIX_MARKER
                        + FALLBACK_LOADER_SALT + "_"
                        + Long.toHexString(FALLBACK_COPY_SEQ.incrementAndGet());
                byte[] remapped;
                try {
                    remapped = FallbackBytecodeRemapper.remap(data, origInternalName, newInternal);
                } catch (Throwable t) {
                    LogUtil.errorf("Failed to remap bytecode for fallback copy %s -> %s: %s",
                            origInternalName, newInternal, t.getMessage());
                    LogUtil.printStackTrace(t);
                    return null;
                }
                ProtectionDomain pd = (loader != null && hostClass != null)
                        ? hostClass.getProtectionDomain()
                        : null;
                defined = deffineneClazz(loader, newInternal.replace('/', '.'), remapped, pd);
                if (defined == null) {
                    return null;
                }
                // Register BEFORE releasing lock and BEFORE <clinit> runs so self-bootstrapping
                // static initializers observe isHiddenOrFallbackCopy(Self.class) == true.
                markFallbackHiddenCopy(defined);
                loaderCache.put(key, new WeakReference<>(defined));
            }
        }

        // Run <clinit> strictly OUTSIDE FALLBACK_DEFINE_LOCK to prevent lock-inversion deadlocks
        // when <clinit> transitively defines additional hidden/fallback classes.
        if (initialize) {
            try {
                ensureClassInitialized(defined);
            } catch (Throwable t) {
                LogUtil.errorf("Failed to initialize fallback copy class %s: %s", defined.getName(), t.getMessage());
                LogUtil.printStackTrace(t);
                return null;
            }
        }
        return defined;
    }

    private static Class<?> getCachedFallbackClass(
            ConcurrentHashMap<FallbackDefineKey, WeakReference<Class<?>>> loaderCache,
            FallbackDefineKey key) {
        WeakReference<Class<?>> ref = loaderCache.get(key);
        if (ref == null) {
            return null;
        }
        Class<?> clazz = ref.get();
        if (clazz == null) {
            loaderCache.remove(key, ref);
        }
        return clazz;
    }

    private static String stripFallbackSuffix(String internalName) {
        int idx = internalName.indexOf(FALLBACK_HIDDEN_SUFFIX_MARKER);
        return idx > 0 ? internalName.substring(0, idx) : internalName;
    }

    private static String computeFallbackLoaderSalt() {
        long mix = System.nanoTime()
                ^ (((long) System.identityHashCode(ClassUtil.class)) << 32)
                ^ (((long) System.identityHashCode(ClassUtil.class.getClassLoader())) << 16);
        mix ^= (mix >>> 33);
        mix *= 0xff51afd7ed558ccdL;
        mix ^= (mix >>> 33);
        return Long.toHexString((mix & 0xFFFFFFFFL) | 0x100000000L).substring(1);
    }

    public static void ensureClassInitialized(Class<?> clazz) {
        if (clazz == null) {
            return;
        }
        MethodHandle mh = ENSURE_CLASS_INITIALIZED_MH;
        if (mh == null) {
            synchronized (ClassUtil.class) {
                mh = ENSURE_CLASS_INITIALIZED_MH;
                if (mh == null) {
                    try {
                        Class<?> unsafeClazz = getLookup().findClass("jdk.internal.misc.Unsafe");
                        mh = getLookup().findVirtual(
                                unsafeClazz,
                                "ensureClassInitialized",
                                MethodType.methodType(void.class, Class.class)
                        );
                        ENSURE_CLASS_INITIALIZED_MH = mh;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        Object internalUnsafe = getInternalUnsafe();
        if (mh != null && internalUnsafe != null) {
            try {
                mh.invoke(internalUnsafe, clazz);
                return;
            } catch (Error err) {
                throw err;
            } catch (RuntimeException re) {
                throw re;
            } catch (Throwable t) {
                throw new RuntimeException("Failed to initialize class " + clazz.getName(), t);
            }
        }
        try {
            getLookup().ensureInitialized(clazz);
        } catch (IllegalAccessException e) {
            try {
                Class.forName(clazz.getName(), true, clazz.getClassLoader());
            } catch (ClassNotFoundException cnfe) {
                throw new RuntimeException("Failed to initialize class " + clazz.getName(), cnfe);
            }
        }
    }

    private static final class FallbackBytecodeRemapper extends ClassVisitor {
        private final String oldInternal;
        private final String newInternal;

        private FallbackBytecodeRemapper(ClassVisitor cv, String oldInternal, String newInternal) {
            super(Opcodes.ASM9, cv);
            this.oldInternal = oldInternal;
            this.newInternal = newInternal;
        }

        static byte[] remap(byte[] origBytes, String oldInternal, String newInternal) {
            ClassReader cr = new ClassReader(origBytes);
            ClassWriter cw = new ClassWriter(0);
            cr.accept(new FallbackBytecodeRemapper(cw, oldInternal, newInternal), 0);
            return cw.toByteArray();
        }

        private String mapInternalName(String name) {
            if (name == null) {
                return null;
            }
            if (oldInternal.equals(name)) {
                return newInternal;
            }
            if (name.startsWith("[")) {
                return mapDesc(name);
            }
            return name;
        }

        private String[] mapInternalNames(String[] names) {
            if (names == null || names.length == 0) {
                return names;
            }
            String[] copy = null;
            for (int i = 0; i < names.length; i++) {
                String mapped = mapInternalName(names[i]);
                if (mapped != names[i]) {
                    if (copy == null) {
                        copy = names.clone();
                    }
                    copy[i] = mapped;
                }
            }
            return copy != null ? copy : names;
        }

        private String mapDesc(String desc) {
            if (desc == null || desc.indexOf(oldInternal) < 0) {
                return desc;
            }
            int len = desc.length();
            StringBuilder sb = new StringBuilder(len + Math.max(16, newInternal.length() - oldInternal.length()));
            int i = 0;
            while (i < len) {
                char c = desc.charAt(i);
                if (c == 'L') {
                    int semi = desc.indexOf(';', i + 1);
                    if (semi < 0) {
                        sb.append(desc, i, len);
                        break;
                    }
                    String internal = desc.substring(i + 1, semi);
                    sb.append('L').append(oldInternal.equals(internal) ? newInternal : internal).append(';');
                    i = semi + 1;
                } else {
                    sb.append(c);
                    i++;
                }
            }
            return sb.toString();
        }

        private String mapSignature(String signature, boolean typeSignature) {
            if (signature == null || signature.indexOf(oldInternal) < 0) {
                return signature;
            }
            SignatureWriter sw = new SignatureWriter() {
                @Override
                public void visitClassType(String name) {
                    super.visitClassType(oldInternal.equals(name) ? newInternal : name);
                }
            };
            SignatureReader sr = new SignatureReader(signature);
            if (typeSignature) {
                sr.acceptType(sw);
            } else {
                sr.accept(sw);
            }
            return sw.toString();
        }

        private Type mapType(Type type) {
            if (type == null) {
                return null;
            }
            int sort = type.getSort();
            if (sort == Type.OBJECT) {
                String orig = type.getInternalName();
                String mapped = mapInternalName(orig);
                return mapped == orig ? type : Type.getObjectType(mapped);
            }
            if (sort == Type.ARRAY) {
                String orig = type.getDescriptor();
                String mapped = mapDesc(orig);
                return mapped.equals(orig) ? type : Type.getType(mapped);
            }
            if (sort == Type.METHOD) {
                String orig = type.getDescriptor();
                String mapped = mapDesc(orig);
                return mapped.equals(orig) ? type : Type.getMethodType(mapped);
            }
            return type;
        }

        private Handle mapHandle(Handle handle) {
            if (handle == null) {
                return null;
            }
            String mappedOwner = mapInternalName(handle.getOwner());
            String mappedDesc = mapDesc(handle.getDesc());
            if (mappedOwner == handle.getOwner() && mappedDesc.equals(handle.getDesc())) {
                return handle;
            }
            return new Handle(handle.getTag(), mappedOwner, handle.getName(), mappedDesc, handle.isInterface());
        }

        private Object mapValue(Object value) {
            if (value instanceof Type t) {
                return mapType(t);
            }
            if (value instanceof Handle h) {
                return mapHandle(h);
            }
            if (value instanceof ConstantDynamic cd) {
                int argCount = cd.getBootstrapMethodArgumentCount();
                Object[] mappedArgs = new Object[argCount];
                for (int i = 0; i < argCount; i++) {
                    mappedArgs[i] = mapValue(cd.getBootstrapMethodArgument(i));
                }
                return new ConstantDynamic(
                        cd.getName(),
                        mapDesc(cd.getDescriptor()),
                        mapHandle(cd.getBootstrapMethod()),
                        mappedArgs
                );
            }
            return value;
        }

        private Object[] mapFrameArray(int count, Object[] items) {
            if (items == null || count <= 0) {
                return items;
            }
            Object[] copy = null;
            int limit = Math.min(count, items.length);
            for (int i = 0; i < limit; i++) {
                if (items[i] instanceof String s) {
                    String mapped = mapInternalName(s);
                    if (mapped != s) {
                        if (copy == null) {
                            copy = items.clone();
                        }
                        copy[i] = mapped;
                    }
                }
            }
            return copy != null ? copy : items;
        }

        private AnnotationVisitor wrapAnnotation(AnnotationVisitor av) {
            if (av == null) {
                return null;
            }
            return new AnnotationVisitor(Opcodes.ASM9, av) {
                @Override
                public void visit(String name, Object value) {
                    super.visit(name, mapValue(value));
                }

                @Override
                public void visitEnum(String name, String descriptor, String value) {
                    super.visitEnum(name, mapDesc(descriptor), value);
                }

                @Override
                public AnnotationVisitor visitAnnotation(String name, String descriptor) {
                    return wrapAnnotation(super.visitAnnotation(name, mapDesc(descriptor)));
                }

                @Override
                public AnnotationVisitor visitArray(String name) {
                    return wrapAnnotation(super.visitArray(name));
                }
            };
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            super.visit(
                    version,
                    access,
                    mapInternalName(name),
                    mapSignature(signature, false),
                    mapInternalName(superName),
                    mapInternalNames(interfaces)
            );
        }

        @Override
        public void visitNestHost(String nestHost) {
            // Strip NestHost: ordinary classes cannot join an existing nest dynamically.
        }

        @Override
        public void visitNestMember(String nestMember) {
            // Strip NestMembers to avoid asymmetric nest validation failures.
        }

        @Override
        public void visitOuterClass(String owner, String name, String descriptor) {
            // Strip EnclosingMethod/OuterClass to avoid inconsistent enclosing metadata.
        }

        @Override
        public void visitPermittedSubclass(String permittedSubclass) {
            // Strip PermittedSubclasses so a fallback copy is never constrained as an asymmetric sealed parent.
        }

        @Override
        public void visitInnerClass(String name, String outerName, String innerName, int access) {
            if (oldInternal.equals(name) || oldInternal.equals(outerName)) {
                // Strip self InnerClasses entries (as inner or outer) so
                // getSimpleName()/getDeclaringClass()/getDeclaredClasses()
                // never throw IncompatibleClassChangeError against original classes.
                return;
            }
            super.visitInnerClass(name, outerName, innerName, access);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return wrapAnnotation(super.visitAnnotation(mapDesc(descriptor), visible));
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
            return wrapAnnotation(super.visitTypeAnnotation(typeRef, typePath, mapDesc(descriptor), visible));
        }

        @Override
        public RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
            RecordComponentVisitor rcv = super.visitRecordComponent(
                    name,
                    mapDesc(descriptor),
                    mapSignature(signature, true)
            );
            if (rcv == null) {
                return null;
            }
            return new RecordComponentVisitor(Opcodes.ASM9, rcv) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return wrapAnnotation(super.visitAnnotation(mapDesc(desc), visible));
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return wrapAnnotation(super.visitTypeAnnotation(typeRef, typePath, mapDesc(desc), visible));
                }
            };
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            FieldVisitor fv = super.visitField(
                    access,
                    name,
                    mapDesc(descriptor),
                    mapSignature(signature, true),
                    mapValue(value)
            );
            if (fv == null) {
                return null;
            }
            return new FieldVisitor(Opcodes.ASM9, fv) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return wrapAnnotation(super.visitAnnotation(mapDesc(desc), visible));
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return wrapAnnotation(super.visitTypeAnnotation(typeRef, typePath, mapDesc(desc), visible));
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor mv = super.visitMethod(
                    access,
                    name,
                    mapDesc(descriptor),
                    mapSignature(signature, false),
                    mapInternalNames(exceptions)
            );
            if (mv == null) {
                return null;
            }
            return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public AnnotationVisitor visitAnnotationDefault() {
                    return wrapAnnotation(super.visitAnnotationDefault());
                }

                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return wrapAnnotation(super.visitAnnotation(mapDesc(desc), visible));
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return wrapAnnotation(super.visitTypeAnnotation(typeRef, typePath, mapDesc(desc), visible));
                }

                @Override
                public AnnotationVisitor visitParameterAnnotation(int parameter, String desc, boolean visible) {
                    return wrapAnnotation(super.visitParameterAnnotation(parameter, mapDesc(desc), visible));
                }

                @Override
                public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
                    super.visitFrame(
                            type,
                            numLocal,
                            mapFrameArray(numLocal, local),
                            numStack,
                            mapFrameArray(numStack, stack)
                    );
                }

                @Override
                public void visitTypeInsn(int opcode, String type) {
                    super.visitTypeInsn(opcode, mapInternalName(type));
                }

                @Override
                public void visitFieldInsn(int opcode, String owner, String fieldName, String desc) {
                    super.visitFieldInsn(opcode, mapInternalName(owner), fieldName, mapDesc(desc));
                }

                @Override
                public void visitMethodInsn(int opcode, String owner, String methodName, String desc, boolean isInterface) {
                    super.visitMethodInsn(opcode, mapInternalName(owner), methodName, mapDesc(desc), isInterface);
                }

                @Override
                public void visitInvokeDynamicInsn(String indyName, String desc, Handle bsm, Object... bsmArgs) {
                    Object[] mappedArgs = bsmArgs;
                    if (bsmArgs != null && bsmArgs.length > 0) {
                        mappedArgs = new Object[bsmArgs.length];
                        for (int i = 0; i < bsmArgs.length; i++) {
                            mappedArgs[i] = mapValue(bsmArgs[i]);
                        }
                    }
                    super.visitInvokeDynamicInsn(indyName, mapDesc(desc), mapHandle(bsm), mappedArgs);
                }

                @Override
                public void visitLdcInsn(Object value) {
                    super.visitLdcInsn(mapValue(value));
                }

                @Override
                public void visitMultiANewArrayInsn(String desc, int numDimensions) {
                    super.visitMultiANewArrayInsn(mapDesc(desc), numDimensions);
                }

                @Override
                public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return wrapAnnotation(super.visitInsnAnnotation(typeRef, typePath, mapDesc(desc), visible));
                }

                @Override
                public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                    super.visitTryCatchBlock(start, end, handler, mapInternalName(type));
                }

                @Override
                public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return wrapAnnotation(super.visitTryCatchAnnotation(typeRef, typePath, mapDesc(desc), visible));
                }

                @Override
                public void visitLocalVariable(String lvName, String desc, String sig, Label start, Label end, int index) {
                    super.visitLocalVariable(lvName, mapDesc(desc), mapSignature(sig, true), start, end, index);
                }

                @Override
                public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath, Label[] start,
                                                                      Label[] end, int[] index, String desc, boolean visible) {
                    return wrapAnnotation(super.visitLocalVariableAnnotation(
                            typeRef, typePath, start, end, index, mapDesc(desc), visible));
                }
            };
        }
    }

    private static final class FallbackDefineKey {
        private final String internalName;
        private final int length;
        private final int javaHash;
        private final long fnv64a;
        private final long fnv64b;
        private final int hashCode;

        private FallbackDefineKey(String internalName, int length, int javaHash, long fnv64a, long fnv64b) {
            this.internalName = internalName;
            this.length = length;
            this.javaHash = javaHash;
            this.fnv64a = fnv64a;
            this.fnv64b = fnv64b;
            int h = internalName.hashCode();
            h = 31 * h + length;
            h = 31 * h + javaHash;
            h = 31 * h + Long.hashCode(fnv64a);
            h = 31 * h + Long.hashCode(fnv64b);
            this.hashCode = h;
        }

        static FallbackDefineKey of(String internalName, byte[] data) {
            int jh = 1;
            long h1 = 0xcbf29ce484222325L;
            long h2 = 0x84222325cbf29ce4L;
            for (byte b : data) {
                int ub = b & 0xFF;
                jh = 31 * jh + b;
                h1 ^= ub;
                h1 *= 0x100000001b3L;
                h2 ^= (ub + 0x9e);
                h2 *= 0x100000001b3L;
            }
            return new FallbackDefineKey(internalName, data.length, jh, h1, h2);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof FallbackDefineKey other)) {
                return false;
            }
            return this.length == other.length
                    && this.javaHash == other.javaHash
                    && this.fnv64a == other.fnv64a
                    && this.fnv64b == other.fnv64b
                    && this.internalName.equals(other.internalName);
        }
    }
    private static void ensureInternalUnsafeMethodHandles() {
        if (staticFieldBaseInternal != null && staticFieldOffsetInternal != null
                && objectFieldOffsetInternal != null && getObjectInternal != null && putObjectInternal != null) {
            return;
        }
        synchronized (ClassUtil.class) {
            if (staticFieldBaseInternal != null && staticFieldOffsetInternal != null
                    && objectFieldOffsetInternal != null && getObjectInternal != null && putObjectInternal != null) {
                return;
            }
            try {
                MethodHandles.Lookup lk = getLookup();
                Object internal = getInternalUnsafe();
                if (internal == null || lk == null) {
                    return;
                }
                Class<?> internalUNSAFEClass = lk.findClass("jdk.internal.misc.Unsafe");
                staticFieldBaseInternal = lk.findVirtual(
                        internalUNSAFEClass,
                        "staticFieldBase",
                        MethodType.methodType(Object.class, Field.class)
                ).bindTo(internal);
                staticFieldOffsetInternal = lk.findVirtual(
                        internalUNSAFEClass,
                        "staticFieldOffset",
                        MethodType.methodType(Long.TYPE, Field.class)
                ).bindTo(internal);
                objectFieldOffsetInternal = lk.findVirtual(internalUNSAFEClass, "objectFieldOffset", MethodType.methodType(Long.TYPE, Field.class)).bindTo(internal);
                getIntInternal = lk.findVirtual(internalUNSAFEClass, "getInt", MethodType.methodType(int.class, Object.class, long.class)).bindTo(internal);
                getBooleanInternal = lk.findVirtual(internalUNSAFEClass, "getBoolean", MethodType.methodType(boolean.class, Object.class, long.class)).bindTo(internal);
                getLongInternal = lk.findVirtual(internalUNSAFEClass, "getLong", MethodType.methodType(long.class, Object.class, long.class)).bindTo(internal);
                getFloatInternal = lk.findVirtual(internalUNSAFEClass, "getFloat", MethodType.methodType(float.class, Object.class, long.class)).bindTo(internal);
                getDoubleInternal = lk.findVirtual(internalUNSAFEClass, "getDouble", MethodType.methodType(double.class, Object.class, long.class)).bindTo(internal);
                getShortInternal = lk.findVirtual(internalUNSAFEClass, "getShort", MethodType.methodType(short.class, Object.class, long.class)).bindTo(internal);
                getByteInternal = lk.findVirtual(internalUNSAFEClass, "getByte", MethodType.methodType(byte.class, Object.class, long.class)).bindTo(internal);
                getCharInternal = lk.findVirtual(internalUNSAFEClass, "getChar", MethodType.methodType(char.class, Object.class, long.class)).bindTo(internal);
                try {
                    getObjectInternal = lk.findVirtual(internalUNSAFEClass, "getReference", MethodType.methodType(Object.class, Object.class, long.class)).bindTo(internal);
                } catch (Throwable t) {
                    getObjectInternal = lk.findVirtual(internalUNSAFEClass, "getObject", MethodType.methodType(Object.class, Object.class, long.class)).bindTo(internal);
                }

                putIntInternal = lk.findVirtual(internalUNSAFEClass, "putInt", MethodType.methodType(void.class, Object.class, long.class, int.class)).bindTo(internal);
                putBooleanInternal = lk.findVirtual(internalUNSAFEClass, "putBoolean", MethodType.methodType(void.class, Object.class, long.class, boolean.class)).bindTo(internal);
                putLongInternal = lk.findVirtual(internalUNSAFEClass, "putLong", MethodType.methodType(void.class, Object.class, long.class, long.class)).bindTo(internal);
                putFloatInternal = lk.findVirtual(internalUNSAFEClass, "putFloat", MethodType.methodType(void.class, Object.class, long.class, float.class)).bindTo(internal);
                putDoubleInternal = lk.findVirtual(internalUNSAFEClass, "putDouble", MethodType.methodType(void.class, Object.class, long.class, double.class)).bindTo(internal);
                putShortInternal = lk.findVirtual(internalUNSAFEClass, "putShort", MethodType.methodType(void.class, Object.class, long.class, short.class)).bindTo(internal);
                putByteInternal = lk.findVirtual(internalUNSAFEClass, "putByte", MethodType.methodType(void.class, Object.class, long.class, byte.class)).bindTo(internal);
                putCharInternal = lk.findVirtual(internalUNSAFEClass, "putChar", MethodType.methodType(void.class, Object.class, long.class, char.class)).bindTo(internal);
                try {
                    putObjectInternal = lk.findVirtual(internalUNSAFEClass, "putReference", MethodType.methodType(void.class, Object.class, long.class, Object.class)).bindTo(internal);
                } catch (Throwable t) {
                    putObjectInternal = lk.findVirtual(internalUNSAFEClass, "putObject", MethodType.methodType(void.class, Object.class, long.class, Object.class)).bindTo(internal);
                }
            } catch (Throwable var1) {
                LogUtil.errorf("Failed to initialize Unsafe handles: %s", var1.getMessage());
            }
        }
    }

    public static Object getFieldValue(Field f, Object target) {
        ensureInternalUnsafeMethodHandles();
        long offset = 0L;
        Object base = target;
        Class<?> type = f.getType();
        try {
            if (Modifier.isStatic(f.getModifiers())) {
                base = staticFieldBase(f);
                offset = staticFieldOffset(f);
            } else {
                offset = objectFieldOffset(f);
            }
        } catch (Throwable e) {
            LogUtil.errorf("Failed to resolve field base/offset: %s", e.getMessage());
        }

        // 1) jdk.internal.misc.Unsafe
        try {
            if (getInternalUnsafe() != null) {
                if (type == int.class && getIntInternal != null) return (int) getIntInternal.invoke(base, offset);
                if (type == boolean.class && getBooleanInternal != null) return (boolean) getBooleanInternal.invoke(base, offset);
                if (type == long.class && getLongInternal != null) return (long) getLongInternal.invoke(base, offset);
                if (type == float.class && getFloatInternal != null) return (float) getFloatInternal.invoke(base, offset);
                if (type == double.class && getDoubleInternal != null) return (double) getDoubleInternal.invoke(base, offset);
                if (type == short.class && getShortInternal != null) return (short) getShortInternal.invoke(base, offset);
                if (type == byte.class && getByteInternal != null) return (byte) getByteInternal.invoke(base, offset);
                if (type == char.class && getCharInternal != null) return (char) getCharInternal.invoke(base, offset);
                if (!type.isPrimitive() && getObjectInternal != null) return getObjectInternal.invoke(base, offset);
            }
        } catch (Throwable e) {
            LogUtil.errorf("Failed to get field value via jdk.internal.misc.Unsafe: %s", e.getMessage());
        }

        // 2) sun.misc.Unsafe
        try {
            Unsafe unsafe = getUnsafe();
            if (unsafe != null) {
                if (type == int.class) return unsafe.getInt(base, offset);
                if (type == boolean.class) return unsafe.getBoolean(base, offset);
                if (type == long.class) return unsafe.getLong(base, offset);
                if (type == float.class) return unsafe.getFloat(base, offset);
                if (type == double.class) return unsafe.getDouble(base, offset);
                if (type == short.class) return unsafe.getShort(base, offset);
                if (type == byte.class) return unsafe.getByte(base, offset);
                if (type == char.class) return unsafe.getChar(base, offset);
                return unsafe.getObject(base, offset);
            }
        } catch (Throwable e) {
            LogUtil.errorf("Failed to get field value via sun.misc.Unsafe: %s", e.getMessage());
        }

        // 3) Reflection fallback
        try {
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable e) {
            LogUtil.errorf("Failed to get field value via reflection: %s", e.getMessage());
            LogUtil.printStackTrace(e);
            return null;
        }
    }

    public static long objectFieldOffset(Field f) {
        ensureInternalUnsafeMethodHandles();
        try {
            if (objectFieldOffsetInternal != null && getInternalUnsafe() != null) {
                return (long) objectFieldOffsetInternal.invoke(f);
            }
        } catch (Throwable ignored) {
        }
        try {
            Unsafe unsafe = getUnsafe();
            if (unsafe != null) {
                return unsafe.objectFieldOffset(f);
            }
        } catch (Throwable var4) {
            // ignore
        }
        try {
            if (objectFieldOffsetInternal != null) {
                return (long) objectFieldOffsetInternal.invoke(f);
            }
        } catch (Throwable var3) {
            LogUtil.errorf("Failed to get field offset: %s", var3.getMessage());
        }
        return 0L;
    }

    public static Object staticFieldBase(Field f) {
        ensureInternalUnsafeMethodHandles();
        try {
            if (staticFieldBaseInternal != null && getInternalUnsafe() != null) {
                return staticFieldBaseInternal.invoke(f);
            }
        } catch (Throwable ignored) {
        }
        Unsafe unsafe = getUnsafe();
        if (unsafe != null) {
            try {
                return unsafe.staticFieldBase(f);
            } catch (Throwable ignored) {
            }
        }
        try {
            if (staticFieldBaseInternal != null) {
                return staticFieldBaseInternal.invoke(f);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static long staticFieldOffset(Field f) {
        ensureInternalUnsafeMethodHandles();
        try {
            if (staticFieldOffsetInternal != null && getInternalUnsafe() != null) {
                return (long) staticFieldOffsetInternal.invoke(f);
            }
        } catch (Throwable ignored) {
        }
        Unsafe unsafe = getUnsafe();
        if (unsafe != null) {
            try {
                return unsafe.staticFieldOffset(f);
            } catch (Throwable ignored) {
            }
        }
        try {
            if (staticFieldOffsetInternal != null) {
                return (long) staticFieldOffsetInternal.invoke(f);
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }
    public static Object getFieldValue(Class<?> specialFieldClass,Object target, String fieldName) {
        try {
            return getFieldValue(ClassReflectionUtil.getDeclaredField(specialFieldClass, fieldName), target);
        } catch (Throwable var4) {
            LogUtil.errorf("Failed to get field value: %s", var4.getMessage());
            return null;
        }
    }
    public static Object getFieldValue(Object target, String fieldName) {
        try {
            return getFieldValue(ClassReflectionUtil.getDeclaredField(target.getClass(), fieldName), target);
        } catch (Throwable var4) {
            LogUtil.errorf("Failed to get field value: %s", var4.getMessage());
            return null;
        }
    }

    public static Object getFieldValue(Class<?> target, String fieldName) {
        try {
            return getFieldValue(ClassReflectionUtil.getDeclaredField(target, fieldName), (Object)null);
        } catch (Throwable var4) {
            LogUtil.errorf("Failed to get field value: %s", var4.getMessage());
            return null;
        }
    }
    private static Field findFieldInHierarchy(Class<?> cls, String fieldName) {
        return FIELD_CACHE.get(cls).get(fieldName);
    }

    private static Map<String, Field> scanClassFields(Class<?> cls) {
        Map<String, Field> map = new HashMap<>();
        Class<?> current = cls;
        while (current != null) {
            for (Field f : ClassReflectionUtil.getDeclaredFields(current)) {
                //f.setAccessible(true);
                map.putIfAbsent(f.getName(), f);
            }
            current = current.getSuperclass();
        }
        return map;
    }
    public static Object getFieldValueFromHierarchy(Object object, String fieldName) {
        if (object == null) {
            return null;
        }
        Field f = findFieldInHierarchy(
                object.getClass(), fieldName);
        if (f == null) {
            return null;
        }
        try {
            return getFieldValue(f, object);
        }catch (Throwable var4) {
            LogUtil.errorf("Failed to get field value: %s", var4.getMessage());
            return null;
        }
    }
    public static void setFieldValue(Class<?> target, String fieldName, Object value) {
        try {
            setFieldValue(ClassReflectionUtil.getDeclaredField(target, fieldName), target, value);
        } catch (Throwable var4) {
            LogUtil.errorf("Failed to set field value: %s", var4.getMessage());
        }
    }
    public static void setFieldValue(Class<?> specialFieldClass, String fieldName, Object target,Object value) {
        try {
            setFieldValue(ClassReflectionUtil.getDeclaredField(specialFieldClass, fieldName), target, value);
        } catch (Throwable var4) {
            LogUtil.errorf("Failed to set field value: %s", var4.getMessage());
        }
    }
    public static void setFieldValue(Object target, String fieldName, Object value) {
        try {
            setFieldValue(ClassReflectionUtil.getDeclaredField(target.getClass(), fieldName), target, value);
        } catch (Throwable var4) {
            LogUtil.errorf("Failed to set field value: %s", var4.getMessage());
        }

    }

    public static void setFieldValue(Field f, Object target, Object value) {
        ensureInternalUnsafeMethodHandles();
        long offset = 0L;
        Object base = target;
        Class<?> type = f.getType();
        try {
            if (Modifier.isStatic(f.getModifiers())) {
                base = staticFieldBase(f);
                offset = staticFieldOffset(f);
            } else {
                offset = objectFieldOffset(f);
            }
        } catch (Throwable e) {
            LogUtil.errorf("Failed to resolve field base/offset for set: %s", e.getMessage());
        }

        // 1) jdk.internal.misc.Unsafe
        try {
            if (getInternalUnsafe() != null) {
                if (type == int.class && putIntInternal != null) { putIntInternal.invoke(base, offset, (int) value); return; }
                if (type == boolean.class && putBooleanInternal != null) { putBooleanInternal.invoke(base, offset, (boolean) value); return; }
                if (type == long.class && putLongInternal != null) { putLongInternal.invoke(base, offset, (long) value); return; }
                if (type == float.class && putFloatInternal != null) { putFloatInternal.invoke(base, offset, (float) value); return; }
                if (type == double.class && putDoubleInternal != null) { putDoubleInternal.invoke(base, offset, (double) value); return; }
                if (type == short.class && putShortInternal != null) { putShortInternal.invoke(base, offset, (short) value); return; }
                if (type == byte.class && putByteInternal != null) { putByteInternal.invoke(base, offset, (byte) value); return; }
                if (type == char.class && putCharInternal != null) { putCharInternal.invoke(base, offset, (char) value); return; }
                if (!type.isPrimitive() && putObjectInternal != null) { putObjectInternal.invoke(base, offset, value); return; }
            }
        } catch (Throwable e) {
            LogUtil.errorf("Failed to set field value via jdk.internal.misc.Unsafe: %s", e.getMessage());
        }

        // 2) sun.misc.Unsafe
        try {
            Unsafe unsafe = getUnsafe();
            if (unsafe != null) {
                if (type == int.class) { unsafe.putInt(base, offset, (int) value); return; }
                if (type == boolean.class) { unsafe.putBoolean(base, offset, (boolean) value); return; }
                if (type == long.class) { unsafe.putLong(base, offset, (long) value); return; }
                if (type == float.class) { unsafe.putFloat(base, offset, (float) value); return; }
                if (type == double.class) { unsafe.putDouble(base, offset, (double) value); return; }
                if (type == short.class) { unsafe.putShort(base, offset, (short) value); return; }
                if (type == byte.class) { unsafe.putByte(base, offset, (byte) value); return; }
                if (type == char.class) { unsafe.putChar(base, offset, (char) value); return; }
                unsafe.putObject(base, offset, value);
                return;
            }
        } catch (Throwable e) {
            LogUtil.errorf("Failed to set field value via sun.misc.Unsafe: %s", e.getMessage());
        }

        // 3) Reflection fallback
        try {
            f.setAccessible(true);
            f.set(target, value);
        } catch (Throwable ex) {
            LogUtil.errorf("Failed to set field value via reflection: %s", ex.getMessage());
            LogUtil.printStackTrace(ex);
        }
    }
}
