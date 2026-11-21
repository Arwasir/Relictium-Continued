# Chunk vertex attributes for Iris (task R-10 from the Oculus 1.12.2 port)

Date: 2026-11-16. Source of the task: `I:\MINECRAFT_MODS\Oculus-1.12_\docs\kanban.md`,
section "Relictium-side tasks — need the other project open", card **R-10**.

Reference: modern Iris 1.20.1 (`I:\MINECRAFT_MODS\Oculus`),
`net.irisshaders.iris.compat.sodium.impl.vertex_format.terrain_xhfp.XHFPModelVertexType`,
`...IrisChunkMeshAttributes`, and `SodiumTransformer#replaceMidTexCoord`.

Status vocabulary: implemented / partially implemented / parsed only / compiled only / unverified /
verified <date> / DEAD <what was refuted>.

## Status (audit 2026-11-18)

**Partially implemented.** Relictium `2c97180` adds its own extended enum keys,
XHFP format, NIO/Unsafe writers, raw block context, and format-aware bindings
in both backends. Oculus `e5a878fd9` still selects its own
`IrisModelVertexFormats.MODEL_VERTEX_XHFP` in the renderer selection mixin and
`DeferredWorldRenderingPipeline.getVertexType()`. Its active writer reads an
Oculus `BlockContextHolder`, not Relictium's `ModelVertexSink.setBlockContext`.
The 2026-11-17 run logged `extended=true` and water `blockId=10001` with Solas.
That verifies one pack-side context was populated, not the new writer, the
attribute bytes consumed by the shader, or the unmapped-ID fallback.

The old plan's missing-attribute description applies to the pre-`2c97180`
native format. Oculus currently supplies its own enum entries through `$VALUES`
and binds them through its own tessellation mixins. Those entries have different
identities from Relictium's declared constants even when their names match. This
is parallel ownership, not evidence of two GL binds per attribute in the live
client.

## Current 1.12.2 layout

`XHFPModelVertexType`, stride **44 bytes**. The 40-byte modern Iris reference is
not the port's binary layout.

| Attribute | Offset | Type | Binding |
| --- | ---: | --- | ---: |
| `POSITION` | 0 | u16 x3 | 0 |
| `COLOR` | 8 | u8 x4 normalized | 1 |
| `TEXTURE` | 12 | u16 x2 | 2 |
| `LIGHT` | 16 | u16 x2 | 3 |
| `MID_TEX_COORD` | 20 | float x2 | 7 |
| `TANGENT` | 28 | i8 x4 normalized | 6 |
| `NORMAL` | 32 | i8 x3 normalized | 5 |
| `BLOCK_ID` | 36 | i16 x2 | 8 |
| `MID_BLOCK` | 40 | i8 x3 | 9 |

`MODEL_OFFSET` stays at 4, outside the vertex record. `mc_midTexCoord` is the
mean of the four emitted UVs, in decoded atlas units. `u_TextureScale=1/32768`
decodes the packed base UV, not the float midpoint. `mc_Entity.y` holds the
render type, not block metadata. Byte 43 is not exposed by `MID_BLOCK` x3;
`at_midBlock.w` emission is B-11, not part of this integration.

## Paired work

1. Keep Oculus's pack-driven format decision. At renderer creation and worker
   format selection, use the same Relictium `DefaultModelVertexFormats.MODEL_VERTEX_XHFP`
   instance; audit the identity test in `MixinChunkRenderShaderBackend` too. Keep
   the 44-byte layout, current slots, and shader-disabled HFP/SFP path unchanged.
2. Route one resolved context into the native writers. Preserve the pack's
   `block.properties` IDs and the current unmapped behavior when switching writers.
   Resolve against the actual state before Forge's extended-state wrapper where
   available. Resolve once per block/layer as appropriate, not per vertex; keep
   context worker-local and clear it on exit. Cover models, fluids, and the
   CodeChickenLib compatibility path. Remove raw sink updates only after
   replacement so they cannot overwrite a pack ID. Verify the block centre and
   vertex in the same coordinate space: `pos & 15` is section-local, but
   `ChunkModelVertexTransformer` writes positions relative to `getRenderOrigin()`,
   which is the section origin minus eight blocks on each axis.
3. Share Relictium's `ChunkMeshAttribute` keys and `ChunkShaderBindingPoints`
   on the Oculus terrain path. In the same paired change, retire the old Oculus
   writer/context adapters, enum-extension/accessor, missing-attribute shim and
   tessellation appenders that no longer have callers. Keep entity-format mixins,
   `begin(BlockRenderPass)`, atlas/lightmap binding, and shadow-list swapping
   intact. Base the tessellation on the format (`hasAttribute`), not a particular
   program; do not create VAOs per program.
4. Coordinate A-01 separately in both jars. Keep the current slots until both
   can switch together: Sundial's explicit `mc_Entity=10`, `mc_midTexCoord=11`,
   `at_tangent=12`, `at_midBlock=13` need matching shader links and arrays, including
   the Oculus vanilla submission path. After A-01, apply A-02 in the shared
   context resolver: use `Block.getIdFromBlock` only for unmapped states. Do not
   enable the B-11 feature flag until real emission is written and consumed; the
   Forge 1.12.2 getter is `IBlockState.getLightValue(IBlockAccess, BlockPos)`
   (use the worker's snapshot).

## Acceptance

- Compare NIO and Unsafe bytes for a block and a fluid: normal, tangent, known
  UV midpoint, mapped and unmapped IDs, render type, and signed mid-block
  offsets. Include consecutive quads with different contexts and a model with
  fractional vertex positions at a section edge. Matching writer bytes alone do
  not establish that both writers use the correct origin.
- At link time, report active attribute location mismatches once (`[ATTR AUDIT]`).
  Check enabled arrays, types, stride and offsets on a sample from each backend;
  a linked location is not proof of an enabled array. Do not revive the removed
  per-draw `[ATLAS BIND]` probe.
- In client, verify shaders off, reload/on/off, BSL v10.1.8 and Complementary
  main/shadow passes (waving foliage, water and lava), and Sundial after A-01
  (nonzero midpoint and correct shadows). Use a bounded `[MATID]` sample for one
  mapped and one unmapped state; the current water-only sample is insufficient.
- Compare chunk build time and task counts in matched scenes using `[FRAME] build`;
  `[CHUNK BUILD]` is not emitted. Keep this correctness change separate from
  the frame-time refactor so regressions can be attributed.
