package com.Harbinger.Spore.Core.utils.RenderKlasses.renderCalls;

import com.Harbinger.Spore.Core.utils.StackTraceUtil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;

public final class RestrictedConcurrentLinkedQueue<T> extends ConcurrentLinkedQueue<T> implements SporeQueue<T> {
    @Override
    public boolean add(T t) {
        if(StackTraceUtil.isBadModName(t.getClass().getName())){
            return false;
        }
        return super.add(t);
    }

    @Override
    public boolean offer(T t) {
        if(StackTraceUtil.isBadModName(t.getClass().getName())){
            return false;
        }
        return super.offer(t);
    }

    @Override
    public boolean addAll(Collection<? extends T> c) {
        Collection<T> filtered=new ArrayList<>();
        for (T t : c) {
            if(StackTraceUtil.isBadModName(t.getClass().getName())){
                continue;
            }
            filtered.add(t);
        }
        return super.addAll(filtered);
    }

    @Override
    public boolean ade(T element) {
        return super.add(element);
    }

    @Override
    public boolean offes(T element) {
        return super.offer(element);
    }

    @Override
    public boolean adeAlm(Collection<? extends T> c) {
        return super.addAll(c);
    }
}
