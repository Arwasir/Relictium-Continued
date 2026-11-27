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

## Finding 1 - scheduler queue type, stale entries and the shadow pass (P0)

The queues were changed from `ObjectArrayFIFOQueue` to
`ObjectHeapPriorityQueue` for near-first ordering. Oculus's
`MixinChunkRenderManager` shadows `importantRebuildQueue` and `rebuildQueue` as
`ObjectArrayFIFOQueue` and redirects their `reset()` field accesses for the
shadow pass. With the heap type those injections cannot apply: this is a hard
seam break, not just a perf regression. The heap also costs O(log n) per
enqueue; `update()` rebuilds the queues from the visible list every frame, so
the 2,099 `addChunk` samples are one heap insertion per dirty visible section
per frame, not duplicates (`scheduleRebuild` already suppresses re-enqueueing
of an already-dirty section, and `reset()` clears the queues each main pass).

The sort queue has two additional problems:

- `createSortTask` calls `cancelRebuildTask`; a stale sort entry dequeued after
  a block update can clear `needsRebuild` and cancel a required rebuild;
- `reset()` clears the sort queue. Oculus's shadow pass calls `update()` before
  the main pass and its redirects only preserve the two rebuild queues, so the
  sorts queued by the previous main pass are discarded every frame while
  shadows are rendered.

Fix (implemented in this slice):

- restore `ObjectArrayFIFOQueue` for both rebuild queues and the sort queue;
  remove the distance comparator and `queueDistance` writes (FIFO order is the
  culler's visible-list order, which is already roughly near-first);
- validate entries when dequeued: `needsRebuild`/`canRebuild` for rebuilds,
  `needsSort && !needsRebuild && canRebuild` for sorts;
- make the sort queue persistent: do not clear it in `reset()`; add a
  `sortQueued` flag on `ChunkRenderContainer` so a section is queued once, and
  clear it on dequeue.

Acceptance: `[QUEUE]` reflects unique entries; `[FRAME] update/cull add` drops
during load; Oculus's `MixinChunkRenderManager` applies and the shadow pass
still preserves rebuilds; with shaders on, translucency sorts survive the
shadow pass.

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

## Oculus seam constraints per slice

These are load-bearing and must be re-checked in every slice:

- Finding 1: `importantRebuildQueue`/`rebuildQueue` stay
  `ObjectArrayFIFOQueue`; `reset()` keeps calling `clear()` on those two fields
  so Oculus's field redirects match; `updateChunks()` stays cancellable at HEAD
  for the shadow pass; `addChunk` keeps at least one `render.canRebuild()` call
  for Oculus's redirect.
- Finding 2: `BlockRenderer.renderModel` signature stays unchanged (Oculus
  injects at HEAD); `renderQuad` keeps the `ColorABGR.mul(int, float)` call
  (Oculus redirects it for separate AO).
- Finding 3: `ChunkRenderRebuildTask.performBuild` signature stays; keep the
  call sites for `ChunkBuildBuffers.setRenderOffset(III)`,
  `BlockRenderer.renderModel(...)`, `FluidRenderer.render(...)` and
  `Block.hasTileEntity(IBlockState)` - the block_id mixin uses `require = 1` on
  all of them. Hoisting the model/extended state around the layer loop is only
  safe while those calls remain and `performBuild`'s parameters do not change.
- Finding 4: `ChunkGraphCuller.computeVisible` and `isSectionVisible`
  signatures and the main/shadow frame split stay; Oculus's debug mixin injects
  at `computeVisible` RETURN and `ShadowRenderer` relies on the frame marking.
- Finding 5: `WorldSlice.getBrightness` stays (MixinFlatLightPipeline);
  `GameRendererContext` matrix method signatures stay.
- Never touch `begin(BlockRenderPass)`, `setupDrawBatches`,
  `addIndirectDrawCall(IIII)`, `createRegionTessellation`, the shadow
  list-swap fields, or add a `bindTexture` call in the render package.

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

## Verification run 2026-11-25 21:43 (no Oculus, FIFO queues)

- Loaded jar: 1,338,075 B (`86c5bc6`). No Oculus/Iris, no shaderpack, no
  `MixinApplyError`; only Ely.by auth timeouts in the log.
- Load burst: `[QUEUE] rebuild` peaked at 21,225 on FIFO enqueue; builds reached
  6,763 per 5 s with `direct=+62.5 MiB`; drained to `rebuild=106 sort=60` by
  21:48:27.
- The persistent sort queue is observable: `sort=60` while `busy=2`. The old
  build cleared this queue every `reset()`.
- Frames: 2.1-2.5 ms at rest (about 400-470 fps), 5.0-7.0 ms during
  load/movement. `cull add` was 1.78-1.92 ms in the same range as the old build,
  so the FIFO gain is not visible in wall-clock without a JFR comparison.
- Hitches: 12-20 ms `other` (young GC), 20.2 ms integrated tick, one 23.06 ms
  frame with `update=17.91` but `cull=4.35`. `gc.log` has a 12.9 ms young pause
  at 21:48:21, so the remainder is GC inside the measured update, not task
  preparation. Every 20-23 ms hitch in this run matches a 12-18 ms GC pause;
  load-time pauses reached 68.8 ms.
- Direct pool: 5,776-8,318 buffers / 296-394 MiB; heap 1.95-3.36 GiB.

## Adaptive translucency sort scheduling (2026-11-26)

Current: `checkTranslucencyCameraMoved` triggers at >1 block (3D), scans all
`renders` (67,600) and schedules visible translucent sections within
`translucencyBlockRenderDistance` (96 blocks at RD >= 24). The sort radius is the
relevant scale, not the full 512-block view: 1 block at 96 blocks is ~0.6 deg /
~15 px, at 10 blocks it is ~5.7 deg. A fixed 1-block threshold is too aggressive
for the far half of the sort radius and fine for the near half.

Design:

- store `lastSortX/Y/Z` per `ChunkRenderContainer`; threshold =
  `clamp(distanceToSection * 0.05, 1.0, 8.0)` (relative 5%, min 1 block, max 8;
  configurable).
- schedule from `addChunk` (visible sections only); remove the O(67,600) scan and
  the global `hasCameraMovedTranslucent` flag.
- keep the persistent sort queue + `sortQueued`; after a rebuild the translucent
  mesh is already sorted at build time, so mark `lastSort` to the build camera.
- `translucencySortDistance` config (default 96, range 32-96).
- expected: near sections still sort at ~1 block; 40-block sections at 2;
  96-block at ~4.8; no scan; fewer direct copies.
- Oculus seam unchanged; `gbuffers_water` receives the same sorted buffer.
- test: JFR movement vs stationary; `[QUEUE] sort`, `[FRAME] update/cull`,
  direct bytes; glass/water rig with thresholds 1/2/4/8.

## Prior art: how modern mods avoid 67k sorting (2026-11-26)

### Sodium (`I:\MINECRAFT_MODS\sodium`)

- `translucent_sorting\TranslucentGeometryCollector` classifies each section
  during meshing into `SortType`: `NONE`, `STATIC_NORMAL_RELATIVE`,
  `STATIC_TOPO`, `DYNAMIC`. Static sections are sorted once; they get no
  movement trigger.
- `trigger\SortTriggering` + `trigger\GFNITriggers`: global interval trees of
  translucent **face planes**, bucketed by normal. `CameraMovement(start, end)`;
  `NormalList.processMovement` dot-products the movement with the normal and
  queries only the crossed distance interval (`NormalList:81-100`). Cost is
  O(crossed planes), not O(67,600).
- Dynamic sorts run on the worker: `ChunkBuilderSortingTask` calls
  `sorter.writeIndexBuffer`; `DefaultChunkRenderer:256-277` draws a sorted
  **index buffer** per geometry set, no vertex copy.
- `SodiumWorldRenderer:326-328` selects
  `SortBehavior.DYNAMIC_DEFER_NEARBY_ZERO_FRAMES` (nearby priority, zero-frame
  defer) for normal play.

### Embeddium (`I:\MINECRAFT_MODS\embeddium`)

- `TranslucentQuadAnalyzer` levels: `NONE` (all quads on one plane, no sort),
  `STATIC` (one sort at meshing), `DYNAMIC` (on camera movement).
  `SortState.requiresDynamicSorting()`.
- `ChunkBufferSorter.sort(indexBuffer, sortState, x, y, z)` sorts an **index
  buffer**; static uses a fake camera offset along the shared normal. No vertex
  copy.
- `Embeddium.canApplyTranslucencySorting()` is false when Nvidium is enabled
  (`ShaderModBridge.isNvidiumEnabled`); Nvidium replaces the terrain renderer.

### Nvidium

GPU-driven mesh-shader terrain (NV mesh shaders), indirect draws and GPU
culling; no CPU section sort. Not portable to 1.12/LWJGL 2 and not compatible
with the Oculus XHFP/patched-shader seam; the alignment plan already rejects
GPU-driven/meshlets/Nvidium.

### Implications for Relictium

1. Classify sections at build into NONE/STATIC/DYNAMIC; sort static once. This
   alone removes most glass/water re-sorts (coplanar sections never re-sort).
2. Remove the 67k scan; schedule from visible sections (already planned).
3. For DYNAMIC sections, replace the 1-block threshold with plane-crossing
   triggers (Sodium GFNI) or a per-section adaptive threshold as the first step.
4. Index-buffer sorting instead of vertex copies is the long-term fix; it
   changes the draw path (`addIndirectDrawCall`/`glMultiDrawElementsIndirect`)
   and must be coordinated with Oculus (R-10).

## Implementation 2026-11-26 - classification slice (`compiled only`)

- New `TranslucencySortLevel` (`NONE`/`STATIC`/`DYNAMIC`).
- `ChunkBufferSorter.classify` reads the facing slices: `UNASSIGNED` or
  non-parallel facings -> `DYNAMIC`; all parallel and coplanar -> `NONE`;
  parallel with different plane offsets -> `STATIC`.
- `ChunkBuildBuffers.createMesh` sorts only `STATIC`/`DYNAMIC`; `NONE` keeps the
  mesher order (order does not matter for coplanar quads).
- The level travels through `ChunkMeshData` -> `ChunkRenderData` ->
  `ChunkRenderContainer`.
- Multidraw/oneshot retain the CPU translucent copy only for `DYNAMIC`;
  `NONE`/`STATIC` release the upload buffer immediately.
- `ChunkRenderManager` no longer scans all 67,600 renders. Sorts are scheduled
  from `addChunk` for visible `DYNAMIC` sections, with a per-section movement
  threshold (`translucency_sort_threshold`, default 4 blocks) and the existing
  persistent queue/`sortQueued` dedup.
- Oculus seam untouched: no draw-path, attribute, indirect-command or mixin
  target changes.
- Status: `compiled only`; needs an in-client run with glass/water, shaders
  off/on, and an Oculus shadow-pass check. Next: plane-crossing triggers for
  `DYNAMIC`, then index-buffer sorting with Oculus (R-10).

## Run 2026-11-26 21:53 (classification build, Oculus) - `verified 2026-11-26` from logs

- Jar 1,341,673 B; run 21:47:29-21:54. Complementary loaded at 21:47:41 and
  the terrain used XHFP/Iris until 21:48:44; at 21:48:44 the log says
  `Shaders are disabled because enableShaders is set to false in
  oculus.properties` / `[CHAT] Shaders disabled!`, with no re-enable after.
  From then on `[TERRAIN FEED]` is `override=null`, `HFPModelVertexType`,
  `extended=false`.
- **`[SHADOW] be=18` is a stale instrument, not a running shadow pass.**
  The line prints `ShadowRenderer.visibleBlockEntities.size()`
  (`MixinLevelRenderer:279-281`), a static candidate list filled by
  `MixinSodiumWorldRenderer:97`. At 21:48:44 the log shows
  `Destroying pipeline` -> `Creating pipeline`; the recreated
  `FixedFunctionWorldRenderingPipeline.renderShadows` is a stub
  (`FixedFunctionWorldRenderingPipeline:41-43`), so the list stays frozen at
  its last Deferred value. The actual rendered count is
  `ShadowRenderer.renderedShadowBlockEntities` (`ShadowRenderer:116,1229`),
  exposed only through F3 (`:1511-1512`). `[SHADOW]` must not be used to
  claim block entities were drawn or that the shadow pass ran. `[SHADOW]` is
  equally not evidence for `shadowBlockEntities` being ignored: the gate is
  at `ShadowRenderer:1417-1418` and the pack sets it false.
  `[CHUNKGRAPH]` shadow visible=910 / main visible=2017. Parser warnings:
  `BIOME_NETHER_WASTES` etc. and `block.10516`.
- Before the disable, three `[TERRAIN FB] ... viewport=0,0,2048,2048
  gbufSize=2560x1372 ... err=1282` lines at 21:48:35; no GL error after the
  disable. The probe reads `err` at `DeferredWorldRenderingPipeline:2090`
  before its own readbacks, so this is a transition-time GL error, not a
  steady-state one.
- `[FRAME]`: 4.10-4.80 ms; render 0.92-1.12, draw setup 0.72-0.87, present
  0.35-0.44, other 2.71-3.07.
- `[FRAME] build`: `directPool=2040buf/191.32MiB` **constant** over the run
  (`n=0`, `direct=+0.00`). The old build held 926-1008 MiB; the drop follows from
  retaining CPU copies only for `DYNAMIC`. The earlier "Oculus debug readback"
  attribution for that growth is now suspect: most of it was retained
  translucent copies, not probes.
- `[QUEUE]`: max_sort=37 (was 44), 0 at rest; max_rebuild=21949 at load. No
  67,600 scan (`update`/`cull` at rest 0.09/0.00).
- Hitches: 33 ms startup / 344 ms max, `other=27.5` at load (GC), and
  `present=8.2/15.1` at 21:51:42 (present stalls, not chunk work).
- Comparison (same table as above): no Oculus 2.11 ms; Oculus shaders off
  6.40 ms; Oculus shaders on with XHFP override 12.55 ms; this run 4.33-4.80 ms
  **without the shader terrain override**, so it is not a full shader-terrain
  measurement. The remaining gap vs no Oculus is `other` + present; the shadow
  pass is not part of it after 21:48:44 (stub pipeline). `[SHADOW-ENTITY-CTX]`
  still runs every frame in the fixed-function path (`MixinLevelRenderer:207-265`)
  and is the next candidate for the `other` gap, not the chunk path.

Next diagnostics: fix the `[SHADOW]` probe to print the actual
`renderedShadowBlockEntities` and the pipeline class; reset the static
`visibleBlockEntities` on pipeline teardown; then re-measure fixed-function
Oculus against no Oculus with the corrected instrument. The shadow/composite
spans remain unmeasured.

## Run 2026-11-26 22:16 (no Oculus, classification build) - `verified 2026-11-26` from log

- Deployed jar was still the classification build, 1 341 673 B (21:37). The
  Oculus jar was absent; FML warned `This world was saved with mod oculus which
  appears to be missing`. `relictium-options.json` has
  `translucency_sorting=true`, `translucency_sort_threshold=4.0`, and no
  `translucency_static_classification` key, so the classification build ran with
  its default `true`.
- `[FRAME]` at rest 2.74-3.00 ms; during movement 6.40-7.65 ms. `[QUEUE]`
  max_sort=7; at rest 0. `directPool` 191.32 -> 218.00 MiB during load, then
  flat.
- The glass chamber is still wrong **without Oculus**. This is the same
  classification/threshold defect: `STATIC`/`NONE` sections are not re-sorted
  under 4 blocks, so their order is stale. Oculus is not involved.
- Hotfix 1 341 899 B was deployed at 22:20 with backup
  `.bak-20261126-2220`; the running client (PID 9484) still has the old jar
  loaded. Restart required before judging the fix. The hotfix forces all
  translucent sections to `DYNAMIC` and the threshold to 1 block when
  `translucency_static_classification=false`.
- Settled view at 22:24-22:25 (same run): 2.56-2.74 ms; render 0.53-0.59,
  draw setup 0.35-0.40, present 0.25-0.27, `other=1.63-1.71`. The 25.11
  no-Oculus baseline was 2.11 ms with render 0.58, setup 0.40, present 0.30,
  `other=0.99`. The chunk path matches; the delta is entirely `other`
  (+0.65 ms). `[HITCH]` shows `other=13-17 ms` and heap grows
  2.3->4.5 GiB, so GC is the leading hypothesis, not proven; `[QUEUE]`
  max_sort=7 and 0 at rest. The hotfix is not loaded in this run.

## Verification 2026-11-26 22:29 (hotfix, no Oculus) - `verified 2026-11-26`

- Run started 22:28:54, PID 11072, `relictium-1.2.0.jar` 1 341 899 B
  (SHA-256 `56B567E5...`). Oculus absent. The user reports glass is correct
  and FPS is much better.
- `[FRAME]`: 2.30-2.98 ms at rest (`render=0.49-0.74`, `draw setup=0.32-0.52`,
  `present=0.26-0.37`, `other=1.46-1.71`). HUD 230 fps during motion; the
  frame graph has startup/present spikes, not steady-state.
- `[QUEUE]`: max_sort=24 (was 7 on the classification build), 0 at rest;
  max_rebuild=12431 at load. This proves all-`DYNAMIC` sorting is active and
  only runs on movement.
- `[FRAME] build`: `directPool=5579buf/317.25MiB` constant. The expected
  increase from 221 MiB is the retained CPU copy for every `DYNAMIC`
  translucent section; it is not a leak (`direct=+0.00` at rest).
- Hitches: 22:29:54-22:31:56 include `pass=22.55/gl=21.65`,
  `present=40.04`, `update=27.24`; these are startup/present/GC, not the
  per-frame sort queue (which is 0 at rest). No `ERROR`, `Exception`,
  `MixinApplyError` or GL errors.
- Status: `verified 2026-11-26` for the hotfix (glass order + sort activity +
  no errors). Remaining performance work: plane-crossing triggers for `DYNAMIC`
  to avoid sorting every translucent section on movement, then index-buffer
  sorting with Oculus (R-10).

## Static sort 2026-11-26 22:46 - `compiled only`, deployed

- Embeddium-style static sort ported: `STATIC` sections are sorted once at build
  with a canonical camera on the shared normal (`ChunkBufferSorter.sortStaticFormat`,
  `getStaticDistanceHFP/SFP`), not with the real camera. The order is invariant
  under camera movement along the normal, so `STATIC` needs no runtime sort and no
  retained CPU copy.
- `NONE` has no retained copy and no sort. `DYNAMIC` keeps the existing
  retained copy and 1-block re-sort. `ChunkRenderContainer.rebuildableForTranslucents`
  stays `level == DYNAMIC`, so static sections never enter the sort queue.
- Defaults: `translucencyStaticClassification=true`; the manager forces the
  dynamic movement threshold to 1 block (the config 4.0 is clamped for
  correctness).
- Build: `clean compileJava reobfJar` SUCCESS; jar 1,343,590 B, SHA-256
  `249BB8C47F07074E7BE0297E56E4EC6C1038CD46E78F3EC0CA695ED47C4F2449`;
  deployed `.bak-20261126-2252`. The running client (PID 11072) started
  before the deploy and still has the old jar loaded.
- Status: `compiled only` until a client run with glass, shaders off, no
  Oculus. Acceptance: glass correct; `[QUEUE] sort` only for `DYNAMIC`; movement
  frame closer to rest; `directPool` below 317 MiB. If static order is wrong,
  revert `translucencyStaticClassification` to false before any further change.

## Run 2026-11-26 23:06 (static-sort jar, option still off) - `verified 2026-11-26` from log

- Run 23:06:13, PID 36700, `relictium-1.2.0.jar` 1,343,590 B (static-sort
  build). The screenshots show 444 fps in one view and 269 fps after a small
  camera turn.
- **Static sort was not active**: `relictium-options.json` contains
  `"translucency_static_classification": false` (saved by the previous
  hotfix run), which overrides the new default `true`. The manager therefore
  still ran all-`DYNAMIC`.
- `[FRAME]`: 2.19-2.41 ms at rest; 2.60-3.28 ms in motion; max 39 ms.
  `[QUEUE]` max_sort=31; `directPool=6133buf/314.53 MiB` const. Hitches are
  present/GC (`present=37.04/28.10`, `other=18.79/21.01`), no errors.
- The environment denied writing `G:\...\config\relictium-options.json`
  (`permission.rejected`), so the flag must be changed manually:
  `"translucency_static_classification": true` and
  `"translucency_sort_threshold": 1.0`. Restart required.
- Do not judge the static-sort slice from this run: it is still the
  all-`DYNAMIC` baseline. After the manual config change, expect
  `max_sort` to fall, `directPool` below 314 MiB, and the movement frame
  closer to rest.

## Run 2026-11-27 21:00 (static sort active) - `verified 2026-11-27`

- `relictium-options.json`: `translucency_static_classification=true`,
  `translucency_sort_threshold=1.0`. Glass is correct; no Oculus.
- Static sort works: `directPool` fell from 314.53 to **143.59 MiB**
  (`2743buf`), and `[QUEUE]` is `sort=0` at rest. `sortMax=24` appears only
  once, at 20:59:16, together with `rebuild=130` during a load burst; steady
  motion has `sort=0`.
- `[FRAME]`: 2.26-2.36 ms at rest; 2.86-2.95 ms in steady motion. The stable
  delta is render 0.59->0.84 and draw setup 0.39->0.57, not the sort queue.
  This is the legitimate cost of more visible chunks.
- The perceived x2 is a **spike**, not the average: `[HITCH]` at 21:00:07
  `present=45.83`, 20:59:49 `other=24.77`, 20:58:13 `other=47.40`,
  20:58:22 `update=33.11 (cull=30.36)`, 20:59:35 `update=32.10 (cull=31.32)`,
  20:58:14 `uploads=22.88`. `[FRAME] max` reaches 57.84/49.65/39.23 ms.
  No errors.
- **The user's 440 -> 160 fps comparison is a real instantaneous stall, not
  the 1.3x 5-second average.** The 160 fps screenshot aligns with the
  `21:00:07` frame: `frame=49.65ms`, `present=45.83`, `update=0.28`,
  `render=1.18`, `other=2.36`. The 444 fps side is a ~2.2-2.3 ms frame around
  `21:00:31`. The `[FRAME]` line at `21:00:11` reports `avg=2.93ms max=49.65ms`;
  the average hides the stall. Do not use `[FRAME] avg` as the HUD FPS.
- The `present` stalls are separate from chunk work. `20:59:49` has
  `other=24.77` and a heap drop `3622->1897 MiB` (GC), while `21:00:07` has
  `present=45.83` with no heap drop; `21:06:51/59` repeat `present=30.16/29.95`.
  A GC log/JFR correlation is required before calling all of them GC.
- **JFR evidence (2026-11-27 21:16:03-21:18:03,
  `motion-20261127.jfr`):** GC pauses align with the `other` hitches:
  `21:16:49.896` 16.694 ms -> `[HITCH] other=20.59`;
  `21:17:16.533` 14.977 ms + remark 11.957 ms -> `[HITCH] other=32.88`;
  `21:17:54.180` 13.584 ms -> `[HITCH] other=19.03`. This confirms GC as a
  real contributor to the 20-33 ms stalls. The 45.83 ms `present` event at
  `21:00:07` is outside this recording and is not yet attributed.
- **JFR second recording (`motion-20261127-b.jfr`, 21:23:04-21:26:04):**
  GC pauses `21:24:20` 8.716 ms, `21:24:48` 17.382 ms, `21:25:25`
  22.015 ms. `GCHeapSummary` shows 5.4-5.5 GB before -> 1.3-1.5 GB after;
  the live set is ~1.3 GB and ~4 GB is garbage. `jcmd GC.class_histogram`
  top live classes: `byte[]` 246.7 MB, `long[]` 99.5 MB, `Object[]` 48.7 MB,
  `HashMap`/`Node`/Guava maps together ~70 MB; `ChunkRenderContainer` 5.9 MB,
  `ChunkGraphNode` 4.9 MB. This is allocation churn, not a leak.
- GC hitches: `21:24:48 pass=19.17 (draw setup=18.73)` coincides with the
  17.382 ms GC; `21:24:56 other=17.26` and `21:25:18 present=18.23` do **not**
  match a GC event. The 45.83 ms `present` at 21:00 is also not correlated
  with GC. `21:25:24 update=26.56 (cull=26.43)` is a separate cull spike.
- Conclusion: sorting/rebuilds are no longer the motion bottleneck. Next
  targets, in order: (1) reduce allocation/GC churn (proven by JFR, no JVM
  tuning) and budget the `update/cull` spikes; (2) investigate the
  `present`/GPU stalls separately (18/45 ms, no GC correlation); (3) only
  then defer/index-buffer the remaining `DYNAMIC` sorts. Do not revert
  static sort: it is verified.

## Hotfix 2026-11-26 - classification opt-in

- The shader-on run at 21:59 (the pack was BSL v10.1.8 at that point, not
  Complementary) had `[TERRAIN FEED] pass=TRANSLUCENT override=IrisChunkProgram
  XHFP extended=true`, `[QUEUE] max_sort=94`, and no GL errors after 21:54. The
  user reports the glass chamber as a flat blue overlay.
- `translucency_static_classification` is now **false** by default: all
  translucent sections are `DYNAMIC` again, and the movement threshold is
  forced to 1 block when the classification is off. The modern
  NONE/STATIC split remains opt-in for testing, not the default.
- Status: `compiled only`; deploy pending the running client. Test the same
  glass chamber with Complementary and BSL. If BSL alone is wrong, the next
  suspect is the material ID map: plain `glass` is absent from the pack's
  `block.properties`, and `[MATID]` currently logs only water (blockId=32000).
