package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;

/** Hidden singleton holder for the client EntityRenderer background scanner (never copied into hidden impl). */
public final class ClientEntityRendererScannerHolder {
    public static final IClientEntityRendererScanner INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IClientEntityRendererScanner.class,
            ClientEntityRendererRetransformWorker.class
    );

    private ClientEntityRendererScannerHolder() {
    }
}
