package com.Harbinger.Spore.Core.agents.transformers;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.StringTokenizer;

import static org.objectweb.asm.Opcodes.*;

public final class SporeNoProcessStartTransformer extends AbstractSporeSafetyTransformer {
    private static final String PREFIX = "spore$process$";
    private static final String CHECK = PREFIX + "check";
    private static final String CHECK_DESC = "(Ljava/lang/Object;)V";
    private static final String FORWARD_ARGS = "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)";
    private static final String FORWARD_DESC = FORWARD_ARGS + "Ljava/lang/Object;";
    public static final SporeNoProcessStartTransformer INSTANCE = new SporeNoProcessStartTransformer();

    private final byte[] policy;

    private SporeNoProcessStartTransformer() {
        // Read our own template once during installation, never through a mod loader in a callback.
        try (InputStream input = SporeNoProcessStartTransformer.class
                .getResourceAsStream("SporeNoProcessStartTransformer$Policy.class")) {
            if (input == null) throw new IllegalStateException("Missing Spore process policy");
            policy = input.readAllBytes();
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @Override
    protected boolean excluded(String owner) {
        return owner.startsWith("com/Harbinger/Spore/") || super.excluded(owner);
    }

    @Override
    protected boolean candidate(String owner, String name) {
        return ("java/lang/Runtime".equals(owner) && "exec".equals(name))
                || ("java/lang/ProcessBuilder".equals(owner) && ("start".equals(name) || "startPipeline".equals(name)))
                || ("java/lang/reflect/Method".equals(owner) && "invoke".equals(name));
    }

    private static int trailingArguments(MethodInsnNode call) {
        if ("java/lang/ProcessBuilder".equals(call.owner)) {
            if (call.getOpcode() == INVOKEVIRTUAL && "start".equals(call.name)
                    && "()Ljava/lang/Process;".equals(call.desc)) return 0;
            if (call.getOpcode() == INVOKESTATIC && "startPipeline".equals(call.name)
                    && "(Ljava/util/List;)Ljava/util/List;".equals(call.desc)) return 0;
        }
        if (call.getOpcode() != INVOKEVIRTUAL || !"java/lang/Runtime".equals(call.owner)
                || !"exec".equals(call.name)) return -1;
        return switch (call.desc) {
            case "(Ljava/lang/String;)Ljava/lang/Process;",
                 "([Ljava/lang/String;)Ljava/lang/Process;" -> 0;
            case "(Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/Process;",
                 "([Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/Process;" -> 1;
            case "(Ljava/lang/String;[Ljava/lang/String;Ljava/io/File;)Ljava/lang/Process;",
                 "([Ljava/lang/String;[Ljava/lang/String;Ljava/io/File;)Ljava/lang/Process;" -> 2;
            default -> -1;
        };
    }

    @Override
    protected boolean rewrite(ClassNode node, MethodNode method, MethodInsnNode call) {
        if (FORWARD_DESC.equals(method.desc) && call.getOpcode() == INVOKEVIRTUAL
                && "java/lang/reflect/Method".equals(call.owner) && "invoke".equals(call.name)
                && "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) {
            return guardForwarder(node, method, call);
        }
        int trailing = trailingArguments(call);
        if (trailing < 0) return false;
        if (call.getPrevious() instanceof MethodInsnNode previous && previous.getOpcode() == INVOKESTATIC
                && node.name.equals(previous.owner) && CHECK.equals(previous.name)
                && CHECK_DESC.equals(previous.desc)) return false;

        // All operands are category 1. Duplicate only the builder, pipeline or command,
        // leaving the original receiver, environment and directory for the actual JDK call.
        InsnList guard = new InsnList();
        if (trailing == 0) {
            guard.add(new InsnNode(DUP));
        } else if (trailing == 1) {
            guard.add(new InsnNode(DUP2));
            guard.add(new InsnNode(POP));
        } else {
            guard.add(new InsnNode(DUP2_X1));
            guard.add(new InsnNode(POP2));
            guard.add(new InsnNode(DUP_X2));
        }
        guard.add(new MethodInsnNode(INVOKESTATIC, node.name, CHECK, CHECK_DESC, (node.access & ACC_INTERFACE) != 0));
        method.instructions.insertBefore(call, guard);
        return true;
    }

    // Only the transparent "return method.invoke(receiver, args)" delegate. Keep invoke
    // in its original caller (including access checks), and inspect the actual Method.
    private static boolean guardForwarder(ClassNode node, MethodNode method, MethodInsnNode call) {
        int base = (method.access & ACC_STATIC) == 0 ? 1 : 0;
        int index = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() < 0) continue;
            if (index < 3) {
                if (!(insn instanceof VarInsnNode load) || load.getOpcode() != ALOAD || load.var != base + index)
                    return false;
            } else if (index == 3 ? insn != call : insn.getOpcode() != ARETURN) return false;
            index++;
        }
        if (index != 5) return false;
        InsnList guard = new InsnList();
        for (int i = 0; i < 3; i++) guard.add(new VarInsnNode(ALOAD, base + i));
        guard.add(new MethodInsnNode(INVOKESTATIC, node.name, PREFIX + "reflect", FORWARD_ARGS + "V",
                (node.access & ACC_INTERFACE) != 0));
        method.instructions.insert(guard);
        return true;
    }

    @Override
    protected int extraStack() { return 2; }

    @Override
    protected boolean finish(ClassNode node) {
        boolean itf = (node.access & ACC_INTERFACE) != 0;
        if (itf && (node.version & 0xffff) < V9) return false;
        for (MethodNode method : node.methods) {
            if (method.name.startsWith(PREFIX)) return false;
        }
        // A Forge layer (or an isolated loader) need not be able to resolve Spore.
        // Copy the JDK-only static methods and their javac frames into the caller.
        ClassNode template = new ClassNode(ASM9);
        new ClassReader(policy).accept(template, ClassReader.SKIP_DEBUG);
        for (MethodNode method : template.methods) {
            if ((method.access & ACC_STATIC) == 0) continue;
            method.name = PREFIX + method.name;
            method.access = ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && template.name.equals(call.owner)) {
                    call.owner = node.name;
                    call.name = PREFIX + call.name;
                    call.itf = itf;
                }
            }
            node.methods.add(method);
        }
        return true;
    }

    /** Keep self references to static calls only. No fields, lambdas or Spore dependencies. */
    private static final class Policy {
        private static void reflect(Method method, Object receiver, Object[] args) throws InvocationTargetException {
            if (method == null || method.getParameterCount() != (args == null ? 0 : args.length)) return;
            Class<?> owner = method.getDeclaringClass();
            try {
                if (owner == ProcessBuilder.class) {
                    if ("start".equals(method.getName()) && method.getParameterCount() == 0
                            && method.getReturnType() == Process.class && receiver instanceof ProcessBuilder) {
                        check(receiver);
                    } else if ("startPipeline".equals(method.getName()) && method.getParameterCount() == 1
                            && method.getParameterTypes()[0] == List.class && method.getReturnType() == List.class
                            && args[0] instanceof List<?>) {
                        check(args[0]);
                    }
                } else if (owner == Runtime.class && receiver instanceof Runtime
                        && "exec".equals(method.getName()) && method.getReturnType() == Process.class) {
                    Class<?>[] types = method.getParameterTypes();
                    if (types.length < 1 || types.length > 3
                            || (types[0] != String.class && types[0] != String[].class)
                            || (types.length >= 2 && types[1] != String[].class)
                            || (types.length == 3 && types[2] != java.io.File.class)) return;
                    for (int i = 0; i < types.length; i++) {
                        if (args[i] != null && !types[i].isInstance(args[i])) return;
                    }
                    check(args[0]);
                }
            } catch (IOException denied) {
                throw new InvocationTargetException(denied);
            }
        }

        private static void check(Object input) throws IOException {
            if (input instanceof List<?> pipeline) {
                // Check every stage before the JDK starts the first process.
                for (Object stage : pipeline) {
                    if (stage instanceof ProcessBuilder builder) check(builder);
                }
                return;
            }
            List<String> command;
            if (input instanceof ProcessBuilder builder) {
                command = builder.command();
            } else if (input instanceof String[] argv) {
                command = Arrays.asList(argv);
            } else if (input instanceof String line) {
                // Runtime.exec(String, ...) uses StringTokenizer, not shell quoting.
                StringTokenizer tokens = new StringTokenizer(line);
                String[] argv = new String[tokens.countTokens()];
                for (int i = 0; i < argv.length; i++) argv[i] = tokens.nextToken();
                command = Arrays.asList(argv);
            } else {
                return;
            }
            if (command.isEmpty()) return;
            for (String arg : command) if (arg == null) return;
            if (blocked(command)) throw new IOException("Spore blocked a script or game launch");
        }

        private static String basename(String path) {
            if (path.length() >= 2 && path.startsWith("\"") && path.endsWith("\"")) {
                path = path.substring(1, path.length() - 1);
            }
            int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            return path.substring(slash + 1).toLowerCase(Locale.ROOT);
        }

        private static boolean blocked(List<String> args) {
            String program = basename(args.get(0));
            if (java.io.File.separatorChar == '\\' && (program.endsWith(".bat") || program.endsWith(".cmd"))) {
                return true; // Executable position on Windows, never a document argument.
            }
            if (args.size() < 2) return false;
            if (program.endsWith(".exe")) program = program.substring(0, program.length() - 4);
            if (program.equals("java") || program.equals("javaw")) return gameLaunch(args);
            String first = args.get(1);
            switch (program) {
                case "cmd":
                    int i = 1;
                    while (i < args.size() && ("/d".equalsIgnoreCase(args.get(i))
                            || "/s".equalsIgnoreCase(args.get(i)))) i++;
                    if (i >= args.size() || !("/c".equalsIgnoreCase(args.get(i))
                            || "/k".equalsIgnoreCase(args.get(i)))) return false;
                    if (++i < args.size() && "call".equalsIgnoreCase(args.get(i))) i++;
                    if (i == args.size()) return false;
                    String payload = args.get(i);
                    // A whole shell expression such as "notepad notes.bat" is ambiguous.
                    if (payload.indexOf(' ') >= 0 && !(payload.startsWith("\"") && payload.endsWith("\""))
                            && payload.indexOf(':') != 1) return false;
                    String script = basename(payload);
                    return script.endsWith(".bat") || script.endsWith(".cmd");
                case "powershell":
                case "pwsh":
                    for (int n = 1; n < args.size(); n++) {
                        switch (args.get(n).toLowerCase(Locale.ROOT)) {
                            case "-file": case "-command": case "-encodedcommand": case "-enc": case "-c":
                                return n + 1 < args.size();
                            case "-noprofile": case "-noninteractive": case "-nologo": case "-noexit":
                                continue;
                            case "-executionpolicy": case "-windowstyle":
                                n++;
                                continue;
                            default:
                                return args.get(n).toLowerCase(Locale.ROOT).endsWith(".ps1");
                        }
                    }
                    return false;
                case "sh": case "bash": case "dash": case "zsh": case "ksh":
                    if (first.equals("-c") || first.equals("-lc")) return args.size() > 2;
                    return !first.isEmpty() && !first.startsWith("-");
                case "python": case "python3": case "pythonw": case "py":
                    if (first.equals("-c")) return args.size() > 2;
                    return !first.startsWith("-") && first.toLowerCase(Locale.ROOT).endsWith(".py");
                case "node":
                    if (first.equals("-e") || first.equals("--eval")) return args.size() > 2;
                    String js = first.toLowerCase(Locale.ROOT);
                    return !js.startsWith("-") && (js.endsWith(".js") || js.endsWith(".mjs") || js.endsWith(".cjs"));
                case "wscript": case "cscript":
                    String file = first.toLowerCase(Locale.ROOT);
                    return file.endsWith(".vbs") || file.endsWith(".js") || file.endsWith(".wsf");
                default:
                    return false;
            }
        }

        private static boolean gameLaunch(List<String> args) {
            for (int i = 1; i < args.size(); i++) {
                String arg = args.get(i);
                // Parse only unambiguous launcher options. A tool's application arguments
                // (including a game class name or a jar filename) cannot select the main class.
                switch (arg) {
                    case "-cp": case "-classpath": case "--class-path": case "-p": case "--module-path":
                    case "--add-opens": case "--add-exports": case "--add-reads": case "--add-modules":
                    case "--patch-module": case "--upgrade-module-path": case "--limit-modules":
                        i++;
                        continue;
                    case "net.minecraft.client.main.Main": case "net.minecraft.server.Main":
                    case "net.minecraftforge.fml.server.ServerMain":
                        return true;
                    case "cpw.mods.bootstraplauncher.BootstrapLauncher": case "cpw.mods.modlauncher.Launcher":
                        for (int n = i + 1; n < args.size(); n++) {
                            String option = args.get(n);
                            String target;
                            if ("--launchTarget".equals(option) && n + 1 < args.size()) target = args.get(n + 1);
                            else if (option.startsWith("--launchTarget=")) target = option.substring("--launchTarget=".length());
                            else continue;
                            return "forgeclient".equals(target) || "forgeserver".equals(target)
                                    || "forgeclientdev".equals(target) || "forgeserverdev".equals(target);
                        }
                        return false;
                    default:
                        if (arg.startsWith("-D") || arg.startsWith("-X") || arg.startsWith("-javaagent:")
                                || arg.startsWith("-agentlib:") || arg.startsWith("-agentpath:")
                                || arg.equals("-server") || arg.equals("-ea") || arg.equals("-da")
                                || arg.startsWith("--class-path=") || arg.startsWith("--module-path=")
                                || arg.startsWith("--add-opens=") || arg.startsWith("--add-exports=")
                                || arg.startsWith("--add-reads=") || arg.startsWith("--add-modules=")
                                || arg.startsWith("--patch-module=") || arg.startsWith("--limit-modules=")) continue;
                        return false;
                }
            }
            return false;
        }
    }
}
