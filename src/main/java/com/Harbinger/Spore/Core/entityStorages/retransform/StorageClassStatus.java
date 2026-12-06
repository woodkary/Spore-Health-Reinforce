package com.Harbinger.Spore.Core.entityStorages.retransform;

/** No Class, ClassLoader, or Throwable is retained by a long-lived status value. */
public record StorageClassStatus(State state, int attempts, int patchedMethods, long retryAfterNanos,
                                 String detail) {
    public enum State { TRANSFORMED, NO_APPLICABLE_METHODS, RETRY, UNAVAILABLE }
    public boolean complete() { return state == State.TRANSFORMED || state == State.NO_APPLICABLE_METHODS; }
}
