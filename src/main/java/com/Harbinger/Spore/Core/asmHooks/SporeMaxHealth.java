package com.Harbinger.Spore.Core.asmHooks;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;

import java.util.UUID;

/** The host's base and the last accepted addition for each SRP health modifier. */
public final class SporeMaxHealth {
    private static final UUID PHASE = UUID.fromString("a1b2c3d4-5e6f-7a8b-9c0d-1e2f3a4b5c6d");
    private static final UUID FULL_HIVEMIND = UUID.fromString("f2345678-9abc-def0-1234-56789abcdef0");
    private final IFloatEntry base;
    // An absent modifier can be inherited from a newly linked part. An explicit zero wins.
    private final Double phase;
    private final Double fullHivemind;
    private final boolean fromServer;

    SporeMaxHealth(float base, Double phase, Double fullHivemind) {
        this(base, phase, fullHivemind, false);
    }

    private SporeMaxHealth(float base, Double phase, Double fullHivemind, boolean fromServer) {
        this.base = FloatEntry.INSTANCE.newInstance(base);
        this.phase = phase;
        this.fullHivemind = fullHivemind;
        this.fromServer = fromServer;
    }

    float base() {
        return base.getFloatValue();
    }

    float effective() {
        return (float) (base() + (phase == null ? 0.0D : phase) + (fullHivemind == null ? 0.0D : fullHivemind));
    }

    SporeMaxHealth withBase(float value) {
        return fromServer || value == base() ? this : new SporeMaxHealth(value, phase, fullHivemind);
    }

    static boolean accepts(AttributeModifier modifier) {
        return modifier.getOperation() == AttributeModifier.Operation.ADDITION
                && (PHASE.equals(modifier.getId()) || FULL_HIVEMIND.equals(modifier.getId()));
    }

    SporeMaxHealth withModifier(AttributeModifier modifier) {
        if (fromServer || modifier.getOperation() != AttributeModifier.Operation.ADDITION) {
            return this;
        }
        double amount = modifier.getAmount();
        if (PHASE.equals(modifier.getId()) && (phase == null || phase != amount)) {
            return new SporeMaxHealth(base(), amount, fullHivemind);
        }
        if (FULL_HIVEMIND.equals(modifier.getId()) && (fullHivemind == null || fullHivemind != amount)) {
            return new SporeMaxHealth(base(), phase, amount);
        }
        return this;
    }

    SporeMaxHealth asServerSnapshot() {
        return new SporeMaxHealth(base(), phase, fullHivemind, true);
    }

    boolean hasLocalBonuses() {
        return !fromServer && (phase != null || fullHivemind != null);
    }

    SporeMaxHealth inheritMissing(SporeMaxHealth part) {
        boolean inheritPhase = phase == null && part.phase != null;
        boolean inheritFullHivemind = fullHivemind == null && part.fullHivemind != null;
        if (fromServer || (!inheritPhase && !inheritFullHivemind)) {
            return this;
        }
        return new SporeMaxHealth(base(), inheritPhase ? part.phase : phase,
                inheritFullHivemind ? part.fullHivemind : fullHivemind);
    }

    static SporeMaxHealth fromAttribute(AttributeInstance instance) {
        float base = (float) instance.getBaseValue();
        return new SporeMaxHealth(base > 0.0f ? base : 1.0f,
                addition(instance.getModifier(PHASE)), addition(instance.getModifier(FULL_HIVEMIND)));
    }

    private static Double addition(AttributeModifier modifier) {
        return modifier != null && modifier.getOperation() == AttributeModifier.Operation.ADDITION
                ? modifier.getAmount() : null;
    }

    public CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        tag.putFloat("Base", base());
        if (phase != null) tag.putDouble("Phase", phase);
        if (fullHivemind != null) tag.putDouble("FullHivemind", fullHivemind);
        return tag;
    }

    public static SporeMaxHealth load(CompoundTag tag) {
        return new SporeMaxHealth(tag.getFloat("Base"),
                tag.contains("Phase", Tag.TAG_ANY_NUMERIC) ? tag.getDouble("Phase") : null,
                tag.contains("FullHivemind", Tag.TAG_ANY_NUMERIC) ? tag.getDouble("FullHivemind") : null);
    }
}
