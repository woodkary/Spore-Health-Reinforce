package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.ClassUtil;

import java.io.File;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Zero-bootstrap-side-effect native library loader for {@code sporeTransformerBridge.dll}.
 *
 * <p>Decoupled from {@link SporeNativeBridge}'s hidden-singleton {@code <clinit>} so
 * {@code JVMTIPointerUtil.installNativeDefineClassFilter} can extract and load the native bridge
 * BEFORE {@code BytecodeUtil}, {@code ClassUtil}, {@code LookupDefineClassGuard},
 * {@code InstrumentationImplTransformUtil}, or {@code SporeNativeBridge} are initialized.
 */
public final class SporeNativeBridgeLoader {
    private static final String DLL_RESOURCE = "/sporeTransformerBridge.dll";
    private static volatile boolean loaded;

    private SporeNativeBridgeLoader() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static synchronized boolean load() {
        if (loaded) {
            return true;
        }
        try (InputStream input = SporeNativeBridgeLoader.class.getResourceAsStream(DLL_RESOURCE)) {
            if (input == null) {
                return false;
            }
            Path file = Files.createTempFile("spore-transformer-", ".dll");
            Files.copy(input, file, StandardCopyOption.REPLACE_EXISTING);
            file.toFile().deleteOnExit();
            String absPath = file.toAbsolutePath().toString();
            loadLibraryFile(file.toFile(), absPath);
            loaded = true;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void loadLibraryFile(File file, String absPath) throws Throwable {
        Throwable primaryFailure = null;
        try {
            System.load(absPath);
            return;
        } catch (Throwable t) {
            primaryFailure = t;
        }
        // Fallback: bypass any System.load interception via ClassLoader.loadLibrary.
        // Only touches ClassUtil lazily if System.load itself failed.
        try {
            MethodHandles.Lookup lookup = ClassUtil.getLookup();
            MethodHandle loadLibrary = lookup.findStatic(
                    ClassLoader.class,
                    "loadLibrary",
                    MethodType.methodType(Class.forName("jdk.internal.loader.NativeLibrary"), Class.class, File.class)
            );
            loadLibrary.invoke(SporeNativeBridgeLoader.class, file);
            return;
        } catch (Throwable fallbackFailure) {
            primaryFailure.addSuppressed(fallbackFailure);
            throw primaryFailure;
        }
    }
}
