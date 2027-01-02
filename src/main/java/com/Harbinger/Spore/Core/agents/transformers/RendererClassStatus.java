package com.Harbinger.Spore.Core.agents.transformers;

/** No Class, ClassLoader, or Throwable is retained by a long-lived status value. */
public record RendererClassStatus(State state, int attempts, long retryAfterNanos, String detail) {
    public enum State { TRANSFORMED, RETRY, UNAVAILABLE }

    public boolean complete() {
        return state == State.TRANSFORMED;
    }
}
