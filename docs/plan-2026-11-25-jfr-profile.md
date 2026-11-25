# JFR profile and renderer hot-path plan

Date: 2026-11-25. Follows `plan-2026-11-23-memory-allocation-gc.md`.

Recording: `relictium-zulu.jfr`, JFR 2.0, Java 8u462 (Zulu), 240 s, start
20:45:18 local. The world loads at ~20:45:22, so the window covers load plus
play. Allocation events are throttled/sampled by `settings=profile`; use them
for relative attribution, not absolute totals.

Status vocabulary: implemented / partially implemented / parsed only /
compiled only / unverified / verified <date> / DEAD <what was refuted>.

## Allocation result

Outside-TLAB sample (7,073 events, 900 MiB sampled):

| Class / site | Sampled |
| --- | ---: |
| `int[]` from `TextureUtil` (texture stitching) | 576 MiB |
| `byte[]` from JOrbis/Jogg sound decode | ~250 MiB |
| `BufferedOutputStream` / `ByteArrayOutputStream` | 11 MiB |
| Relictium-owned, total | **5 MiB** |

The only Relictium-owned large allocation is the graph map rehash inside
`ChunkGraphCuller.onSectionLoaded` (4.3 MiB, 7 events). In-TLAB sample is
26 MiB, dominated by chunk packets, NBT, sound and file IO; Relictium-owned is
1.1 MiB (`ClonedChunkSection.init` 0.2 MiB, sorter scratch 0.1 MiB, biome cache
0.1 MiB, graph grow 0.3 MiB).

Conclusion: the young-GC pressure measured on 2026-11-23 is vanilla world
load, chunk IO and sound/texture setup, not the Relictium build path. The
direct-buffer pool (~430 MiB retained) remains a separate native-memory item;
its churn is 38-65 MiB per GC.

## CPU result

29,022 execution samples: 15,496 on the four chunk-build workers (53%),
8,331 on the client thread (29%), 4,359 on the server thread (15%).

Client thread, load window:

| Samples | Site |
| ---: | --- |
| 2,099 | `ChunkRenderManager.addChunk` line 230 (`rebuildQueue.enqueue`) |
| 2,003 | `ChunkGraphCuller.computeVisible` line 53 (BFS) |
| 620 | `ChunkRenderManager.iterateChunks` line 204 |
| 529 | `ChunkGraphIterationQueue.getOrderedIdList` line 56 |
| 244 | `ChunkRenderList.add` |
| 112 | `ObjectHeaps.upHeap` |
| 104 | `MultidrawChunkRenderBackend.setupDrawBatches` |

Workers:

| Samples | Site |
| ---: | --- |
| 3,579 | `EnumMap.isValidKey` <- `SimpleBakedModel.getQuads` <- `PerspectiveMapWrapper` (per block, per face) |
| 2,281 | `Block.shouldSideBeRendered` <- `renderModel` line 73 (per block, per face) |
| 1,075 | `BlockStatePaletteLinear.get/put` (section copy) |
| 806 | `BlockRenderer.renderModel` |
| 778 | `WorldSlice.copyBlocks` |
| 566 | `BiomeColorCache.calculateColor` |
| 471 | `ChunkRenderRebuildTask` line 123 (`ForgeHooksClient.setRenderLayer` loop) |
| 435 | `BlockRenderer.renderQuad` |
| 359 | `ThreadLocalMap.set` (render-layer thread-local and/or sorter scratch) |
| 345 | `WorldUtil.toFluidBlock` |
| 325 | `Block.shouldSideBeRendered` default path |
| 318 | `StateImplementation.isOpaqueCube`/related |
| 301 | `AoFaceData.initLightData` |
| 300 | `BitSet.ensureCapacity` (client-side buffer-builder sort mixin) |
| 273 | `BlockRenderPassManager.getRenderPassId` (`Reference2IntArrayMap`) |

## Finding 1 - duplicate rebuild/sort queue entries (P0, bug)

`ChunkRenderManager.addChunk` enqueues a section while `needsRebuild` is true.
`needsRebuild` is only cleared when the task is created
(`createRebuildTask` -> `cancelRebuildTask`), so every frame a section that is
still waiting in the queue is enqueued again. `updateChunks` (lines 558-585)
dequeues without checking `needsRebuild`/`needsSort`, so stale duplicates are
built or sorted again; `filterChunkBuilds` only discards the extra upload
after the work is done. The sort path has the same defect, plus a race:
`createSortTask` calls `cancelRebuildTask`, so a stale sort entry dequeued
after a block update can clear `needsRebuild` and cancel a required rebuild.

The 2,099 client samples in `rebuildQueue.enqueue`, the 17k `[QUEUE] rebuild`
backlog and the 8,356 builds per 5 s are consistent with this.

Fix (smallest):
- In `updateChunks`, validate after dequeue:
  - rebuild: skip when `!render.needsRebuild() || !render.canRebuild()`;
  - sort: skip when `!render.needsSort() || render.needsRebuild() || !render.canRebuild()`.
- Add `rebuildQueued`/`sortQueued` flags on `ChunkRenderContainer` and set/clear
  them on enqueue/dequeue so the priority queue never holds the same section
  twice. This also keeps `queueDistance` stable while the object is in the heap.
- Do not change the Oculus seam: no method signature, pass order or shadow-list
  field changes.

Acceptance: `[QUEUE] rebuild` equals the number of distinct dirty sections;
`[FRAME] build n` drops for the same scene; `[FRAME] update/cull add` drops;
JFR `addChunk` samples disappear.

## Finding 2 - per-face model fetch and virtual side check (P0, workers)

`BlockRenderer.renderModel` (lines 64-78) fetches `model.getQuads` for every
face **before** checking visibility, then calls `state.shouldSideBeRendered`
per face. The vanilla default resolves the neighbour state twice
(`pos.offset(side)` allocates), calls the virtual `doesSideBlockRendering`, and
lands in `SimpleBakedModel.faceQuads` (`EnumMap.get`). That is ~35% of worker
samples during load.

Fix (with a fallback for modded blocks):
- Check visibility first; fetch `getQuads` only for visible faces.
- Fast path: neighbour `isOpaqueCube()` -> face hidden; otherwise call the
  vanilla hook. This matches the default `doesSideBlockRendering` semantics;
  keep the hook for non-full/transparent neighbours and verify with the pack.
- Avoid `BlockPos.offset` allocations: neighbour coordinates from
  `WorldSlice`/mutable pos, and precomputed `int[]` direction offsets.
- Vanilla resets the same seed for every face; the first `nextLong()` is
  therefore identical. Compute it once instead of six resets (preserves
  weighted-model behaviour).
- Cache per state (worker-local): `IBakedModel` from `getModelForState`, render
  layer mask, `isOpaqueCube`, light value, block id. Do not cache
  `getQuads` unless the model is known to ignore `rand` (weighted models must
  keep their variant selection).

## Finding 3 - layer loop does redundant work (P1, workers)

`ChunkRenderRebuildTask` lines 118-142 loop all four `BlockRenderLayer`s per
block and, inside the loop, call `getModelForState`, `getExtendedState`,
`WorldUtil.toFluidBlock` and `ForgeHooksClient.setRenderLayer`. The model and
extended state are layer-independent; `toFluidBlock` is also computed twice
per block (lines 127 and 137). Only the buffer and the render layer differ per
pass.

Fix: compute the layer mask once per state (cached), hoist model/extended
state/fluid lookup out of the layer loop, set the render layer only for layers
in the mask, and reuse the result. This removes up to 3 redundant model
lookups and 2 fluid lookups per block. `Block.canRenderInLayer` (230 samples)
is included in the cached mask.

`BlockRenderPassManager.getRenderPassId` should use an `int[4]` indexed by
`BlockRenderLayer.ordinal()` instead of `Reference2IntArrayMap.getInt`.

## Finding 4 - cull and list construction (P1, client)

`ChunkGraphCuller.computeVisible` is the BFS itself (2,003 samples); the
iteration queue and `ChunkRenderList` reuse arrays, but `getOrderedIdList` is a
wrapped view and the client loop over it is attributed to the wrap call.
`ChunkRenderList` starts at 1024 entries and resizes with `Arrays.copyOf` for a
32-RD visible set; pre-size it. `BitSet.ensureCapacity` is the client-side
buffer-builder sort mixin, not the culler.

Fix:
- Pre-size `ChunkRenderList` and the iteration queue for the expected visible
  set (32 RD -> ~16k) so they stop copying during load.
- Pre-size the graph `Long2ObjectOpenHashMap` for the graph size; this removes
  the 4.3 MiB rehash and its allocation spikes in `onSectionLoaded`.
- Schedule translucency sorts from the visible list instead of scanning all
  `renders` on every movement frame (currently O(67,600)); this touches the
  branch Oculus redirects for the shadow pass, so it is a paired change.
- Skip the BFS when neither the frustum/camera nor the graph changed. This
  must not alter the shadow list swap.

## Finding 5 - small allocations and math (P1/P2)

- `HashLightDataCache` line 20: `new BlockPos(x, y, z).toLong()` per light
  lookup. Replace with the packed long expression (x<<38 | z<<12 | y) used by
  `BlockPos.toLong()`; no allocation, no call.
- `BiomeColorCache.calculateColor`: `new BlockPos` per column; reuse a mutable
  pos. The resolver (3x3 biome blend) is the real cost; cache at the biome-cell
  level only if measurements justify the risk.
- `GameRendererContext.getModelViewProjectionMatrix`: two `Matrix4f`
  allocations per call; reuse static scratch matrices (`set` + `mul` + `get`).
- `ChunkRenderContainer.getRenderOrigin`: precompute the `BlockPos` once per
  container instead of allocating per rebuild/sort task.
- `ChunkRenderList.iterator`: two anonymous iterators per pass per frame;
  reuse reset-able iterators if the backend contract allows it.
- `MixinBufferBuilder` allocates a `BitSet` per sort; reuse a per-thread
  scratch (client-side, low priority).

## Not worth changing

- Texture/sound/chunk-IO allocations: vanilla, 97% of sampled bytes; the GC
  pauses are load-driven and cannot be removed from the Relictium side.
- Direct-buffer pool ~430 MiB: retained translucency copies by design with
  `translucency_sorting=true`; Phase 4 only trims churn.
- JVM flags: off limits per project rules.

## Order

1. Queue dedup + dequeue validation (Finding 1) - smallest diff, largest
   measured client/worker win; covers the correctness race.
2. Face visibility reorder + opaque-neighbour fast path + per-state caches
   (Finding 2) - largest worker win; verify modded blocks with the pack.
3. Layer-loop hoisting and pass-id array (Finding 3).
4. Cull/list pre-sizing and graph-map pre-size (Finding 4).
5. Small math/allocation fixes (Finding 5).

Each slice: build, deploy, one 240 s JFR run plus `[FRAME]`/`[QUEUE]`;
compare sample counts and build counts, not wall-clock impressions.
