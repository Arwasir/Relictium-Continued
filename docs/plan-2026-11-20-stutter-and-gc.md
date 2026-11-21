# Stutter, camera-move cull cost, and GC churn

Date: 2026-11-20. Evidence: `launcher_no_iris.log` (sessions 19:33 Iris,
19:39 and 19:55 no-Iris), `relictium-options.json`, launcher JVM flags.

Status vocabulary: implemented / partially implemented / parsed only /
compiled only / unverified / verified <date> / DEAD <what was refuted>.

## Measured (2026-11-20, RD32, 6 mods, no shader pack)

| Scene | avg | other | cull | update | render |
| --- | ---: | ---: | ---: | ---: | ---: |
| Sky, stationary | 1.38-1.57 ms | 1.27-1.44 | 0.00 | 0.00-0.01 | 0.09 |
| Terrain, stationary | 2.5-3.1 ms | 1.9-2.3 | 0.00 | 0.05-0.08 | 0.55-0.78 |
| Terrain, moving | 5.7-8.4 ms | 2.2-3.2 | 2.4-3.8 | 2.4-4.7 | 0.6-1.1 |

- The 750 fps ceiling is `other` (tick + `Display.update` + F3 HUD + vanilla
  non-terrain render). Terrain render is 0.09 ms looking at sky, so the
  renderer is not the limiter there.
- Camera movement costs 2.4-3.8 ms of cull, split roughly evenly between
  `search` (BFS) and `add` (four pass lists + entity lists rebuilt per cull).
- `ChunkGraphIterationQueue` and `ChunkRenderList` reuse arrays; per-cull
  allocation is one `Vec3d` and one `IntArrayList.wrap`. Allocation is not
  the movement cost.
- Stationary spike maxima per 5 s window: 3.1-5.6 ms (no stutter) in most
  windows, 13-19 ms in several, 22.6 / 35.8 / 58.9 ms in three. A single
  `[FRAME]` report line cannot explain a distribution where most windows
  have no spike. **DEAD 2026-11-20:** "the 5 s report line is the spike".
- Direct allocation churn from `ChunkBuildBuffers.createMesh`: 10-20 MiB per
  5 s window at rest, 127-354 MiB per 5 s while loading. This is allocation
  volume, not live memory.
- JVM: G1, `-XX:MaxGCPauseMillis=50`, young gen 30-50% of 8.8 GB,
  `MaxTenuringThreshold=1`, `SurvivorRatio=32`, no GC logging.

## Slice 1 result — verified 2026-11-20 (run 20:48:51–20:54:08)

`tick` and `present` are now measured, and the answer is neither.

| Scene | avg | tick | present | other | render | cull |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Sky, quiet (20:53:17) | 1.14 ms (877 fps) | 0.03 | 0.15 | 0.88 | 0.06 | 0.00 |
| Sky, quiet (20:53:12) | 1.45 ms | 0.05 | 0.19 | 1.10 | 0.07 | 0.01 |
| Terrain, quiet | 2.5-3.0 ms | 0.05-0.08 | 0.2-0.3 | 1.2-1.9 | 0.4-0.5 | 0.00 |
| Moving | 5.1-8.3 ms | 0.2-0.3 | 0.3-0.5 | 1.3-2.1 | 0.5-1.2 | 2.0-3.8 |

The ~750-870 fps ceiling is **inside `renderWorld` but outside the terrain
passes**: 0.88-1.4 ms of sky/clouds/entities/particles/hand/HUD. `present` is
only 0.15-0.37 ms and `tick` 0.02-0.1 ms when quiet, so neither the swap nor
the client tick is the limiter.

Spikes cluster in chunk-loading bursts, not in quiet play:

| Window end | builds/5 s | direct | frames >=4 / >=10 / >=20 ms |
| --- | ---: | ---: | --- |
| 20:53:17 | 59 | 1.6 MiB | 2 / 0 / 0 |
| 20:53:32 | 3,923 | 131 MiB | 328 / 13 / 87 |
| 20:53:47 | 7,186 | 86 MiB | 618 / 46 / 4 |
| 20:53:57 | 7,127 | 116 MiB | 886 / 4 / 1 |

GC logging (same run): 765 stop events, average 1.4 ms, max 87.2 ms, only
**12 pauses >= 20 ms** in 5.5 minutes (46 / 87 / 49 / 24 / 25 / 75 / 23 / 22 /
33 / 65 / 79 / 34 ms). GC is real but cannot account for 52-87 hitched frames
per window by itself; it is a minority contributor. The rest of the hitch
coincides with peak mesh-build volume, when 4 workers + the integrated server
compete for an 8-core 2.1 GHz CPU and the render thread is descheduled.
`uploads` stays 0.06-0.26 ms average in those windows, so the upload loop is
not the blocker. `tick` does spike to 1.3-5.4 ms in the same windows.

Open attribution: per-frame phase breakdown of the hitch frames themselves.
Next probe: when a frame is >= 20 ms, print that frame's tick/update/cull/
render/upload/present/other once (bounded, max 1-2 lines per 5 s window).


## Slice 2 — mesh-buffer pool (implemented 2026-11-20, compiled only)

`MeshBufferPool` returns direct buffers to a bounded pool (64 buffers / 64 MiB).
`ChunkBuildBuffers.createMesh` acquires from it, `ChunkMeshData.getVertexDataSize`
uses `remaining()` instead of `capacity()`, and both backends return the buffer
after upload when the pass does not keep a CPU copy. Translucent buffers stay
retained exactly as before, so the sort path's ownership is unchanged; the
translucency sort task also acquires its snapshot from the pool and uses the
buffer's remaining length instead of capacity.

Not yet done / to verify:
- Old retained translucent buffers are not returned when replaced; that churn
  remains while `translucency_sorting` is on.
- Buffers dropped because a build result is discarded are not recovered (safe,
  just not pooled).
- Check shaders off/on, both backends, and sorting on/off for visual
  correctness; `direct` should drop to near zero in quiet play and shrink by
  roughly the non-translucent share during loading.


## Slice 3 — cull on movement (not started)

Options, in order: (a) fuse pass-list building into the traversal
(Embeddium `VisibleChunkCollector` shape) to remove the `add` half;
(b) async cull with non-blocking consumption (modern Sodium
`RenderSectionManager.prepareRenderTrees` / `consumeCullTaskResults`).

Constraint: Oculus's shadow pass assumes `updateChunks` completed
synchronously on the render thread (`iris$swapVisibilityState`, forced
`dirty`, shadow-only cull). Any async design must give the shadow pass its own
result or keep it synchronous. Do not change `ChunkFaceFlags` translucent
masking, region order, or the `setupDrawBatches` targets.

Acceptance: ordered section IDs and draw order identical to the synchronous
cull for stationary, rotation, travel, load/unload, and both main and shadow
lists; p95/p99 frame time on movement improves, not only the mean.
