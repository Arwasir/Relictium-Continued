# План исправлений: motion stalls после static sort (2026-11-27)

Статус: **план; код не менялся**. Основание — прогоны 2026-11-27,
`motion-20261127.jfr` / `motion-20261127-b.jfr`, `latest.log` и heap
histogram. Relictium: `opencode_branch`, static sort `bdab592` проверен.

Статус-слова: `implemented` · `partially implemented` · `parsed only` ·
`compiled only` · `unverified` · `verified <дата>` · `DEAD <что опровергнуто>`.

**Продуктовое ограничение:** обычный игрок не должен добавлять кастомные
JVM-ключи (`-Xmn`, `MaxGCPauseMillis`, GC-выбор и т.п.). Любой фикс обязан
работать на стандартном запуске Forge 1.12.2 / Java 8. JVM-флаги допустимы
только как диагностика в тестовом профиле, не как поставляемое решение.

## Статус закрытия 2026-12-09

- **P0** `[CULL]` и empty-skip: `compiled only`, deployed; нужен movement-run
  для `search/add/rendered/occlusion`.
- **P1.1** JFR allocation stacks: `verified`; основной GC-мусор — world/IO/
  Forge/HUD, не chunk build. **P1.2 scratch reuse — `DEAD`**.
- **P1 safe fixes 2026-12-09:** `MeshBufferPool` O(1) count, `ChunkBuilder`
  upload-map reuse, `SodiumWorldRenderer` dirty `||`, allocation-free fluid
  velocity; `compiled only`, deployed. См.
  `docs/audit-2026-12-09-old-architecture-hotspots.md`.
- **P2:** empty-section skip deployed; `search`/`add` на ~20k остаются.
  Async cull/budget — следующий срез; depth/HZB/queries — отдельный
  экспериментальный срез (C4 в аудите).
- **P3 present/GC:** 45 ms `present` не коррелирует с GC; JFR/GPU-проверка
  остаётся. JVM-тюнинг исключён.
- **P4 dynamic sort/index buffer:** не начинать, пока cull/present не
  доказаны; static sort не откатывать.
- **Custom GC / глобальный allocator:** `DEAD (out of scope)`. Relictium —
  рендерер; Java GC — уровень VM; native/direct пулы уже используются.
  Профильные memory/GC-моды — отдельные проекты, не встраивать.

---

## 0. Резюме

Static sort работает и не является причиной движения:

- `directPool` упал с 314.53 до **143.59 MiB**;
- стекло корректно, `[QUEUE] sort=0` в покое;
- `sortMax=24` только в load-бурсте, не в устойчивом движении.

Осталось три разных источника столбов:

| Источник | Доказательство | Статус |
| --- | --- | --- |
| GC/allocation churn | JFR: паузы 8.716/17.382/22.015 ms; heap 5.4–5.5 GB → 1.3–1.5 GB; live ~1.3 GB, ~4 GB garbage | `verified 2026-11-27` |
| `update/cull` | `[HITCH] 20:58:22 update=33.11 (cull=30.36)`, `21:25:24 update=26.56 (cull=26.43)` | `verified 2026-11-27` (спайк), причина `parsed only` |
| `present` | `21:25:18 present=18.23`, `21:00:07 present=45.83`; GC рядом нет | `unverified`; вероятно GPU/драйвер, не доказано |
| `DYNAMIC` sorts | `sortMax=24` только при загрузке; static sort проверен | `verified`; низкий приоритет |

Цель: убрать 17–22 ms GC-паузы и 26–33 ms cull-спайки, затем отдельно
разобраться с `present`. Не обещать «440 fps при движении» до измерения GPU.

---

## 1. Что уже доказано

### 1.1. JFR GC

Вторая запись (`motion-20261127-b.jfr`, 21:23:04–21:26:04):

| GC pause | Heap before → after | Совпадение |
| --- | --- | --- |
| `21:24:20` 8.716 ms | 5.4 → 1.3 GB | — |
| `21:24:48` 17.382 ms | 5.4 → 1.4 GB | `[HITCH] 21:24:48 pass=19.17 (draw setup=18.73)` |
| `21:25:25` 22.015 ms | 5.5 → 1.5 GB | — |

`GC.class_histogram` после GC: live ~1.3 GB. Top classes:

- `byte[]` 246.7 MB (115k);
- `long[]` 99.5 MB (90k);
- `Object[]` 48.7 MB;
- `HashMap$Node`/`HashMap`/`HashMap$Node[]` ~64 MB;
- Guava `ImmutableMapEntry`/maps ~15 MB;
- `ChunkRenderContainer` 5.9 MB, `ChunkGraphNode` 4.9 MB,
  `MultidrawGraphicsState[]` 2.2 MB, `BufferSlice` 2.7 MB.

Вывод: **4 GB — garbage**, не утечка; live set 1.3 GB. Нужно снижать
аллокации/retention, а не поднимать heap флагами.

**P1.1 result (2026-11-27):** allocation stacks do **not** show a Relictium
chunk-build site as the main `byte[]` source. The samples are dominated by:

- `byte[]` from `net.minecraft.world.chunk.storage.AnvilChunkLoader` /
  `RegionFile` / `RegionFileCache` (chunk save/load, 4–8 kB buffers);
- `byte[]` from `GL11.glGetString` called by the F3 debug HUD
  (`GuiOverlayDebug`);
- `Object[]` from `ForgeHooksClient.renderLitItem` / `RenderItem` (item
  rendering);
- `int[]`/`Matcher` from `TextFormatting` regex in entity name rendering.

No `ChunkRenderRebuildTask`/`ChunkBuildBuffers`/`VisGraph` frame appeared in
the sampled stacks. `DEAD (as the main GC source): ChunkRenderRebuildTask
scratch allocation`. Do not implement speculative builder/VisGraph reuse from
this evidence; it would add risk without a measured win. The 4 GB garbage is
mostly world/IO/vanilla/Forge + the integrated server, not Relictium chunk
build. Relictium-side retention remains the live 143.59 MiB direct pool and
its normal chunk data; do not tune JVM flags.

### 1.2. Cull

Спайки `update/cull=26–33 ms` есть в логе, но их разбивка в `[HITCH]`
не печатается. В `[FRAME]` нормальный `cull` — 0.0–1.9 ms
(`prepare/search/add`). Кандидаты в `ChunkGraphCuller`:

- `computeVisible` / `initSearch` (`:48–93,102–158`): BFS и fallback,
  когда корневой узел не найден;
- fallback создаёт `new ArrayList<>()`, `BlockPos` и сортирует
  `bestNodes` (`:135–155`);
- `ChunkRenderManager.addChunk`/`addChunkToRenderLists` (`:199–226`)
  обходит все видимые секции;
- `ChunkBuilder`/`ChunkGraphNode` — 67k узлов, но live память небольшая.

### 1.3. Present

`present=18.23` (21:25:18) и `present=45.83` (21:00:07) **не совпали с GC**.
CPU-спаны `render`/`gl` при этом маленькие; похоже на ожидание GPU/драйвера,
но это `unverified`. Не чинить в Relictium, пока не доказано.

### 1.4. Что не трогать

- Static sort (`bdab592`): проверен, стекло корректно.
- Oculus seam: `begin(BlockRenderPass)`, `setupDrawBatches`,
  `addIndirectDrawCall(IIII)`, `createRegionTessellation`, атрибуты 0–9,
  `u_TextureScale`, XHFP stride 44, zero `bindTexture`, shadow-list swap.
- `ChunkRenderRebuildTask.performBuild`: **Oculus relies on the LVT of this
  method** (`ChunkRenderRebuildTask.java:73`). Не добавлять/не удалять
  локальные переменные и не менять порядок locals без проверки
  `MixinChunkRenderRebuildTask` (`require=1`).
- Не менять JVM `-Xmx`/GC-флаги как решение: обычный игрок не должен
  добавлять ключи запуска. Флаги — только диагностика в тестовом профиле.
  Фикс обязан работать на стандартном запуске.

---

## 2. Гипотезы и kill conditions

### H1. GC-паузы — от короткоживущих объектов chunk build

Кандидаты: `ChunkRenderData.Builder`, `VisGraph`, `ChunkRenderBounds.Builder`,
`BlockPos.MutableBlockPos`, `ChunkMeshData`/`ChunkMeshData.EMPTY`,
`ChunkBuildResult`, `ChunkRenderData` и временные списки/карты в
`ChunkRenderRebuildTask.performBuild` (`:74–76,88,193`), а также
`ChunkRenderData.copyAndReplaceMesh` (`:100–129`).

**Kill:** JFR allocation stacks показывают, что эти сайты не дают основной
объём; тогда искать `BlockPos`/`AxisAlignedBB`/Forge-события и world data.
**Confirm:** после удаления/переиспользования scratch число GC-пауз и
`[FRAME] build` heap падают без визуальных изменений.

### H2. Cull-спайк — fallback `ChunkGraphCuller.initSearch`

**Kill:** `[CULL]`-разбивка показывает, что 30 ms уходит в `search`, а не в
`add`, или fallback не срабатывает; тогда смотреть `addChunk`/render lists.
**Confirm:** `search` с fallback исчезает/бюджетируется, cull <10 ms.

### H3. `present` — GPU/driver

**Kill:** GPU-таймер/Nsight показывает, что GPU не занят; тогда искать
present/окно/драйвер.
**Confirm:** `present`-спайк совпадает с GPU frame time или driver event.

### H4. Dynamic sorts всё ещё дают вклад

**Kill:** `[QUEUE] sort` не коррелирует с `[HITCH]`/`[FRAME] max`; тогда
index-buffer/defer не нужен.
**Confirm:** сортировки исчезают, спайки остаются — значит, не они.

---

## 3. Порядок работ

### P0. Baseline и инструменты (без изменения поведения)

1. Зафиксировать baseline: тот же мир/ракурс, Oculus off, shaders off,
   static sort on. 60 с покоя + 60 с движения.
2. Снять:
   - `[FRAME] frames` (avg/max, render/setup/present/other);
   - `[QUEUE]` (sort/rebuild max);
   - `[FRAME] build` (heap/directPool);
   - `[HITCH]` (frame/present/other/update/cull);
   - `[DRAW COUNT]`.
3. JFR:
   ```powershell
   & 'N:\Programs\Java_8_ZULU\bin\jcmd.exe' <pid> JFR.start name=motion settings=profile duration=180s filename=I:\MINECRAFT_MODS\Relictium\motion-<date>.jfr
   & 'N:\Programs\Java_8_ZULU\bin\jfr.exe' print --events jdk.GCPhasePause,jdk.GCPhasePauseLevel1 --stack-depth 0 <file>
   & 'N:\Programs\Java_8_ZULU\bin\jfr.exe' print --events jdk.ObjectAllocationInNewTLAB,jdk.ObjectAllocationOutsideTLAB --stack-depth 12 <file>
   & 'N:\Programs\Java_8_ZULU\bin\jcmd.exe' <pid> GC.class_histogram
   ```
4. Добавить **только диагностику**: `[CULL]` для кадров с `cull > 5 ms`:
   `prepare/search/add`, `visible`, `rootFound`, `fallback`, размер
   `bestNodes`. Глобальный лимит 5 с, не на каждый кадр.
5. Acceptance P0: baseline-таблица и JFR-файл; поведение не изменилось.

**P0 status 2026-11-27:** `[CULL]` implemented (`ChunkRenderManager` slow-frame
log; `ChunkGraphCuller` reuses the fallback `ObjectArrayList` and exposes
fallback flag/count). Build SUCCESS; jar 1,344,402 B, deployed
`.bak-20261127-2150`. Status `compiled only` until a movement run; the run must
show `[CULL] total/prepare/search/add/visible/fallback` for cull >5 ms.

**P0 result (22:24-22:34):** probe works. The large spikes are not fallback:

- `22:27:56 search=9.80 add=1.82 visible=21042 fallback=false`;
- `22:32:03 search=13.65 add=2.64 visible=20286 fallback=false`;
- `22:33:09 search=1.17 add=14.09 visible=17606 fallback=false`.

Fallback cases were 5-6 ms with 619-2316 nodes. So the next targets are:
`search` over ~20k candidates and `add` over ~17k. The 22:34 33.33 ms frames
with `render=0` are a menu/loading state, not gameplay.

**P2 first fix 22:38:** `addChunk` now returns immediately for an empty section
that does not need a rebuild (no draw, entity, or sort can come from it). The
`[CULL]` line also logs `rendered` and `occlusion`. Build SUCCESS; jar
1,344,517 B, deployed `.bak-20261127-2238`. Status `compiled only` until a run
confirms `add` drops and `occlusion` is true; if `occlusion=false`, the search
is traversing candidates without occlusion culling and must be addressed next.

**Run 22:43-23:27 (post-fix):** `occlusion=true` on every `[CULL]` line, so
graph occlusion is active. `rendered` is 1,114-4,201 against `visible`
9,774-27,419 — the culler removes most candidates, but the **candidate walk**
still costs: `search=16.18/22.87 ms` and `add=12.78/15.41/37.06 ms` on
~20-24k candidates. The empty-skip did not remove the add spike; the next
question is whether it is non-empty `addChunkToRenderLists` work or a GC that
landed inside the measured span. The 37 ms add at 22:57:50 and 25.5 ms cull at
22:59:53 were not covered by JFR.
- **Why a mountain is not culled like a cave:** `ChunkGraphNode` visibility is
  section-level (`VisGraph`/`SetVisibility`). A cave section is fully opaque,
  so the BFS cannot leave it; a mountain usually does not fill 16^3 sections
  with opaque blocks, so the section graph still reports see-through
  connections and the BFS reaches chunks behind it. This is conservative
  section occlusion, not per-pixel/GPU occlusion. `occlusion=true` +
  `rendered < visible` proves it culls, but it cannot promise "nothing behind
  the mountain is submitted".
- Next P2 measurement: count empty-skipped vs non-empty-add sections and
  correlate the remaining `add/search` spikes with JFR GC, before changing the
  BFS or adding a budget.

### P1. GC/allocation churn (P0-priority, доказано)

1. **P1.1** Собрать allocation stacks из JFR, сгруппировать по верхним
   кадрам для `byte[]`, `long[]`, `Object[]`, `HashMap`/Guava.
   Записать точные методы; не менять код до этого.
2. **P1.2 — CANCELLED by P1.1.** Не переиспользовать `ChunkRenderData.Builder`,
   `VisGraph`, `ChunkRenderBounds.Builder` и `BlockPos.MutableBlockPos` без
   нового JFR-доказательства: sampled stacks не показывают их вкладом в
   основной `byte[]`/GC. `ChunkRenderRebuildTask.performBuild` LVT не менять:
   Oculus `MixinChunkRenderRebuildTask` с `require=1`.
3. **P1.3** `ChunkRenderData.copyAndReplaceMesh`/`ChunkRenderTranslucencySortTask`
   можно проверить только если следующий JFR покажет их стеки; пока не трогать.
   Static path не менять.
4. **P1.4** `ChunkBuildBuffers.createMesh` direct-буферы уже пулятся
   `MeshBufferPool`; heap `ChunkMeshData` не является доказанным источником.
   Не менять без стека.
5. **P1.5** Измерять JFR GC count/pauses, `[FRAME] build` heap, `[HITCH]`.
   Если GC остаётся от `AnvilChunkLoader`/Forge/vanilla — зафиксировать как
   внешний/мировой вклад; не «чинить» Relictium вслепую.
6. **Риск:** любой reuse `ChunkRenderData`/`ChunkMeshData` до upload = битые
   чанки; без доказательства не делать.

### P2. Cull/update spikes (после P0-разбивки)

1. По `[CULL]` определить, что даёт 26–33 ms: `search` (fallback/BFS) или
   `add` (обход 3k видимых).
2. `ChunkGraphCuller.initSearch`:
   - fallback `new ArrayList<>()` + `BlockPos` + `sort` заменить на
     переиспользуемый `IntArrayList`/массив и выбор ближайшего без
     сортировки;
   - не сканировать `renderDistance²`, если корневой узел найден;
   - проверить, почему root node null: камера на границе загруженного
     section; это не должно стоить 30 ms.
3. `ChunkGraphCuller.computeVisible`/`ChunkGraphIterationQueue`:
   проверить, что очередь/`IntArrayList` переиспользуются, нет `new` на
   кадр; `visible.clear()` сохраняет capacity.
4. `ChunkRenderManager.addChunk`/`addChunkToRenderLists`:
   проверить, что обход 3k секций не сортирует списки и не создаёт
   итераторы/лямбды на кадр; `translucencySorting` включает все faces —
   не менять для static.
5. Acceptance: `cull` <10 ms в 60-секундном движении; `[FRAME] update`
   без 20+ ms; видимые чанки не пропадают; Oculus `MixinChunkRenderManager`
   применяется (`reset`/`updateChunks`/`addChunk`).

### P3. Present/GPU (только после P1/P2)

1. `present=18/45 ms` не коррелирует с GC; не менять Relictium до
   доказательства.
2. Добавить/использовать GPU-таймер (Nsight, `GL_TIME_ELAPSED` вокруг
   кадра) или Nsight API trace; сопоставить `present` с GPU frame time.
3. Если GPU-bound: оптимизировать draw count/overdraw/visible chunks, не
   сортировку. Если driver/window: зафиксировать как внешнее, не «чинить»
   кодом Relictium.
4. Acceptance: причина `present` доказана; решение не ломает seam.

### P4. Dynamic sorts / index buffer (условно)

- Только если после P1–P3 `[QUEUE] sort` коррелирует со спайками.
- Index-buffer сортировка (R-10) требует согласования с Oculus; не начинать
  без отдельного плана и проверки формата.
- До этого static sort и текущий DYNAMIC-путь не менять.

---

## 4. Метрики и acceptance

Один и тот же мир/ракурс, Oculus off, shaders off:

| Метрика | Baseline 2026-11-27 | Цель |
| --- | ---: | ---: |
| GC pause max | 22.0 ms | <10 ms |
| `[HITCH] other/pass` >20 ms | 8.7/17.4/22.0 ms | нет |
| `cull` spike | 26–33 ms | <10 ms |
| `[FRAME]` steady motion | 2.86–2.95 ms | ≤ rest + 0.2 ms |
| `sortMax` | 24 (load only) | не хуже |
| directPool | 143.59 MiB | не хуже |
| glass | correct | correct |

Для каждого среза: `clean compileJava`, `reobfJar`, backup, deploy exact
`relictium-1.2.0.jar`, run, `log-probe`, JFR. Не деплоить `-dev`.

---

## 5. Rollback

- Static sort не откатывать: `bdab592` проверен. Если новый срез ломает
  стекло/чанки — откат только последнего среза, не static sort.
- Хранить backup `<jar>.bak-yyyyMMdd-HHmm`; при ошибке Mixin/визуальной
  регрессии вернуть предыдущий jar.
- `ChunkRenderRebuildTask.performBuild` LVT: любое изменение — отдельный
  прогон с Oculus и проверкой `MixinApplyError`/`@Shadow was not located`.

---

## 6. Карта файлов

| Файл | Роль |
| --- | --- |
| `ChunkBuilder.java:389–402` | worker scratch, `ChunkBuildBuffers` |
| `ChunkRenderRebuildTask.java:74–76,88,193` | per-task allocations; LVT Oculus |
| `ChunkRenderData.java:100–129,189–215` | builder/copy; shared maps/lists |
| `ChunkRenderTranslucencySortTask.java:56–103` | per-sort allocations |
| `ChunkBuildBuffers.java:85–143` | `ChunkMeshData` per pass |
| `ChunkGraphCuller.java:48–93,102–158` | BFS/fallback |
| `ChunkRenderManager.java:147–226` | update/addChunk/render lists |
| `ChunkBufferSorter.java` | static/dynamic sort (не менять static) |

---

## 7. Открытые вопросы

1. Какой именно стек даёт `byte[]`/`long[]`/`Object[]` в JFR? Без этого P1.2
   не начинать.
2. Почему `present=18/45 ms` не совпадает с GC: GPU, драйвер, окно?
3. Что даёт `cull=26–33 ms`: fallback root, BFS или addChunk?
4. Нужен ли `ChunkRenderData.Builder` reuse, или достаточно убрать
   `VisGraph`/`Bounds`/`BlockPos` scratch?
5. Можно ли уменьшить live `byte[]`/`long[]` без изменения формата XHFP/Oculus?
