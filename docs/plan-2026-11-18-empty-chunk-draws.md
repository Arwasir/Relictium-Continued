# Skip empty terrain draw commands

## Evidence

The 2026-11-17 RD32 capture reported 3,960 zero-vertex entries out of 5,359
in one main batch sample and 5,341 out of 6,413 in one shadow sample
(`latest.log`, lines 35583 and 35556). The face mask is section-wide, so a
visible face may have no geometry in the current pass. `cf7c008` guards
empty batches, not empty slices within a batch. The capture included Oculus
debug work and was not a matched performance baseline.

## Scope and acceptance

- Filter before `addIndirectDrawCall` and `addChunkRender` in their callers.
  Keep the existing iterator, regional ordering, and one model-offset slot
  per section. Do not change culling, GL capability selection, or R-10.
- Keep the `setupDrawBatches` invocations targeted by Oculus unchanged. Its
  `zeroParts` counter sees submitted commands only. The captured patched
  Solas and Complementary terrain and shadow shaders use `iris_ModelOffset`,
  not the draw ID.
- Check that mixed batches keep the same order, first vertex, vertex count,
  and indirect `baseInstance` as the old stream with zero entries removed.
  Include a fully filtered region/section and verify the next nonempty batch.
- Check terrain with shaders off and main/shadow draws with a pack, including
  translucent order. Compare frame times only after a quiet, matched RD32
  capture; fewer emitted commands are not a measured frame-time improvement.

## Status — verified 2026-11-18 (client run 22:45:34-22:51:11, deployed jar
`.bak-20261118-2232` predecessor installed at 22:32)

Deployment: `relictium-1.2.0.jar` 1,324,849 B from `reobfJar`, backup
`relictium-1.2.0.jar.bak-20261118-2232`. Normal shutdown (`Stopping!`,
no crash report; newest crash-report is 2026-11-17). No mixin failure, no
`Shader not found`.

- **Empty commands eliminated**: all 318 `[MDRAW]`/`[SHADOWDRAW]` lines report
  `zeroParts=0` (318 of 318; max 0). Before the change the Nov-17 run showed
  3,960/5,359 (main) and 5,341/6,413 (shadow). Nonempty geometry submission is
  intact: e.g. `[MDRAW]` L35583 `chunks=1995 verts=1367424 parts=5819`,
  `[SHADOWDRAW]` L35556 `chunks=1285 verts=1774420 parts=6677`.
- **Multidraw only.** The run used the multidraw backend throughout (shaders on
  with `ComplementaryUnbound_r5.2.2.zip`, plus a shaders-off stretch
  22:50:23-22:50:58). The oneshot filter is **unverified** in-client — oneshot
  is only selected when multidraw is unsupported, and this hardware supports it.
- **Rendering is correct on this evidence**: main colortex0 readbacks non-zero
  after terrain, composite/final `err=0`, 61 `[SHADOWGRID]` and 9
  `[SHADOWPNG]` probes ran. Foliage/water visual check was not separately
  recorded; the numeric evidence covers command counts, not pixel parity.
- **err=1282**: exactly 3 samples, all `[TERRAIN FB]` at 22:46:25 during the
  initial empty shadow passes — same count, timing, and unknown caller as the
  Nov-17 build. Not a regression from this change and not yet attributed.
- **Frame time**: not a controlled comparison. Stationary Complementary windows
  22:47:00-22:48:30 sit at avg 10.7-11.5 ms (cull 0.96-1.17, draw setup
  1.83-1.89); travel windows 22:49:00-22:50:21 at 12-17 ms (cull 1.6-5.0,
  setup 0.7-1.05); shaders-off windows 22:50:36-22:50:46 at 5.3-9.5 ms.
  Reload/pack-switch overlaps produce 2,925 / 7,079 / 2,740 / 2,725 ms maxima.
  No speedup is claimed: the Nov-17 run had no matched scene and carried
  Oculus probe cost that is still present here (`[READBACK]` 913,
  `[SHADOWMAP]` 96, `[CULL]` 86).

Unchanged open item: `plan-2026-10-24.md` §6 listed a zero-length-slice guard
in `NioChunkDrawCallBatcher` as an unverified suspect for missing chunks in one
direction. This run shows no missing-geometry report, but no directed test of
that direction was performed.
