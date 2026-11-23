# Memory, allocation and GC plan

Date: 2026-11-23. Follows the draw-call investigation and the modern
renderer alignment plan (`plan-2026-11-21-modern-renderer-alignment.md`).

Status vocabulary: implemented / partially implemented / parsed only /
compiled only / unverified / verified <date> / DEAD <what was refuted>.

## Evidence

- Nsight after per-section command merging: 211 multi-draw calls, 6,566
  indirect commands, GPU 0.46 ms; total frame 2.9 ms at rest (343 fps).
- `[FRAME]` at rest: render 0.89, draw setup 0.47, present 0.62, other 1.09.
- `[HITCH]` during load/rotation: frames of 20-32 ms with every measured phase
  at 0.00 and `other` at 20-32 ms; `gc.log` shows 10-79 ms G1 pauses in the
  same seconds.
- Direct allocation measured by the profiler: +40-152 MiB per 5 s during load,
  ~4 KB per rebuilt pass after the mesh pool.
- 2026-11-23 direct-pool run (32 RD, sorting on): after the young GC at
  21:52:10 the JVM held 8,560 live direct buffers totalling 465 MiB; the peak
  before that GC was 12,163 buffers / 503 MiB. The 3,603 buffers / 38 MiB
  reclaimed are sort-copy garbage; the surviving 8,560 / 465 MiB are the
  retained translucency copies plus the 64 MiB mesh pool. Heap used moved
  between 1.7 and 4.1 GiB of 9.15 GiB committed.
- Young GC in the same run: 16 pauses, max 75.3 ms during load, 20.6 ms at
  21:52:10 - exactly the `[HITCH] other=22.41 ms` of that second. The 21:51:47
  hitch was `present=14.96 ms`, not GC.
- The translucency sort scan is gated by camera *translation* > 1 block
  (`checkTranslucencyCameraMoved`); rotation alone does not schedule sorts.
- Instrument bug found and fixed 2026-11-23: `[FRAME] build` passed one extra
  literal `4` for the three spike placeholders, shifting every later field.
  The printed `heap=` was really `spike20`, `directPool=<heapUsed>/<count>`,
  `mappedPool=<directMiB>/<mappedCount>`. Lines from the old build must not be
  read literally.
- Fixed-probe run 2026-11-23 22:01-22:04 (`launcher.log`): heap used
  1,253-5,672 MiB; direct pool 7,313-9,542 buffers / 427-492 MiB; mapped 0.
  Builds peaked at 8,356 per 5 s with `direct=+72.81 MiB`; at rest the frame
  was 2.70 ms. Two 28-29 ms hitches were GL stalls (`pass=21.7`, `gl=20.7`),
  not GC.
- Young GC in that run: 17 pauses, max 84.5 ms during load. Live heap after
  GC grew 18 -> 137 -> 448 -> 671 -> 1,068 -> 1,322 -> 1,505 -> 1,754 MiB as
  the world loaded, while Eden was resized from 2.6 to 4.4 GiB. The pauses are
  dominated by promoting the loaded world, not by mesh temporaries; the direct
  pool contributes only 38-65 MiB of garbage per cycle.
- Launcher heap is ~8.8 GB committed (`-Xms`, `AlwaysPreTouch`); this plan does
  not change JVM flags.

## Goal

Reduce retained native/heap memory and allocation rate so G1 pauses become
smaller/fewer, without changing the Oculus shader seam and without relying on
JVM tuning.

## Non-goals

- No JVM flag changes, no `-Xmn`, no GC algorithm switch.
- No framebuffer, colortex, shadow-map or texture-ownership changes (Oculus).
- No indexed terrain / compact vertex format (paired Oculus change, separate).
- No LOD or impostors.

## Constraints

- Keep zero `bindTexture` calls in the render package; atlas on unit 0,
  lightmap on unit 1.
- Keep `begin(BlockRenderPass)`, `setupDrawBatches`,
  `addIndirectDrawCall(IIII)` and the shadow list-swap fields intact.
- A buffer returned to the pool must not be referenced by a render list, a
  pending upload or a retained translucency copy.

## Phases

### Phase 1 — scope draw merging to the solid pass (implemented 2026-11-23)

`merge_chunk_draw_commands` currently merges all four passes. Overdraw from
merged cutout/mipped (discard disables early-Z) and translucent (blending)
costs more than the saved commands: GPU 0.33 -> 0.46 ms overall. Merge is now
applied only to `SOLID`; other passes keep the face mask.

Acceptance: `[DRAW COUNT]` shows solid at ~1 command/section and the other
passes unchanged; Nsight GPU time returns near 0.33-0.38 ms; no visual change.

### Phase 2 — allocation audit (next)

Run JFR for one load and one rotation segment:

```
-XX:StartFlightRecording=duration=120s,filename=relictium.jfr,settings=profile
```

Read `jdk.ObjectAllocationSample` / `jdk.ObjectAllocationOutsideTLAB` grouped by
class. Do not change pools or limits before this; the current profiler counts
only mesh/scratch/sort bytes.

### Phase 3 — remove per-cull allocations

Known small allocations per dirty frame: one `Vec3d` per cull, one
`IntArrayList.wrap`, one `ChunkCameraContext` per pass, one `ChunkRenderList`
iterator per pass. Batch them into reusable fields; expected GC effect is small,
but it removes noise from the JFR picture.

### Phase 4 — translucency buffer ownership

With `translucency_sorting=true` every visible translucent section retains a
CPU copy, and each sort creates a new copy. Old copies are currently left to
GC. Measured 2026-11-23: the retained set is ~8.5k buffers / 465 MiB after a
young GC; a sort cycle adds buffers acquired from `MeshBufferPool`, and the
replaced graphics state's `translucencyData` is dropped without `release`, so
it only becomes Cleaner garbage (3.6k buffers / 38 MiB reclaimed by one young
GC). Plan:

- When a graphics state is replaced, move its old `translucencyData` to a
  deferred release queue.
- Drain that queue at a safe point **after** the next cull has reset the render
  lists and before uploads start, so no list or pending upload can reference
  the buffer.
- Return buffers to `MeshBufferPool`; never release the buffer currently owned
  by a sort task or by the shadow list swap.
- Coordinate with Oculus: the shadow pass swaps `chunkRenderLists`; do not
  release buffers reachable from the swapped list.

Acceptance: heap/direct retained bytes drop on a translucent-heavy scene with
sorting on; sorting order and glass/water appearance unchanged; no
use-after-release under shaders on/off.

### Phase 5 — stop the O(S) translucency scan

`ChunkRenderManager.iterateChunks` scans all `renders` (67,600) on every
position move when sorting is on. Schedule sorts from `addChunk` (visible
sections only). This touches the branch guarded by Oculus's `canRebuild()`
redirect for the shadow pass, so it must be a paired change and verified with
shaders on and off.

Acceptance: no full-table scan on movement; same set of sorted sections;
shadow list unchanged.

### Phase 6 — worker scratch and pool budgets

Only if JFR shows them: cap/shrink `VertexBufferBuilder` high-water marks per
worker and review the 64 MiB mesh-pool cap versus observed reuse. Do not lower
blindly; the pool is the main defence against direct churn.

## Measurement protocol

For every phase: same scene, F3 closed, one stationary window, one load, one
rotation. Record `[FRAME]` render/setup/present/other, `[QUEUE]`, gc.log pause
count and max, Nsight sub-draws and GPU sum. A change that lowers allocation but
not pause count is still valid; a change that lowers commands but raises GPU
time is not automatically good.
