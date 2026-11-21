package me.jellysquid.mods.sodium.common.util.collections;

import java.util.Deque;
import java.util.Iterator;

public class DequeDrain<T> implements Iterator<T> {
    private final Deque<T> deque;
    private final int limit;

    private int drained;

    public DequeDrain(Deque<T> deque) {
        this(deque, Integer.MAX_VALUE);
    }

    public DequeDrain(Deque<T> deque, int limit) {
        this.deque = deque;
        this.limit = limit;
    }

    @Override
    public boolean hasNext() {
        return this.drained < this.limit && !this.deque.isEmpty();
    }

    @Override
    public T next() {
        this.drained++;

        return this.deque.remove();
    }
}
