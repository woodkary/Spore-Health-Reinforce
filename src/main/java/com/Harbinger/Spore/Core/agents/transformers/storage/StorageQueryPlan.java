package com.Harbinger.Spore.Core.agents.transformers.storage;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

import java.util.*;

/** Tracks result-list aliases and their lambda captures without loading classes or guessing lambda names. */
final class StorageQueryPlan implements Opcodes {
    private final Map<String, Set<Integer>> resultParameters = new HashMap<>();
    private final Set<String> roots = new HashSet<>();

    StorageQueryPlan(ClassNode owner, List<MethodNode> queries) {
        Map<String, MethodNode> methods = new HashMap<>();
        for (MethodNode method : owner.methods) methods.put(key(method), method);
        ArrayDeque<MethodNode> pending = new ArrayDeque<>();
        for (MethodNode query : queries) {
            roots.add(key(query));
            Set<Integer> parameters = resultParameters.computeIfAbsent(key(query), ignored -> new HashSet<>());
            int local = (query.access & ACC_STATIC) == 0 ? 1 : 0;
            for (Type argument : Type.getArgumentTypes(query.desc)) {
                if (argument.getDescriptor().equals("Ljava/util/List;")) parameters.add(local);
                local += argument.getSize();
            }
            pending.add(query);
        }
        Map<String, Set<Integer>> processed = new HashMap<>();
        while (!pending.isEmpty()) {
            MethodNode method = pending.removeFirst();
            Set<Integer> current = resultParameters.get(key(method));
            if (current.equals(processed.get(key(method)))) continue;
            processed.put(key(method), new HashSet<>(current));
            Analysis analysis = analyze(owner.name, method, current, roots.contains(key(method)));
            AbstractInsnNode[] instructions = method.instructions.toArray();
            for (int index = 0; index < instructions.length; index++) {
                if (!(instructions[index] instanceof InvokeDynamicInsnNode dynamic)) continue;
                Frame<SourceValue> frame = analysis.frames[index];
                if (frame == null) continue;
                Type[] captures = Type.getArgumentTypes(dynamic.desc);
                for (Object bootstrapArgument : dynamic.bsmArgs) {
                    if (!(bootstrapArgument instanceof Handle handle) || !handle.getOwner().equals(owner.name)) continue;
                    MethodNode host = methods.get(handle.getName() + handle.getDesc());
                    if (host == null) continue;
                    int local = 0;
                    for (int capture = 0; capture < captures.length; capture++) {
                        SourceValue source = frame.getStack(frame.getStackSize() - captures.length + capture);
                        if (intersects(source.insns, analysis.targets)) {
                            Set<Integer> hostParameters = resultParameters.computeIfAbsent(key(host), ignored -> new HashSet<>());
                            if (hostParameters.add(local)) pending.add(host);
                        }
                        // Lambda metafactory's captured arguments are the leading implementation
                        // arguments, including local 0 for a captured instance-method receiver.
                        local += captures[capture].getSize();
                    }
                }
            }
        }
    }

    boolean isHost(MethodNode method) { return resultParameters.containsKey(key(method)) && !roots.contains(key(method)); }

    Set<AbstractInsnNode> resultAdds(String owner, MethodNode method) {
        Set<Integer> parameters = resultParameters.get(key(method));
        if (parameters == null) return Set.of();
        Analysis analysis = analyze(owner, method, parameters, roots.contains(key(method)));
        Set<AbstractInsnNode> selected = Collections.newSetFromMap(new IdentityHashMap<>());
        AbstractInsnNode[] instructions = method.instructions.toArray();
        for (int index = 0; index < instructions.length; index++) {
            if (!(instructions[index] instanceof MethodInsnNode call) || !call.name.equals("add")
                    || !call.desc.equals("(Ljava/lang/Object;)Z") || call.getOpcode() == INVOKESTATIC) continue;
            Frame<SourceValue> frame = analysis.frames[index];
            if (frame != null && frame.getStackSize() >= 2
                    && intersects(frame.getStack(frame.getStackSize() - 2).insns, analysis.targets)) selected.add(call);
        }
        return selected;
    }

    private Analysis analyze(String owner, MethodNode method, Set<Integer> parameters, boolean includeReturnedList) {
        IdentityInterpreter interpreter = new IdentityInterpreter();
        try {
            Frame<SourceValue>[] frames = new Analyzer<>(interpreter).analyze(owner, method);
            Set<AbstractInsnNode> targets = Collections.newSetFromMap(new IdentityHashMap<>());
            for (int local : parameters) {
                AbstractInsnNode origin = interpreter.parameters.get(local);
                if (origin != null) targets.add(origin);
            }
            if (includeReturnedList && Type.getReturnType(method.desc).getDescriptor().equals("Ljava/util/List;")) {
                AbstractInsnNode[] instructions = method.instructions.toArray();
                for (int index = 0; index < instructions.length; index++) {
                    Frame<SourceValue> frame = frames[index];
                    if (instructions[index].getOpcode() == ARETURN && frame != null)
                        targets.addAll(frame.getStack(frame.getStackSize() - 1).insns);
                }
            }
            return new Analysis(frames, targets);
        } catch (AnalyzerException failure) {
            throw new IllegalStateException("Cannot identify entity-query result lists: " + owner + "." + key(method), failure);
        }
    }

    private boolean intersects(Set<AbstractInsnNode> sources, Set<AbstractInsnNode> targets) {
        for (AbstractInsnNode source : sources) if (targets.contains(source)) return true;
        return false;
    }

    private String key(MethodNode method) { return method.name + method.desc; }
    private record Analysis(Frame<SourceValue>[] frames, Set<AbstractInsnNode> targets) {}

    /** Copies, local stores and checkcasts retain the identity of a collection's producer. */
    private static final class IdentityInterpreter extends SourceInterpreter {
        private final Map<Integer, AbstractInsnNode> parameters = new HashMap<>();
        IdentityInterpreter() { super(ASM9); }
        @Override public SourceValue newParameterValue(boolean instanceMethod, int local, Type type) {
            AbstractInsnNode identity = parameters.computeIfAbsent(local, index -> new VarInsnNode(ALOAD, index));
            return new SourceValue(type.getSize(), identity);
        }
        @Override public SourceValue copyOperation(AbstractInsnNode instruction, SourceValue value) { return value; }
        @Override public SourceValue unaryOperation(AbstractInsnNode instruction, SourceValue value) {
            return instruction.getOpcode() == CHECKCAST ? value : super.unaryOperation(instruction, value);
        }
    }
}
