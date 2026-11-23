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
GC. Plan:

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
