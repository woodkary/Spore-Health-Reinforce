package com.Harbinger.Spore.Core.agents.transformers;

import java.util.Set;

/** Read-only source of runtime client EntityRenderer / EntityRenderDispatcher classes. */
public interface IRendererSnapshotSource {
    Snapshot capture();

    record Snapshot(Set<Class<?>> classes, boolean populated) {
        public static final Snapshot EMPTY = new Snapshot(Set.of(), false);
    }
}
