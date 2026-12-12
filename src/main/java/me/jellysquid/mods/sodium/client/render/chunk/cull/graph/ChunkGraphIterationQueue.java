package me.jellysquid.mods.sodium.client.render.chunk.cull.graph;

import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

public class ChunkGraphIterationQueue {
    private ChunkGraphNode[] nodes;

    private int pos;
    private int capacity;

    public ChunkGraphIterationQueue() {
        this(4096);
    }

    public ChunkGraphIterationQueue(int capacity) {
        this.nodes = new ChunkGraphNode[capacity];

        this.capacity = capacity;
    }

    public void add(ChunkGraphNode node) {
        int i = this.pos++;

        if (i == this.capacity) {
            this.resize();
        }

        this.nodes[i] = node;
    }

    private void resize() {
        this.capacity *= 2;

        this.nodes = Arrays.copyOf(this.nodes, this.capacity);
    }

    public ChunkGraphNode getNode(int i) {
        return this.nodes[i];
    }

    public void clear() {
        this.pos = 0;
    }

    public int size() {
        return this.pos;
    }

    public IntArrayList getOrderedIdList() {
        // Compatibility accessor. The culler collects only renderable IDs during BFS.
        IntArrayList ids = new IntArrayList(this.pos);
        for (int i = 0; i < this.pos; i++) {
            ids.add(this.nodes[i].getId());
        }
        return ids;
    }
}
