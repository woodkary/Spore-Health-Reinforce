package com.Harbinger.Spore.Core.entityStorages;

/** Explicit cleanup access; normal entity queries must use the filtered map API. */
public interface ISporeEntityIndex {
    Object sporeRawGet(int id);
}
