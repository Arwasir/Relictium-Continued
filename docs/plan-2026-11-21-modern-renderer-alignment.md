# Aligning Relictium with modern Sodium — feasibility and plan

Date: 2026-11-21. Sources read directly: Relictium working tree; modern
Sodium `I:\MINECRAFT_MODS\sodium`; Embeddium `I:\MINECRAFT_MODS\embeddium`;
Oculus/Iris 1.12_ and Iris 1.16.5 reference. Web citations marked where
verified by the research session.

Status vocabulary: implemented / partially implemented / parsed only /
compiled only / unverified / verified <date> / DEAD <what was refuted>.

## 0. Compatibility contract (non-negotiable)

Relictium is the terrain renderer under Oculus. Every phase below must preserve:

- `ChunkRenderShaderBackend` seam: `createShaders` / `begin(BlockRenderPass)` /
  `end` / `delete` / `getVertexType` delegation to `IShaderPipeline`.
- Attribute locations and names consumed by Oculus: POSITION 0, COLOR 1,
  TEX_COORD 2, LIGHT_COORD 3, MODEL_OFFSET 4, NORMAL 5, TANGENT 6,
  MID_TEX_COORD 7, BLOCK_ID 8, MID_BLOCK 9; `u_TextureScale = 1/32768`.
- `XHFPModelVertexType` 44-byte layout while shaders are active; HFP/SFP when
  they are not.
- The exact mixin targets Oculus uses: `setupDrawBatches`,
  `ChunkDrawCallBatcher.addIndirectDrawCall(IIII)`,
  `createRegionTessellation`, `begin(BlockRenderPass)` HEAD.
- Shadow list swap fields: `chunkRenderLists`, `tickableChunks`,
  `visibleBlockEntities`, `visibleChunkCount`, `dirty`, plus the world
  renderer's camera cache.
- Vanilla-facing APIs used by OptiFine/Oculus resource-pack features and by
  mods: `BakedQuad`, `BufferBuilder`, `Tessellator`,
  `BlockModelRenderer`, `RenderItem`, `TextureAtlasSprite`, `RenderGlobal`,
  `ParticleManager`. Terrain work must not replace or reimplement these.
- Custom geometry (TESR, item models, modded baked models, CTM/CIT/emissive
  packs) keeps going through the vanilla immediate-mode path that Oculus
  patches per draw. No batching change may merge across texture/program
  boundaries.

## 1. Feasibility summary

| Modern Sodium feature | Port to 1.12.2 Relictium | Seam impact | Verdict |
| --- | --- | --- | --- |
| Async cull (`RenderSectionManager:117,263`) | yes | shadow pass needs a synchronous result or second slot | **do first** |
| Cull-tree reuse / temporal reuse (`:290`) | partial: Relictium already skips cull when camera is still; reuse while moving requires async result | none if lists are immutable | do with async cull |
| Per-region render lists (`ChunkRenderList:17-30`) | yes, but `chunkRenderLists` type is swapped by Oculus | **coordinate** (type change) | phase 2 |
| Cached MultiDrawBatch per region/pass (`RenderRegion:161`, `DefaultChunkRenderer:80`) | yes | Oculus debug redirect must keep seeing `addIndirectDrawCall`; command cache can be internal | phase 2 |
| Indexed terrain draws + index-buffer translucency (`DefaultChunkRenderer:260/285`, `SortType`) | yes technically (GL 3.x is exposed) | draw method and sorting change; attributes stay identical; Oculus `[MDRAW]`/`addIndirectDrawCall` redirect breaks unless updated | phase 4, paired |
| Compact 20-byte vertex (`CompactChunkVertex`) | technically | **breaks XHFP/Oculus attribute contract** | reject |
| Build task priorities (`DeferredTaskList`, LongHeapPriorityQueue) | yes | none | phase 3 |
| Mapped staging uploads | yes on GL 4.4 compat | none | optional |
| GPU-driven terrain / Nvidium / meshlets | not viable | destroys the seam | reject |
| Entity/particle batching (ImmediatelyFast-style) | yes, behind flag | must keep Tessellator formats and per-draw program selection | phase 5 |

## 2. Phases

### Phase 0 — stabilize what is deployed (blocking)

- Fix the `nextPowerOfTwo(1) == 0` crash in `ChunkBufferSorter` (done in this
  build).
- Verify in client: shaders on/off, translucency sorting on/off, particle
  allocation fix, `entity=` probe with items in view.
- Commit the working tree only after a clean session; 18 files are dirty.
- Resolve the JVM pause question in parallel (Stage 1 flags, `gc.log`).

### Phase 1 — async cull + temporal reuse (seam-safe)

- Add `CullTask` running `ChunkGraphCuller.computeVisible` on one worker with
  an immutable camera/frustum/frame snapshot; produce per-pass ID arrays.
- Double-buffer results; the render thread consumes the newest completed
  result and never waits. Never publish a list that is being written.
- Reuse the previous result when the camera section and frustum are unchanged
  and the graph is not dirty. Relictium already skips the cull entirely when
  the camera is still; this phase targets *moving* frames.
- Shadow pass: run its cull synchronously in the same frame (small lists), or
  give it a dedicated result slot. Do not let `iris$swapVisibilityState` swap
  in a list that the worker still owns.

Acceptance: ordered section IDs and draw order identical to the synchronous
cull for stationary, rotation, travel, load/unload, spectator and missing-root
cases; cull time on the render thread ≤0.5 ms while moving; shadow correct
with a pack; no change to `chunkRenderLists` field types yet.

### Phase 2 — list model + cached draw batches

- Introduce per-region lists with section arrays and geometry/sprite/entity
  maps (modern Sodium shape) behind an adapter; keep
  `chunkRenderLists` as the Oculus-visible type until the paired change.
- Cache indirect command buffers per region/pass; invalidate on section
  add/remove, arena resize, pass change and translucent sort.
- Model offsets are camera-relative today, so the uniform buffer is rebuilt
  when the camera moves; cache commands at least, and cache uniforms only for
  a stationary camera. A future paired change can move to region-base +
  section-local offsets, but that changes `iris_ModelOffset` semantics.

Acceptance: stationary `draw setup` halves; moving frames unchanged;
Oculus `[MDRAW]` counts and ordering unchanged.

### Phase 3 — build task model

Status: **partially implemented 2026-11-21** — `ChunkRenderManager` now uses
`ObjectHeapPriorityQueue` for important rebuilds, normal rebuilds and sorts,
ordered by squared XZ distance captured at queue time (`queueDistance` on
`ChunkRenderContainer`). This matches the task-scoring idea in Sodium 0.9's
async cull PR. Still missing: initial-build promotion, per-frame scoring by
pending time/type/frustum, and starvation control.

- Replace FIFO admission with distance/visibility priority: initial builds
  first, then near rebuilds, then sorts; bounded per frame; cancellation on
  section unload; no starvation of far visible sections.
- Keep the `LinkedTransferQueue` + atomic size.

Acceptance: near chunks appear sooner; queue latency p95 down; no regression in
load completeness time.

### Phase 4 — indexed terrain + real translucency (paired with Oculus)

- Generate an index buffer per section (shared index buffer of max size) and
  switch the multidraw to elements-indirect. Attributes do not change.
- Sort translucent quads by index (topological/static where possible, dynamic
  otherwise), keep per-facing masks; drop the `ChunkFaceFlags.ALL` workaround.
- Oculus coordination: `[MDRAW]`/`addIndirectDrawCall` redirect must move to
  the indexed variant; `begin(BlockRenderPass)` arity and shader bindings stay.
  Publish the new method signature and update both jars in one step.

Acceptance: layered glass correct with culling enabled, no all-faces hack;
shadow and shader paths unchanged in appearance; draw counts unchanged or
lower.

### Phase 5 — entity/particle batching (seam-sensitive, behind a flag)

- ImmediatelyFast-style accumulation of immediate-mode entity/particle draws
  per format+texture, flushed when the boundary changes or at pass end.
- Keep `BufferBuilder` formats and per-draw program selection; test with
  Oculus + Complementary (Iris selects programs per draw), and with
  OptiFine-style CTM/emissive packs for item models.
- Items specifically: shadow-off A/B first, then state caching and a fast
  block-shadow path (Embeddium shape).

Acceptance: 30-item pile cost drops measurably; no visual regression in
items, particles, nametags, outlines, or shader-pack particles.

### Phase 6 — optional / rejected

- Mapped staging uploads: optional, no seam impact.
- Compact 20-byte vertex: rejected (attribute contract).
- GPU-driven terrain, meshlets, Nanite-style clusters, Nvidium: rejected for
  this fork; they replace the draw path Oculus owns.
- Weighted blended OIT: only as a shaders-off experiment; Iris owns blending
  and composite in the pack path.

## 3. Newest techniques to watch (not yet scheduled)

- Modern Sodium BSP/topological translucency sorting and shared index buffers
  (read in the local tree; the paper-level references are the OIT list:
  McGuire & Bavoil 2013, McGuire & Mara 2016, Enderton 2010, Münstermann 2018,
  all web-verified earlier).
- ImmediatelyFast batching, AcceleratedRendering GPU transform (GL 4.6,
  Iris-compatible claim), Entity Culling async line-of-sight, CLab GPU
  occlusion queries (READMEs were opened; numbers mostly unverified).
- 2022-2026 terrain papers (GPU-driven, virtual geometry, HZB) remain
  unverified in this workspace; they are research input only, not a roadmap
  item, because the seam forbids replacing the chunk draw path.

## 4. Order and gates

1. Phase 0 verify + commit.
2. JVM Stage 1 measurement.
3. Phase 1 (async cull) — independent of Oculus.
4. Phase 3 (task priorities) — independent, small.
5. Phase 2 (lists/batches) — adapter first, type change only with Oculus.
6. Phase 4 (indexed + translucency) — requires a paired Oculus change.
7. Phase 5 (entity/particle batching) — requires pack testing.

Each phase ships with: before/after `[FRAME]` numbers, ordered-ID parity where
lists change, shaders off/on, and a rollback jar.

## 5. Verified upstream findings (2026-11-21, GitHub/Crossref)

These were read this session and confirm or constrain the phases above.

- **Sodium 0.9.0, PR #2887 "Asynchronous Graph Culling"** — octree render
  lists, occlusion culler on a separate thread, BFS variants, and task
  scheduling scored by pending-time / distance / type / frustum, with a
  synchronous cull fallback on teleports. This is exactly Phase 1 plus the
  Phase 3 scoring model; adopt both.
- **Sodium 0.4.11 "Render Pass Consolidation"** (+15–30 %, CPU draw merge).
  Portable only if pass→program mapping consumed by Oculus is preserved;
  evaluate after Phase 2, not before.
- **Sodium 0.5.0** meshing 40–60 % faster and allocation rate −80 %; **0.5.1**
  VRAM −20 % and faster occlusion culling. Meshing/allocation work is
  CPU-side and safe; our mesh-buffer pool and queue work is the same class of
  change.
- **Sodium 0.3.1** persistently mapped staging buffers (GL 4.4+ /
  `ARB_buffer_storage`). Fits the optional upload phase; no shader impact.
- **Sodium 0.8.12 / 0.9.2** — uniform binding for particles, new terrain
  buffer allocation, "fast quad encoder" for entity-format buffers. The last
  one must not be ported as a format change: `MODEL_VERTEX_XHFP` and its
  offsets are the Oculus contract.
- **Embeddium 21.x** — translucency sorting rewrite, immediate-mode
  optimization, more tasks per background thread per frame. Critically, its
  README states the entity-rendering optimization has **no effect when
  Iris/Oculus is installed**. Treat entity batching as a shaders-off path
  unless proven otherwise in this port.
- **Paper-level (DOI verified, contents not read):** Aokana, GPU-driven voxel
  rendering, PACMCGIT 2025, 10.1145/3728299; two-pass HZB occlusion for
  dynamic voxel scenes, CGIP 2025, 10.1109/cgip66596.2025.00009;
  End-to-End Compressed Meshlet Rendering, CGF 2024, 10.1111/cgf.15002;
  Indirect Draw vs Engine-Managed Batch Submission, JKMS 2026,
  10.9717/kmms.2026.29.8.1220; Vertex Chunk-Based Object Culling, Electronics
  2023, 10.3390/electronics12122601; Sparse Voxels Rasterization, CVPR 2025,
  10.1109/cvpr52734.2025.01509. No peer-reviewed Nanite measurements found.
  All of these require compute/indirect draws and therefore remain research
  input, not roadmap items.
- **Entity/particle projects:** ImmediatelyFast (batches immediate-mode
  draws; measured 16→60 FPS with 1000 cows), AcceleratedRendering (GL 4.6
  compute transform, Iris-compatible claim), Entity Culling (async
  line-of-sight), CLab (GPU occlusion queries — portable on GL 2.1 compat and
  a lower-risk alternative to async raycasts), AsyncParticles (GPU particle
  transform/culling).

## 6. Paper analysis (2026-11-21)

Full texts read where reachable; abstracts verified via OpenAlex/arXiv.

| Paper | Verified content | Verdict for this fork |
| --- | --- | --- |
| Aokana, PACMCGIT 2025 (10.1145/3728299) | Shallow SVDAG voxel streaming, GPU-driven Hi-Z + visibility buffer; 2–4× faster, up to 9× less memory; **transparent voxels unsupported**; RTX 3060Ti | **Reject** for the chunk path. Not the Oculus draw model; transparent-voxel gap is exactly our case |
| TPOC, CGIP 2025 (10.1109/cgip66596.2025.00009) | Abstract only: two-pass HZB culling for dynamic voxel scenes, +90 % vs none, +42 % vs per-node in the **mesh-shader** variant | **Concept only**: occlusion-query section culling (GL 2.1 `GL_SAMPLES_PASSED`), CPU-side, no new programs. Numbers not transferable |
| Compressed Meshlet, CGF 2024 (10.1111/cgf.15002) | Abstract only: meshlets stay compressed and decompress in a mesh shader | **Reject**: no mesh shaders in the 2.1 core path; vertex layout collides with the XHFP seam |
| Indirect vs Batch, JKMS 2026 (10.9717/kmms.2026.29.8.1220) | Abstract verified: BRG 6.3–8.5 % **worse** mean frame time than RenderMeshIndirect; split vs integrated <0.5 %; culling disabled | **Do not fight the seam**: the gain is small and can invert. Adopt their measurement discipline (fixed scene, 1 %-low, thread time) |
| Vertex Chunk Culling, Electronics 2023 (10.3390/electronics12122601) | Full text: precomputed "vertex chunks" feed a reduced GPU cull list; +15 % vs HROC on an iGPU; wasted preprocessing when nothing is cullable | **Maybe**: a cheap CPU culling index over already-meshed sections. Evidence is iGPU/metaverse; re-measure before claiming |
| Sparse Voxels Rasterization, CVPR 2025 (10.1109/cvpr52734.2025.01509) | Full text: adaptive sparse-voxel LOD, ray-order Morton rasterization; +4 dB, >10× FPS vs neural-free voxel | **Reject**: offline/neural radiance pipeline, not a game terrain renderer |

**Ranked portable ideas:** (1) occlusion-query section culling, TPOC-inspired,
CPU-side, measured on 1.12.2 chunks; (2) vertex-chunk-style culling index;
(3) measurement discipline from JKMS before any batching/indirect change.
Everything else is research input, not roadmap.

### Phase 1b — occlusion-query section culling (new, optional)

Draw section AABBs into the depth buffer with a colour-less pass and
`GL_SAMPLES_PASSED` queries, then skip fully occluded sections before the real
draw. Constraint: results are one frame stale, so use conservative margins and
never cull the section containing the camera. This must not add programs or
change the chunk draw calls; Oculus sees the same submits.

Acceptance: no popping on rotation/travel, no holes at section boundaries,
measured gain only on a scene where culling is the bottleneck (do not ship if
the query pass costs more than it saves).


