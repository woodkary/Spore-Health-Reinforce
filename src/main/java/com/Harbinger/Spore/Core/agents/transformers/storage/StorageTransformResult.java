package com.Harbinger.Spore.Core.agents.transformers.storage;

/** An accepted JVM submission is not proof of a match: retain both patch and confirmation counts. */
public record StorageTransformResult(byte[] bytes, int patchedMethods, int confirmedMethods) {
    public boolean matched() { return patchedMethods > 0 || confirmedMethods > 0; }
}
