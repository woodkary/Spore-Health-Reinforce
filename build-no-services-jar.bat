@echo off
setlocal EnableExtensions

set "SCRIPT_DIR=%~dp0"
if "%SCRIPT_DIR:~-1%"=="\" set "SCRIPT_DIR=%SCRIPT_DIR:~0,-1%"

set "PROPS_FILE=%SCRIPT_DIR%\gradle.properties"
set "INPUT_JAR=%~1"
set "OUTPUT_JAR=%~2"

if "%INPUT_JAR%"=="" set "INPUT_JAR=%SCRIPT_DIR%\build\libs\spore-1.0-SNAPSHOT.jar"
if "%OUTPUT_JAR%"=="" set "OUTPUT_JAR=%SCRIPT_DIR%\build\libs\spore-no-services.jar"

if not exist "%PROPS_FILE%" (
    echo [ERROR] gradle.properties not found: "%PROPS_FILE%"
    exit /b 1
)

if not exist "%INPUT_JAR%" (
    echo [ERROR] Input JAR not found: "%INPUT_JAR%"
    echo [HINT]  Run gradlew.bat jar or gradlew.bat build first, or pass a custom input JAR path:
    echo         %~nx0 ^<input.jar^> [output.jar]
    exit /b 1
)

set "JAVA_EXE=java"
set "JAR_EXE=jar"
if defined JAVA_HOME (
    if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
    if exist "%JAVA_HOME%\bin\jar.exe" set "JAR_EXE=%JAVA_HOME%\bin\jar.exe"
)

where "%JAVA_EXE%" >nul 2>nul
if errorlevel 1 (
    if not exist "%JAVA_EXE%" (
        echo [ERROR] Java executable not found. Ensure JDK 17+ is on PATH or set JAVA_HOME.
        exit /b 1
    )
)

set "WORK_DIR=%TEMP%\spore-no-services-%RANDOM%-%RANDOM%"
mkdir "%WORK_DIR%" >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Failed to create temporary directory: "%WORK_DIR%"
    exit /b 1
)

set "JAVA_SRC=%WORK_DIR%\BuildNoServicesJar.java"
set "EXIT_CODE=0"

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$lines = [System.IO.File]::ReadAllLines('%~f0', [System.Text.Encoding]::UTF8);" ^
  "$idx = [Array]::IndexOf($lines, ':__JAVA_SOURCE_BEGIN__');" ^
  "if ($idx -lt 0) { throw 'Embedded Java source marker not found.' };" ^
  "$body = $lines[($idx + 1)..($lines.Length - 1)];" ^
  "[System.IO.File]::WriteAllLines('%JAVA_SRC%', $body, (New-Object System.Text.UTF8Encoding($false)))"
if errorlevel 1 (
    echo [ERROR] Failed to extract embedded Java generator.
    set "EXIT_CODE=1"
    goto :cleanup
)

echo [INFO] Input JAR  : "%INPUT_JAR%"
echo [INFO] Output JAR : "%OUTPUT_JAR%"
echo [INFO] Properties : "%PROPS_FILE%"

"%JAVA_EXE%" "%JAVA_SRC%" "%INPUT_JAR%" "%OUTPUT_JAR%" "%PROPS_FILE%"
if errorlevel 1 (
    echo [ERROR] Failed to build no-services JAR.
    set "EXIT_CODE=1"
    goto :cleanup
)

where "%JAR_EXE%" >nul 2>nul
if not errorlevel 1 (
    echo.
    echo [VERIFY] jar --describe-module --file "%OUTPUT_JAR%"
    "%JAR_EXE%" --describe-module --file "%OUTPUT_JAR%"
    if errorlevel 1 (
        echo [ERROR] jar --describe-module verification failed.
        set "EXIT_CODE=1"
        goto :cleanup
    )
) else if exist "%JAR_EXE%" (
    echo.
    echo [VERIFY] jar --describe-module --file "%OUTPUT_JAR%"
    "%JAR_EXE%" --describe-module --file "%OUTPUT_JAR%"
    if errorlevel 1 (
        echo [ERROR] jar --describe-module verification failed.
        set "EXIT_CODE=1"
        goto :cleanup
    )
) else (
    echo [WARN] jar tool not found on PATH; skipped jar --describe-module check.
)

echo.
echo [OK] Successfully generated "%OUTPUT_JAR%"

:cleanup
if exist "%WORK_DIR%" rmdir /s /q "%WORK_DIR%" >nul 2>nul
exit /b %EXIT_CODE%

:__JAVA_SOURCE_BEGIN__
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class BuildNoServicesJar {
    private static final int CLASSFILE_MAJOR_JAVA_17 = 61;
    private static final int ACC_MODULE = 0x8000;
    private static final int ACC_OPEN = 0x0020;
    private static final int ACC_STATIC_PHASE = 0x0040;
    private static final int ACC_MANDATED = 0x8000;

    private static final String[] REQUIRED_JDK_MODULES = {
            "java.desktop",
            "java.instrument",
            "java.management",
            "jdk.management",
            "jdk.unsupported"
    };

    private static final String[] STATIC_REQUIRED_MODULES = {
            "com.google.common",
            "com.google.gson",
            "com.sun.jna",
            "com.sun.jna.platform",
            "cpw.mods.modlauncher",
            "cpw.mods.securejarhandler",
            "fmlcore",
            "fmlloader",
            "forge",
            "it.unimi.dsi.fastutil",
            "javafmllanguage",
            "jopt.simple",
            "net.minecraftforge.eventbus",
            "net.minecraftforge.forgespi",
            "org.apache.commons.lang3",
            "org.apache.logging.log4j",
            "org.apache.logging.log4j.core",
            "org.jetbrains.annotations",
            "org.joml",
            "org.lwjgl",
            "org.lwjgl.glfw",
            "org.lwjgl.opengl",
            "org.objectweb.asm",
            "org.objectweb.asm.commons",
            "org.objectweb.asm.tree",
            "org.objectweb.asm.tree.analysis",
            "org.objectweb.asm.util",
            "org.slf4j",
            "org.spongepowered.mixin"
    };

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException("Usage: BuildNoServicesJar <input.jar> <output.jar> <gradle.properties>");
        }
        Path inputJar = Path.of(args[0]).toAbsolutePath().normalize();
        Path outputJar = Path.of(args[1]).toAbsolutePath().normalize();
        Path propsFile = Path.of(args[2]).toAbsolutePath().normalize();

        if (inputJar.equals(outputJar)) {
            throw new IllegalArgumentException("Output JAR must be different from input JAR: " + outputJar);
        }

        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(propsFile)) {
            props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        String moduleName = trimToEmpty(props.getProperty("automatic_module_name"));
        if (moduleName.isEmpty()) {
            throw new IllegalStateException("Missing 'automatic_module_name' in " + propsFile);
        }
        int hash = moduleName.hashCode();
        if (hash != 0) {
            throw new IllegalStateException(
                    "Module name '" + moduleName + "' is not bucket-0 (hashCode=" + hash + ", expected 0)");
        }

        String rawVersion = trimToEmpty(props.getProperty("mod_version"));
        String moduleVersion = null;
        if (!rawVersion.isEmpty()) {
            ModuleDescriptor.Version.parse(rawVersion);
            moduleVersion = rawVersion;
        }

        Map<String, List<String>> provides = new LinkedHashMap<>();
        Set<String> packages = new TreeSet<>();

        try (ZipFile zip = new ZipFile(inputJar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()) {
                    continue;
                }
                if (name.startsWith("META-INF/services/")) {
                    String serviceName = name.substring("META-INF/services/".length());
                    if (!serviceName.isEmpty() && !serviceName.contains("/")) {
                        List<String> impls = parseServiceFile(zip, entry);
                        if (!impls.isEmpty()) {
                            provides.computeIfAbsent(serviceName, k -> new ArrayList<>()).addAll(impls);
                        }
                    }
                    continue;
                }
                if (name.endsWith(".class") && !name.startsWith("META-INF/") && !name.equals("module-info.class")) {
                    int slash = name.lastIndexOf('/');
                    if (slash > 0) {
                        String pkg = name.substring(0, slash);
                        if (isValidInternalPackage(pkg)) {
                            packages.add(pkg);
                        }
                    }
                }
            }
        }

        if (provides.isEmpty()) {
            throw new IllegalStateException("No META-INF/services/* providers found in " + inputJar);
        }

        // Deduplicate providers while preserving order and ensure their packages are present.
        Map<String, List<String>> normalizedProvides = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : provides.entrySet()) {
            String serviceInternal = e.getKey().replace('.', '/');
            LinkedHashSet<String> uniqueImpls = new LinkedHashSet<>();
            for (String impl : e.getValue()) {
                String implInternal = impl.replace('.', '/');
                uniqueImpls.add(implInternal);
                int slash = implInternal.lastIndexOf('/');
                if (slash > 0) {
                    packages.add(implInternal.substring(0, slash));
                }
            }
            normalizedProvides.put(serviceInternal, new ArrayList<>(uniqueImpls));
        }

        List<RequireSpec> requires = new ArrayList<>();
        requires.add(new RequireSpec("java.base", ACC_MANDATED));
        for (String mod : REQUIRED_JDK_MODULES) {
            requires.add(new RequireSpec(mod, 0));
        }
        for (String mod : STATIC_REQUIRED_MODULES) {
            requires.add(new RequireSpec(mod, ACC_STATIC_PHASE));
        }

        byte[] moduleInfoBytes = generateModuleInfoClass(
                moduleName,
                moduleVersion,
                requires,
                normalizedProvides,
                packages
        );

        // Self-validate module-info.class before writing output JAR.
        int actualMajor = ((moduleInfoBytes[6] & 0xFF) << 8) | (moduleInfoBytes[7] & 0xFF);
        if (actualMajor != CLASSFILE_MAJOR_JAVA_17) {
            throw new IllegalStateException("Unexpected classfile major version: " + actualMajor);
        }
        ModuleDescriptor descriptor = ModuleDescriptor.read(new ByteArrayInputStream(moduleInfoBytes));
        if (!descriptor.name().equals(moduleName)) {
            throw new IllegalStateException("Descriptor name mismatch: " + descriptor.name());
        }
        if (!descriptor.isOpen()) {
            throw new IllegalStateException("Generated module descriptor is not open");
        }
        if (descriptor.provides().size() != normalizedProvides.size()) {
            throw new IllegalStateException("Provides count mismatch: " + descriptor.provides().size());
        }

        Path parent = outputJar.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tempOut = outputJar.resolveSibling(outputJar.getFileName().toString() + ".tmp");
        try {
            copyJarWithoutServicesAndInsertModuleInfo(inputJar, tempOut, moduleInfoBytes);
            verifyOutputJar(tempOut, moduleName, normalizedProvides.size());
            Files.move(tempOut, outputJar, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tempOut);
        }

        System.out.println("[INFO] Module name    : " + descriptor.name() + " (hashCode=" + descriptor.name().hashCode() + ", bucket-0)");
        System.out.println("[INFO] Module version : " + descriptor.rawVersion().orElse("<none>"));
        System.out.println("[INFO] Classfile      : Java 17 (major=" + actualMajor + ")");
        System.out.println("[INFO] Packages count : " + descriptor.packages().size());
        System.out.println("[INFO] Requires count : " + descriptor.requires().size());
        for (ModuleDescriptor.Provides p : descriptor.provides()) {
            System.out.println("[INFO] Provides       : " + p.service() + " -> " + p.providers());
        }
    }

    private static List<String> parseServiceFile(ZipFile zip, ZipEntry entry) throws IOException {
        List<String> result = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int comment = line.indexOf('#');
                if (comment >= 0) {
                    line = line.substring(0, comment);
                }
                line = line.trim();
                if (!line.isEmpty()) {
                    result.add(line);
                }
            }
        }
        return result;
    }

    private static void copyJarWithoutServicesAndInsertModuleInfo(
            Path inputJar,
            Path outputJar,
            byte[] moduleInfoBytes
    ) throws IOException {
        Set<String> seen = new HashSet<>();
        byte[] buffer = new byte[16384];
        try (ZipFile zip = new ZipFile(inputJar.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputJar))) {

            // Write META-INF/ and META-INF/MANIFEST.MF first when present.
            ZipEntry metaInfDir = zip.getEntry("META-INF/");
            if (metaInfDir != null) {
                copyEntry(zip, metaInfDir, zos, buffer, seen);
            }
            ZipEntry manifest = zip.getEntry("META-INF/MANIFEST.MF");
            if (manifest != null) {
                copyEntry(zip, manifest, zos, buffer, seen);
            }

            // Write generated module-info.class at JAR root.
            ZipEntry modEntry = new ZipEntry("module-info.class");
            modEntry.setTime(System.currentTimeMillis());
            zos.putNextEntry(modEntry);
            zos.write(moduleInfoBytes);
            zos.closeEntry();
            seen.add("module-info.class");

            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (shouldSkipEntry(name) || seen.contains(name)) {
                    continue;
                }
                copyEntry(zip, entry, zos, buffer, seen);
            }
        }
    }

    private static void copyEntry(
            ZipFile zip,
            ZipEntry src,
            ZipOutputStream zos,
            byte[] buffer,
            Set<String> seen
    ) throws IOException {
        String name = src.getName();
        ZipEntry dst = new ZipEntry(name);
        if (src.getTime() != -1L) {
            dst.setTime(src.getTime());
        }
        zos.putNextEntry(dst);
        if (!src.isDirectory()) {
            try (InputStream in = zip.getInputStream(src)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    zos.write(buffer, 0, read);
                }
            }
        }
        zos.closeEntry();
        seen.add(name);
    }

    private static boolean shouldSkipEntry(String name) {
        return name.equals("module-info.class")
                || name.equals("META-INF/services")
                || name.equals("META-INF/services/")
                || name.startsWith("META-INF/services/");
    }

    private static void verifyOutputJar(Path jarPath, String expectedModuleName, int expectedProvidesCount)
            throws IOException {
        boolean foundModuleInfo = false;
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.equals("META-INF/services") || name.equals("META-INF/services/")
                        || name.startsWith("META-INF/services/")) {
                    throw new IllegalStateException("Output JAR still contains services entry: " + name);
                }
                if (name.equals("module-info.class")) {
                    foundModuleInfo = true;
                    try (InputStream in = zip.getInputStream(entry)) {
                        byte[] bytes = in.readAllBytes();
                        int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
                        if (major != CLASSFILE_MAJOR_JAVA_17) {
                            throw new IllegalStateException("module-info.class major version mismatch: " + major);
                        }
                        ModuleDescriptor md = ModuleDescriptor.read(new ByteArrayInputStream(bytes));
                        if (!expectedModuleName.equals(md.name())) {
                            throw new IllegalStateException("Output module name mismatch: " + md.name());
                        }
                        if (md.provides().size() != expectedProvidesCount) {
                            throw new IllegalStateException("Output provides count mismatch: " + md.provides().size());
                        }
                    }
                }
            }
        }
        if (!foundModuleInfo) {
            throw new IllegalStateException("Output JAR is missing module-info.class");
        }
    }

    private static byte[] generateModuleInfoClass(
            String moduleName,
            String moduleVersion,
            List<RequireSpec> requires,
            Map<String, List<String>> provides,
            Set<String> packages
    ) throws IOException {
        ConstantPool cp = new ConstantPool();
        int thisClass = cp.addClass("module-info");
        int attrModuleName = cp.addUtf8("Module");
        int moduleNameIdx = cp.addModule(moduleName);
        int moduleVersionIdx = (moduleVersion != null && !moduleVersion.isEmpty()) ? cp.addUtf8(moduleVersion) : 0;

        ByteArrayOutputStream moduleAttrBuf = new ByteArrayOutputStream();
        try (DataOutputStream ma = new DataOutputStream(moduleAttrBuf)) {
            ma.writeShort(moduleNameIdx);
            ma.writeShort(ACC_OPEN);
            ma.writeShort(moduleVersionIdx);

            // requires
            ma.writeShort(requires.size());
            for (RequireSpec req : requires) {
                ma.writeShort(cp.addModule(req.name));
                ma.writeShort(req.flags);
                ma.writeShort(0); // requires_version_index
            }

            // exports (none; open module grants reflection, ServiceLoader uses provides)
            ma.writeShort(0);
            // opens (must be 0 for ACC_OPEN)
            ma.writeShort(0);
            // uses
            ma.writeShort(0);

            // provides
            ma.writeShort(provides.size());
            for (Map.Entry<String, List<String>> entry : provides.entrySet()) {
                ma.writeShort(cp.addClass(entry.getKey()));
                List<String> impls = entry.getValue();
                ma.writeShort(impls.size());
                for (String impl : impls) {
                    ma.writeShort(cp.addClass(impl));
                }
            }
        }
        byte[] moduleAttrBytes = moduleAttrBuf.toByteArray();

        int attrModulePackagesName = 0;
        byte[] modulePackagesAttrBytes = null;
        if (!packages.isEmpty()) {
            attrModulePackagesName = cp.addUtf8("ModulePackages");
            ByteArrayOutputStream pkgAttrBuf = new ByteArrayOutputStream();
            try (DataOutputStream pa = new DataOutputStream(pkgAttrBuf)) {
                pa.writeShort(packages.size());
                for (String pkg : packages) {
                    pa.writeShort(cp.addPackage(pkg));
                }
            }
            modulePackagesAttrBytes = pkgAttrBuf.toByteArray();
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.writeInt(0xCAFEBABE);
            dos.writeShort(0);
            dos.writeShort(CLASSFILE_MAJOR_JAVA_17);
            cp.writeTo(dos);
            dos.writeShort(ACC_MODULE);
            dos.writeShort(thisClass);
            dos.writeShort(0); // super_class
            dos.writeShort(0); // interfaces_count
            dos.writeShort(0); // fields_count
            dos.writeShort(0); // methods_count

            int attrCount = (modulePackagesAttrBytes != null) ? 2 : 1;
            dos.writeShort(attrCount);

            dos.writeShort(attrModuleName);
            dos.writeInt(moduleAttrBytes.length);
            dos.write(moduleAttrBytes);

            if (modulePackagesAttrBytes != null) {
                dos.writeShort(attrModulePackagesName);
                dos.writeInt(modulePackagesAttrBytes.length);
                dos.write(modulePackagesAttrBytes);
            }
        }
        return out.toByteArray();
    }

    private static boolean isValidInternalPackage(String internalPkg) {
        if (internalPkg.isEmpty()) {
            return false;
        }
        String[] parts = internalPkg.split("/");
        for (String part : parts) {
            if (part.isEmpty() || !Character.isJavaIdentifierStart(part.charAt(0))) {
                return false;
            }
            for (int i = 1; i < part.length(); i++) {
                if (!Character.isJavaIdentifierPart(part.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private record RequireSpec(String name, int flags) {}

    private static final class ConstantPool {
        private final List<byte[]> entries = new ArrayList<>();
        private final Map<String, Integer> utf8Index = new HashMap<>();
        private final Map<String, Integer> classIndex = new HashMap<>();
        private final Map<String, Integer> moduleIndex = new HashMap<>();
        private final Map<String, Integer> packageIndex = new HashMap<>();

        int addUtf8(String value) throws IOException {
            Integer existing = utf8Index.get(value);
            if (existing != null) {
                return existing;
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (DataOutputStream dos = new DataOutputStream(buf)) {
                dos.writeByte(1); // CONSTANT_Utf8
                dos.writeUTF(value);
            }
            int idx = append(buf.toByteArray());
            utf8Index.put(value, idx);
            return idx;
        }

        int addClass(String internalName) throws IOException {
            Integer existing = classIndex.get(internalName);
            if (existing != null) {
                return existing;
            }
            int nameIdx = addUtf8(internalName);
            int idx = appendTagAndU2(7, nameIdx); // CONSTANT_Class
            classIndex.put(internalName, idx);
            return idx;
        }

        int addModule(String moduleName) throws IOException {
            Integer existing = moduleIndex.get(moduleName);
            if (existing != null) {
                return existing;
            }
            int nameIdx = addUtf8(moduleName);
            int idx = appendTagAndU2(19, nameIdx); // CONSTANT_Module
            moduleIndex.put(moduleName, idx);
            return idx;
        }

        int addPackage(String internalPackageName) throws IOException {
            Integer existing = packageIndex.get(internalPackageName);
            if (existing != null) {
                return existing;
            }
            int nameIdx = addUtf8(internalPackageName);
            int idx = appendTagAndU2(20, nameIdx); // CONSTANT_Package
            packageIndex.put(internalPackageName, idx);
            return idx;
        }

        private int appendTagAndU2(int tag, int ref) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(3);
            try (DataOutputStream dos = new DataOutputStream(buf)) {
                dos.writeByte(tag);
                dos.writeShort(ref);
            }
            return append(buf.toByteArray());
        }

        private int append(byte[] raw) {
            entries.add(raw);
            return entries.size(); // 1-based index
        }

        void writeTo(DataOutputStream dos) throws IOException {
            dos.writeShort(entries.size() + 1);
            for (byte[] entry : entries) {
                dos.write(entry);
            }
        }
    }
}
