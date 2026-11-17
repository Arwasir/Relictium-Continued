# Chunk vertex attributes for Iris (task R-10 from the Oculus 1.12.2 port)

Date: 2026-11-16. Source of the task: `I:\MINECRAFT_MODS\Oculus-1.12_\docs\kanban.md`,
section "Relictium-side tasks — need the other project open", card **R-10**.

Reference: modern Iris 1.20.1 (`I:\MINECRAFT_MODS\Oculus`),
`net.irisshaders.iris.compat.sodium.impl.vertex_format.terrain_xhfp.XHFPModelVertexType`,
`...IrisChunkMeshAttributes`, and `SodiumTransformer#replaceMidTexCoord`.

Status vocabulary: implemented / partially implemented / parsed only / compiled only / unverified /
verified <date> / DEAD <what was refuted>.

## Why

The Oculus 1.12.2 port binds the OptiFine shader attributes by name
(`net.coderbot.iris.compat.sodium.impl.IrisChunkShaderBindingPoints`):
`NORMAL`=5, `TANGENT`=6, `MID_TEX_COORD`=7, `BLOCK_ID`=8, `MID_BLOCK`=9.

The chunk vertex format in this project has no such attributes:

- `me.jellysquid.mods.sodium.client.render.chunk.format.ChunkMeshAttribute` =
  `POSITION, COLOR, TEXTURE, LIGHT, NORMAL, TANGENT`;
- `me.jellysquid.mods.sodium.client.render.chunk.backends.multidraw.MultidrawChunkRenderBackend
  .createRegionTessellation` (`:188-204`) enables only `POSITION` (0), `COLOR` (1),
  `TEX_COORD` (2), `LIGHT_COORD` (3) from the vertex buffer, plus `MODEL_OFFSET` (4) from the
  uniform buffer;
- same for `...backends.oneshot.ChunkOneshotGraphicsState` (`:76-79`).

A disabled attribute array reads the constant `(0, 0, 0, 1)` in GL. Consequence, measured on the
Oculus side: every pack that reads `mc_Entity.x` gets `0`, so `blockID = int(mc_Entity.x / 100)`
is `0`. Grass and leaves do not wave, water/lava lose their material id, and
`gl_MultiTexCoord0.t < mc_midTexCoord.t` (`istopv` in BSL) is always false because
`mc_midTexCoord` is zero.

## Target layout (modern Iris shape)

`XHFPModelVertexType`, stride 40 bytes:

| Attribute | Offset | Type | Size |
| --- | --- | --- | --- |
| `POSITION_MATERIAL_MESH` (pos + material bits) | 0 | u16 | 4 |
| `COLOR_SHADE` | 8 | u8 (normalized) | 4 |
| `BLOCK_TEXTURE` | 12 | u16 | 2 |
| `LIGHT_TEXTURE` | 16 | u16 | 2 |
| `MID_TEX_COORD` | 20 | u16 | 2 |
| `TANGENT` | 24 | i8 (normalized) | 4 |
| `NORMAL` | 28 | i8 (normalized) | 3 |
| `BLOCK_ID` | 32 | i16 | 2 |
| `MID_BLOCK` | 36 | u8 | 4 |

The 1.12.2 port already has its own chunk format (`ChunkVertexType` implementation in this
project), so the task is to add the missing elements there, not to replace the format wholesale.

## Work

1. `ChunkMeshAttribute`: add `BLOCK_ID`, `MID_TEX_COORD`, `MID_BLOCK` (keep existing values and
   order — the Oculus side binds by index, not by ordinal).
2. Vertex type: add the three elements at the end of the format and recompute the stride.
   `MID_TEX_COORD` = sprite UV midpoint, `BLOCK_ID` = two shorts (`x` = pack block id,
   `y` = metadata), `MID_BLOCK` = four bytes (block-local position; the `w` component carries the
   block light for `at_midBlock.w`).
3. Mesher: for every emitted quad write
   - `mc_midTexCoord` = the sprite's UV midpoint, in the **same units as the UV written for
     `gl_MultiTexCoord0`** — the Oculus transformer multiplies `mc_midTexCoord` by the same
     `textureScale` it applies to `gl_MultiTexCoord0`, so an unscaled atlas-space midpoint is the
     value to store;
   - `mc_Entity.x` = the pack's `block.properties` id when present, otherwise
     `Block.getIdFromBlock(state.getBlock())`. The fallback matters: OptiFine's
     `BlockAliases.getBlockAliasId` returns the raw block id for unmapped states, and packs rely
     on it (`0..255`), while `-1` disables their effects.
4. Tessellation bindings in **both** backends (`MultidrawChunkRenderBackend`,
   `ChunkOneshotGraphicsState`): bind the new attributes at the indices Oculus expects
   (`MID_TEX_COORD`=7, `BLOCK_ID`=8, `MID_BLOCK`=9, `TANGENT`=6, `NORMAL`=5). The constants live in
   `net.coderbot.iris.compat.sodium.impl.IrisChunkShaderBindingPoints` in the Oculus project — do
   not duplicate them here; either read the attribute by name through the shader binding point
   mapping or agree on one shared table.
5. Guard: enable the array only when the program's location is `>= 0`; a pack that does not use the
   attribute must not get a dangling enabled array pointing at a stale buffer.

## Acceptance

- Oculus `[ATLAS BIND]` line (temporary probe) extended to print the enabled VAO arrays: `ent=8`,
  `mid=7` must be *enabled*, not only bound.
- BSL v10.1.8 and Complementary: grass and leaves visibly wave in the gbuffer pass (previously only
  their shadows moved), water and lava pick up the correct material.
- Sundial Lite: `mc_midTexCoord` is non-zero, so `isTransparent`/`shadowOffset` stop pushing the
  shadow geometry off the map (`[SHADOWGRID] nothing` falls from ~21).
- `[MATID]` probe in Oculus prints real ids for unmapped blocks (e.g. grass = 2) and pack ids where
  `block.properties` declares them.
- No regression in chunk build time: measure `[CHUNK BUILD]` ms before/after on the same scene.

## Notes

- Do not change the attribute *indices* in Oculus while this is done; the OptiFine 1.12.2 contract is
  being moved to `mc_Entity`=10, `mc_midTexCoord`=11, `at_tangent`=12, `at_midBlock`=13 (card A-01).
  Coordinate the final numbers before wiring the tessellation.
- `mc_Entity.z`/`.w` metadata: not read by any pack in the test set; keep the second short for
  metadata but do not grow the format further for it.
