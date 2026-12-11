# Аудит Relictium: старые hotspots и плохие оптимизации

Дата: 2026-12-09. Статус: **аудит; код не менялся**.
Референсы, прочитанные в этом проходе: working tree Relictium; `AGENTS.md`;
`docs/plan-2026-11-27-motion-stalls.md`; `docs/plan-2026-11-23-memory-allocation-gc.md`;
`docs/plan-2026-11-21-modern-renderer-alignment.md`;
`.opencode/notes/forge-workspace.md` (архив прошлых сессий); MCP `VisGraph.java`.

Статус-слова: `implemented` · `partially implemented` · `parsed only` ·
`compiled only` · `unverified` · `verified <дата>` · `DEAD <что опровергнуто>`.

Этот файл — журнал находок. Каждая запись должна быть либо исправлена, либо
помечена `DEAD` с указанием, какой именно вывод её убил. Не переоткрывать
`DEAD` без нового доказательства.

---

## 0. Что уже известно и не переоткрывать

- Static sort: порт Embeddium canonical-camera; `STATIC` сортируется один раз,
  без retained-копии; glass проверен; `directPool` 143.59 MiB. См.
  `plan-2026-11-27-motion-stalls.md`.
- Culling: `occlusion=true`; `rendered` 1–4k vs `visible` 9–27k. Проблема не
  «occlusion выключен», а стоимость обхода кандидатов и section-level
  консервативность.
- Основной GC-мусор в JFR — `AnvilChunkLoader`/`RegionFile`/F3 HUD/Forge item,
  не chunk-build scratch. `DEAD: chunk-build scratch — главный источник GC`.
- JVM-флаги и кастомные ключи запуска — вне продукта; только диагностика.
- Oculus seam: `begin(BlockRenderPass)`, `setupDrawBatches`,
  `addIndirectDrawCall(IIII)`, `createRegionTessellation`, атрибуты 0–9,
  XHFP stride 44, zero `bindTexture`, shadow-list swap — не менять.

---

## 0.1. Срез 2026-12-09: безопасные fixes (`compiled only`, deployed)

Jar `relictium-1.2.0.jar` 1,344,709 B, SHA-256
`9324304F0AAEFD66ED698734D62C513A3A53FAD9791EBEE0A4B0F6C0092BBA5F`,
backup `.bak-20261209-2134`. Клиент не запускался; всё ниже — `compiled only`.

| Изменение | Файл | Что сделано | Ограничение |
| --- | --- | --- | --- |
| O(1) pool count | `MeshBufferPool.java` | `POOLED_COUNT` вместо `ConcurrentLinkedQueue.size()`; счётчик синхронизирован с poll/offer | `acquire` всё ещё перебирает до 64 буферов; size-class buckets не сделаны |
| Upload-map reuse | `ChunkBuilder.java` | `uploadFilterMap` переиспользуется; `new Reference2ReferenceLinkedOpenHashMap` на кадр убран | `DequeDrain` ещё создаётся; map живёт до следующего вызова |
| Dirty-check | `SodiumWorldRenderer.java` | `|` → `||`; short-circuit | `lastFogDistance` всё ещё мёртвое поле (не удалял) |
| Fluid velocity scratch | `WorldUtil.java`, `FluidRenderer.java` | новый overload `getVelocity(..., Vector3d dest, MutableBlockPos scratch)`; `FluidRenderer` использует `velocityScratch`/`scratchPos`; `pos.north()/south()/up()` заменены на `setPos` | старый overload сохраняет аллокации для внешних вызовов; клиентский тест не проводился |

**Run 22:03–22:15 (jar 1,344,709):** no errors. The 1121 fps screenshot is a
sky/empty frame with `C: 10/67600`: `[FRAME] avg=0.90-0.93 ms`, `render=0.07`,
`draw setup=0.05`, `present=0.15`, `other=0.68`. It is **not** a full-scene
benchmark and cannot be attributed to the safe fixes. Comparable full-scene
windows are 2.4-3.3 ms; cull spikes remain `search=10-19 ms` and
`add=11-29 ms` on ~20-26k candidates. Do not quote 1121 as a general gain.

**Weather A/B 22:20-22:21 - `verified 2026-12-09` (cost), exact subcall `parsed only`:**
same XYZ `2984.845/103/-814.363`, same yaw/pitch, `C: 15/67600`; only weather
changes.

| Window | avg | render | setup | cull | particles | other | HUD |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| snow 22:20:03-22:20:58 | 1.64→1.10→1.36 | 0.08 | 0.05 | 0.00 | 0.00 | 1.29→0.81→1.07 | 752 |
| clear 22:21:03-22:21:33 | 1.23→0.93→1.01 | 0.08 | 0.05 | 0.00 | 0.00 | 0.94→0.65→0.74 | 1081 |

So the weather delta is **entirely in `other`** (≈0.3-0.5 ms at this empty-sky
pose), not in Relictium chunk/cull/particles. `render`, `draw setup`, `cull`
and `particles` are identical. `[HITCH]` present stalls (27-29 ms) appear in
both windows, so they are not weather-specific. The likely owner is the vanilla
`RenderGlobal.renderRainSnow` path (not probed directly; `parsed only`).
Do not change the chunk path for this; weather optimization is a separate
(Oculus/vanilla) slice.

**Не внедрено и почему:**

- `BlockRenderer` cull/getQuads — `DEAD (as a safe parity fix)`: ванильный
  порядок такой же; см. B1.
- `VisGraph`/`WorldSlice`/`ClonedChunkSectionCache.release` — нет
  доказанного JFR-стека/lifecycle; риск сломать ownership.
- `method_15756` — сначала сверить с оригиналом; не угадывать оси.
- async cull, index buffers, multidraw cache — отдельные срезы; Oculus seam.
- depth/HZB/queries — C4, экспериментальный срез.

---

## 0.2.1. `DEAD (out of scope): свой GC / глобальный allocator в Relictium`

Не делать. Причины:

- Java GC — уровень VM, не Forge-мода. Мод не может заменить сборщик для
  произвольных объектов Minecraft/Forge/Oculus; он может только владеть
  **своими** объектами.
- Свой allocator для Java-объектов требует refcount/поколений и знания всех
  ссылок (upload queues, render lists, Oculus shadow swap, моды). Ошибка =
  use-after-free/порча чанков; выигрыш не доказан.
- Off-heap arena для чанков возможна только с сериализацией и переписыванием
  всех потребителей (включая Oculus). Это уже не Sodium-рендерер.
- Native/direct пулы уже используются (`MeshBufferPool`, VBO-арены,
  `SortScratch`, worker scratch). Для фиксированных данных этого достаточно.
- Профильные memory/GC-моды — отдельные проекты; Relictium не должен их
  встраивать или дублировать. Игрок ставит их сам, если нужно.
- JVM-флаги/другой GC — вне продукта (обычный игрок не должен добавлять
  ключи). ZGC/Shenandoah на Java 8/1.12 недоступны.

**Не воскрешать** без отдельного проекта, отдельного scope и явного
согласования с Oculus/Forge. Relictium остаётся рендерером: cull, meshing,
sorting, draw; GC — платформа/отдельные моды.

## 0.2. GC: почему большой сборщик не означает «мусор каждый кадр»

- **Dirty cull ≠ heap garbage.** Поворот камеры на 5° инвалидирует frustum
  cull/render lists; BFS обходит ~20k секций и заново строит видимые списки.
  Меши/VBO секций при этом не пересоздаются; это CPU-работа cull, а не
  4 GB мусора.
- **Кадр не «становится мусорным».** VBO/direct-буферы живут, пока секция
  видима; `directPool` 143.59 MiB. Мусор — это старые `ChunkRenderData`,
  NBT/RegionFile, Forge item, HUD/entity temporaries, которые накапливаются
  за десятки секунд.
- **4 GB — накопленный garbage, не объём кадра.** JFR: 3 major GC за 180 с,
  heap 5.4→1.3-1.5 GB; live ~1.3 GB. Это ~60-70 MB/s аллокаций; при 60 fps
  ~1 MB/кадр, не «весь экран».
- **Большой heap — не выбор Relictium.** Размер heap задаёт лаунчер/JVM;
  live set — мир/чанки/Forge. Менять его флагами нельзя по продуктовому
  требованию. G1 на Java 8 не гарантирует <2.5 ms; ZGC/Shenandoah — не Java 8.
- **Почему не ручной allocator:** объекты Minecraft/Forge/Oculus имеют
  переменный размер, общие ссылки и время жизни вне рендера. Пул без
  refcount/поколений = use-after-free/порча. Native/direct пулы уже
  используются; остальное — чужие объекты.
- **Практический вывод:** убирать allocation rate и cull-спайки, а не
  «отключать GC». Для 400 fps единственный радикальный путь — другой JVM/GC,
  что вне 1.12/Forge и вне продукта.

---

## 0.3. Срез 2026-12-11: initial load, fog-gate, adaptive uploads, fast AABB, renderable list (`compiled only`, deployed)

Jar `relictium-1.2.0.jar` **1 346 064 B**, SHA-256
`237F26A08965BAC94BF5B90B74392135F24242F38C8931B686580630386C9F39`,
backup `.bak-20261211-1947`. `compileJava` + `reobfJar` SUCCESS; клиент не
запускался, поэтому всё ниже — `compiled only`, не `verified`.

| Изменение | Файл | Что сделано | Ожидаемое доказательство |
| --- | --- | --- | --- |
| Fog-gate до очереди | `ChunkRenderManager.addChunk` | проверка `fogRenderCutoff` поднята до `needsRebuild`/`shouldRebuildForTranslucents`; секции за туманом не ребилдятся и не сортируются, пока не войдут в радиус | `[QUEUE] rebuild` в Nether падает с 7 296/10 918 до сотен; `[FRAME] update/uploads` ниже |
| Adaptive uploads | `ChunkBuilder.performPendingUploads` | бюджет 4, цель 3 ms; при превышении масштабируется вниз, иначе +1, потолок 24 | `[HITCH] uploads` не >5 ms; загрузка не дольше ~1.5× |
| Fast AABB | `MixinFrustum.fastAabbTest` | точный тест положительного угла по 6 плоскостям вместо 8-углового vanilla `isBoxInFrustum`; для не-`Frustum` подклассов — fallback на виртуальный метод | `[CULL] search` на 20–26k падает в 2–4× |
| Renderable list | `ChunkGraphNode`, `ChunkCuller`, `ChunkGraphCuller`, `ChunkRenderManager` | узел хранит `renderable`; `computeVisible` возвращает только draw/rebuild/sort-секции, `isSectionVisible`/`lastVisibleFrame` по-прежнему для всех | `[CULL] add` падает на кадрах с `rebuild=0`; в логе `visible` (renderable) vs `candidates` (весь BFS) |

**Доказательство необходимости (verified по логу 22:03–22:21):**

- `[HITCH] 22:04:38 update=24.50 uploads=21.29` — 24 upload'а за кадр.
- `[CULL] 22:05:06 add=10.99 visible=21 160 rendered=3 179`, при
  `[QUEUE] rebuild=0`: `add` тратит время на пустые секции.
- `[CULL] 22:06:12 search=10.41 visible=23 939 rendered=3 920`.
- `[QUEUE] 22:04:28 rebuild=7 296`, `22:04:43 rebuild=10 918`; fog occlusion
  включён. В Nether 1.12.2 `WorldProviderHell.doesXZShowFog()` возвращает
  `true`, поэтому `setupFog(0)` ставит LINEAR `fogEnd = min(farPlaneDistance,
  192) * 0.5` = 96 блоков при RD 32; с `FOG_PLANE_OFFSET` 12 — cutoff 108.
  Число `19593` в текущем логе/docs не найдено — не использовать как факт.

**Async BFS не внедрялся.** Причины — контракт Oculus, а не оценка «сложно»:
`MixinChunkGraphCuller` инжектится в `computeVisible` RETURN и читает готовый
список; `ShadowRenderer` полагается на синхронную разметку `lastVisibleFrame`
с disjoint frame-диапазоном (`| 0x40000000`); `MixinChunkRenderManager`
свопит render lists между проходами. Modern Sodium тоже оставляет построение
render list на render thread. Сначала измеряется H3 (fast AABB); async —
отдельный срез с copy-on-write графом и shadow-слотом.

**Build environment:** RFG 1.4.1 не резолвился (offline); локальная сборка —
Gradle 8.5 + кэшированный RFG 1.3.26 через untracked init-скрипты. В
`build.gradle`/`gradle.properties` изменений нет.

**Run 19:57–20:27 (jar 1,346,064) — `verified 2026-12-11` по логу:**

- Новый jar загружен (`[CULL] candidates=`), Mixin/GL/crash-ошибок нет.
- Uploads: `[FRAME] uploads=0.17–0.20 ms`; спайк 21.29 ms исчез —
  адаптивный бюджет работает.
- Nether entry: `[QUEUE] rebuild=0/1/2`, очередь проходит мгновенно;
  `rebuild=8503` в 20:27:11 — возврат/переход, не вход.
- В полном Nether `visible≈candidates` (25–27k): почти все секции непустые,
  renderable-фильтр не режет. `[CULL] 20:26:45 add=28.24 ms`, rendered=356.
- Fast AABB: `search=1.84 ms` на том же кадре — BFS больше не главный.
- Остальные спайки: `tick=39.82 ms`, `other=77.06 ms` на входе в Nether,
  `cull=100.41 ms` в 20:27:12 (возможен GC), server
  `Can't keep up! 8122 ms behind`. Heap 935→4784 MiB; gc.log нет.

## 0.4. Срез 2026-12-11b: fog-filtered cull list (`compiled only`, deployed)

`ChunkCuller.setFogCulling(enabled, cutoffSq)`; `ChunkGraphCuller` не отдаёт в
`renderableIds` узлы за XZ fog-plane (центр секции, `< cutoff`), тем же
условием, что `ChunkRenderManager.addChunk`. BFS по-прежнему размечает все
узлы (`isSectionVisible`/`lastVisibleFrame`), сигнатуры `computeVisible`/
`isSectionVisible` не менялись.

Jar **1 346 438 B**, SHA-256
`C1178B6AF9FAE0CC2FB124D928E6B2E2CC3AE372FEEC0F2FD536656E1E84EE8C`,
backup `.bak-20261211-2032`. **`verified 2026-12-11`:** Nether
`visible=206/335` против `candidates=15844/26169`, `add=0.06–0.10 ms`.

**Run 20:42–20:47 (jar 1,346,438) — `verified 2026-12-11`:**

- Fog-фильтр работает: `[CULL] 20:45:32 visible=206 candidates=15844
  rendered=195 add=0.06 ms`; 20:43:58 visible=5300/26406; 20:44:37
  visible=3706/23473. `add` 0.06–2.04 ms.
- Steady Nether: `[FRAME] 20:43:25 avg=2.91 ms`, `20:45:45 avg=3.41 ms`;
  спайки 4–10/10–20/20+ = 305/97/7 и 424/35/13. F3 94–128 fps — мгновенное
  значение после спайка.
- `search`-спайки GC-коррелированы: 20:44:37 search=17.57 при GC real=10 ms /
  STW=15.1; 20:45:32 search=25.55 при GC real=20 ms / STW=23.8. **`DEAD:
  async BFS для search-спайков`** — это GC, не BFS.
- `present` 30–78 ms **не** GC-коррелирован: 20:43:17 present=78.05 STW=0.1;
  20:44:00 present=43.79 STW=0.1; 20:44:35/40 present=30.78/31.74 STW=0.1–0.2.
  Доминирующая фаза >20 ms кадров — P3 (GPU/driver/compositor/измеритель).
- `other=94.32` в 20:44:50 — перезагрузка измерения; `tick=31.03` в 20:45:05;
  server `Can't keep up! 2916 ms`. Крупнейшие GC 80 ms (20:42:53/20:44:54),
  70 ms (20:45:47), 60 ms (20:45:44) — вокруг Nether load/reload.

**Контроль 20:55–20:57 (та же сессия) — `verified 2026-12-11`:**

- Nether #2 20:55:12–20:56:05; Nether #3 20:56:50–20:57:47.
- **`present` 30–78 ms исчез:** `present ≤1.49 ms` во всех новых Nether-окнах.
  Это не chunk renderer; вероятно F3-оверлей/снимок экрана. P3-present
  закрыт как измеритель/оверлей.
- Fog-фильтр: `[CULL] 20:55:44 visible=335 candidates=26169 add=0.10 ms`;
  очередь в Nether #3 почти 0; load-всплеск 20:55:59 `rebuild=10135` +
  server `Can't keep up! 2368 ms`.
- Оставшиеся 20+ ms спайки GC/worldgen/tick, не cull:
  - 20:56:30 `draw setup=47.46` ↔ GC 40 ms;
  - 20:57:46 `add=74.71` ↔ GC 70 ms + `Saving and pausing game`;
  - 20:55:59 `search=87.08` при `Can't keep up!`/`rebuild=10135`;
  - 20:57:05 `frame=126.9` при `tick=38.42` и GC 80 ms.
- Steady Nether #3 `[FRAME] avg=1.84–3.68 ms` (272–543 fps). GC по минутам:
  20:47–20:54 — 1–3 GC/мин; 20:55–20:57 — 8–12 GC/мин (max 100/80/70 ms).
  G1 `MaxGCPauseMillis=50` превышается на load; кастомный GC — вне продукта.
- **Вывод:** renderer-side cull/queue/upload закрыты; 400 fps достигается в
  тихих окнах; остаточные stutter'ы — worldgen/GC на загрузке.

**Чистая сессия 21:04–21:09 — load benchmark, `verified 2026-12-11`:**

- Тот же тестовый мир `New World` (не новый сейв) 21:07:35; Nether
  21:07:43–21:08:36 (53 с); quit 21:09:10.
- Nether `[FRAME]` avg/max/tick/other/cull: 21:07:49 9.11/172/3.79/3.16/1.17;
  21:07:54 7.83/134/3.66/1.29/2.08; 21:07:59 6.24/53.6/2.29/1.29/1.89;
  21:08:04 5.26/51.3/1.76/0.91/1.87; 21:08:09 4.60/64.5/1.32/0.97/1.65;
  21:08:14 4.28/67.3/1.03/0.91/1.62; 21:08:19 3.64/41.1/1.06/0.65/1.31;
  21:08:24 3.64/43.0/0.48/0.87/1.59.
- 20+ ms — tick 20–42 ms (server chunk load/gen) и GC 60–90 ms; cull
  1.3–2.1, add 0.06–0.9, uploads ~0, present 0.2–0.9.
  `[CULL] 21:07:58 visible=373/24186 add=0.24` — fog-фильтр; `[QUEUE]`
  в Nether 0. `rebuild=8830` (21:08:29) и `14118` (21:08:34) — переход/
  overworld. `9130/13202 add=29.86` в 21:08:29 — GC 90 ms.
- `present ≤1.5 ms`. Steady mid-Nether 3.64 ms (275 fps); прогретый
  контроль 1.84–3.68 ms (272–543). 110–234 fps — холодная загрузка
  Nether; 400 fps в ней не цель рендерера.

**Долгая сессия 21:38–21:42 (элитры, `verified 2026-12-11`):**

- Nether-полёт 21:39:20–21:42:02. `[QUEUE]` пики 3738/1730/49 только на
  входе (busy=4); после 21:39:25 — `rebuild=0 busy=0`. Чанки предзагружены;
  рендерер их не перестраивает.
- `[CULL] visible=315–350` против `candidates=21.9–26k`, `add=0.08–0.12`;
  `search=1.1–2.1 ms`, спайки 16.49/27.32/54.09/56.33 ms; 56 ms — GC 50 ms
  (21:40:23.979).
- `[FRAME]` post-load `avg=3.65 ms` (274 fps); `21:39:18 avg=12.85
  max=123.92` на входе (build n=7272).
- >20 ms — **клиентский tick 17–58 ms** (~55/60; `Minecraft.runTick`,
  сумма тиков) и GC 30–60 ms; uploads/pass/draw/present не доминируют.
- Вывод: элитры упираются в client tick/GC/чанк-стриминг, не в очередь/
  cull. `chunk_builder_threads` простаивают; cull search 1–2 ms — только
  renderer-side статья, async BFS её уменьшит, tick-спайки — нет.

---

## 1. Корректность / возможные баги

### A1. `WorldUtil.method_15756` не проверяет соседей (P0, `parsed only`)

Файл: `me/jellysquid/mods/sodium/common/util/WorldUtil.java:71-79`.

```java
for (int i = 0; i < 2; ++i) {
    for (int j = 0; j < 2; ++j) {
        IBlockState block = world.getBlockState(pos); // i/j не используются
        ...
    }
}
```

`i` и `j` нигде не участвуют: обе итерации читают **одну и ту же** позицию.
Комментарий обещает проверку 2×2×2/3×3×3 (в зависимости от оригинала), но её
нет. Это похоже на ошибку порта, а не на оптимизацию: для воды/waterlogged
соседние состояния могут учитываться неверно.

**Проверка:** сравнить с `mc-source` / современным Sodium/Embeddium
`method_15756`/`FluidState`; воспроизвести на воде у блока с частичной
коллизией; проверить, какие грани воды рисуются.
**Fix idea:** использовать `pos.add(i, j, 0)`/`pos.add(i, 0, j)` в соответствии
с оригиналом, без изменения сигнатуры. **Не угадывать порядок осей** —
сначала прочитать оригинал.
**Kill:** если оригинал 1.12.2 действительно читает только `pos` (маловероятно,
но возможно), пометить `DEAD: loops are intentional` с цитатой.

### A2. `WorldUtil.getVelocity` аллоцирует на каждый fluid-блок (P1, `parsed only`)

Файл: `WorldUtil.java:21-45,50-57`.

- `new Vector3d()` и `new BlockPos.MutableBlockPos(pos)` на каждый вызов;
- в ветке `LEVEL >= 8` — `pos.north()`, `pos.south()`, `pos.west()`, `pos.east()`,
  `pos.up().south()` и т.д. создают новые `BlockPos` (8+ объектов);
- `FluidRenderer.render` вызывает `getVelocity` для каждого flowing fluid блока
  (`FluidRenderer.java:167`).

**Impact:** вода/лава с течением; на водных сценах это тысячи мелких аллокаций
за rebuild. JFR-стеки не выделили `Vector3d` явно, поэтому impact `unverified`.
**Fix idea:** передавать `BlockPos.MutableBlockPos`/числовые координаты из
`FluidRenderer.scratchPos` или worker-scratch; заменить `pos.north()` и т.п. на
`setPos(x, y, z±1)` без создания объектов.
**Risk:** `WorldUtil` — static utility; scratch должен быть per-worker/thread-safe.
**Kill:** JFR allocation stacks после прогрева не показывают `Vector3d`/`BlockPos`
из `getVelocity`; тогда оставить.

### A3. `ClonedChunkSectionCache.release` — пустой метод (P1, `parsed only`)

Файлы: `ClonedChunkSectionCache.java:61-63`, `ChunkRenderContext.java:29-35`.

`ChunkRenderContext.releaseResources()` обходит секции и вызывает
`section.getBackingCache().release(section)`, но `release` пуст. `ClonedChunkSection`
не возвращается в пул; живёт в LRU-кэше (max 512, cleanup по времени 5 с).
Это может быть осознанным (кэш сам ограничивает), но тогда `releaseResources`
— мёртвый путь. Если задумывался per-task pool, он не работает.

**Проверка:** посмотреть upstream `ClonedChunkSectionCache`/`ClonedChunkSection`;
сравнить с `MAX_CACHE_SIZE`/`cleanup`. Если кэш — единственный владелец,
пометить `DEAD: release is intentionally no-op`, иначе реализовать возврат.
**Impact:** память/латентность при пересборке; JFR не подтверждал.

### A4. `SodiumWorldRenderer.updateChunks` dirty-проверка через `|` (P3, `parsed only`)

Файл: `SodiumWorldRenderer.java:221-223`.

```java
boolean dirty = x != lastX || y != lastY || z != lastZ
        || (double) pitch != lastPitch | (double) yaw != lastYaw;
```

`|` — bitwise, не short-circuit; оба сравнения выполняются всегда. Это не
функциональный баг, но лишняя работа; заменить на `||`. Поля
`lastCameraPitch/lastCameraYaw` используются, `lastFogDistance` только
записывается (строки 60,234), не читается — мёртвое поле.

---

## 2. Горячие пути мешинга

### B1. `BlockRenderer.renderModel`: `getQuads` до cull (P1, `parsed only`)

Файл: `BlockRenderer.java:64-77`.

Для каждого из 6 направлений сначала вызывается
`model.getQuads(state, dir, random.nextLong())`, и только потом
`if (!cull || state.shouldSideBeRendered(...))`. Для скрытых граней список
квадов выбирается впустую (плюс `random.setSeed`). Старый план
(`plan-2026-11-21`) оценивал это ~35% worker-времени; это не перепроверено
после текущих изменений.

**Fix idea:** при `cull == true` сначала `shouldSideBeRendered`, затем
`getQuads`; для `cull == false` — как сейчас.
**Risk:** модные `getQuads` могут иметь побочные эффекты/зависеть от порядка
вызовов; проверить с OptiFine/CTM/модными моделями. Не менять `cull=false`.
**Kill:** JFR/worker profile после перестановки не показывает снижения времени
`ChunkRenderRebuildTask.performBuild`; тогда `DEAD`.

**Correction 2026-12-09:** ванильный `BlockModelRenderer.renderModelSmooth/Flat`
тоже вызывает `getQuads` **до** `shouldSideBeRendered` (MCP lines 68-70,
95-97). Поэтому перестановка — не parity-фикс, а отклонение от ванильного
порядка ради производительности. `DEAD (as a safe parity fix)`. Не внедрять
без отдельного compatibility-теста модных моделей; оставить как возможный
opt-in эксперимент.

### B2. `VisGraph.computeVisibility` — аллокации на каждую секцию (P1, `parsed only`)

Файлы: `ChunkRenderRebuildTask.java:74-76,188`; MCP
`net/minecraft/client/renderer/chunk/VisGraph.java:20,40-63,71-96`.

На каждый rebuild:
- `new VisGraph()` (BitSet 4096);
- `occluder.computeVisibility()` создаёт `SetVisibility`, `EnumSet`,
  `ArrayDeque`, `IntegerCache`-объекты в flood fill;
- `ChunkRenderData` хранит результат `SetVisibility` до следующего обновления.

`VisGraph` не имеет публичного `clear`; BitSet приватный. Reuse без доступа
невозможен; нужно либо mixin/accessor, либо собственный эквивалент.
**Impact:** 15k rebuild при загрузке; JFR sampling не показал эти стеки
явно, поэтому `unverified`. Проверить `jdk.ObjectAllocationInNewTLAB` с
фильтром по `VisGraph`/`SetVisibility`/`EnumSet`.
**Fix idea:** сначала измерить; потом либо accessor `reset()` для BitSet,
либо переиспользуемый flood-fill scratch (без создания `EnumSet`/Deque на
каждый вызов). Не менять `SetVisibility` контракт Oculus/vanilla без проверки.

### B3. `SmoothBiomeColorBlender`: до 16 `colorMultiplier` на quad (P2, `parsed only`)

Файл: `SmoothBiomeColorBlender.java:25-34,52-72`.

Для non-aligned tinted quad каждый из 4 vertex вызывает 4 соседних
`colorMultiplier` → до 16 вызовов на quad. Для травы/листвы это может быть
заметно. `cachedRet` переиспользуется, но вычисления повторяются.
**Fix idea:** кэшировать цвета по `(biome, colorIndex)`/`BlockPos` в
`WorldSlice`/`BiomeColorCache`; либо вычислять 2×2 цвета один раз на quad,
если вершины используют те же клетки. Сначала измерить.
**Risk:** модные `IBlockColor` могут зависеть от точной позиции; кэш должен
учитывать `colorIndex` и позицию.

### B4. `WorldSlice.prepare` — массивы/контекст на rebuild (P2, `parsed only`)

Файл: `WorldSlice.java:101-139`.

На каждый rebuild:
- `new StructureBoundingBox(...)`;
- `new ClonedChunkSection[SECTION_TABLE_ARRAY_SIZE]` (64 элемента);
- `new ChunkRenderContext(...)`;
- `ChunkRenderCacheLocal.init` создаёт `new WorldSliceLocal` (`:51-57`), потому
  что mods требуют уникальный объект.

`ClonedChunkSection` сами кэшируются, но контекст/массив — нет.
**Fix idea:** pool `ChunkRenderContext`/`StructureBoundingBox`/array per worker
**только если** `releaseResources`/кэш гарантируют, что массив больше не
нужен; `WorldSliceLocal` оставить новым (mod compatibility comment).
**Kill:** JFR stacks не показывают эти классы; тогда low priority.

### B5. `MeshBufferPool`: `size()` O(n) и линейный поиск (P2, `parsed only`)

Файл: `MeshBufferPool.java:37-59,78-100`.

- `ConcurrentLinkedQueue.size()` — O(n) обход; вызывается в `release` на каждый
  буфер (до 64 элементов), т.е. до 64 проверок на release.
- `acquire` перебирает до `MAX_POOLED_BUFFERS` и перекладывает кандидатов
  обратно; при высоком churn это O(64) на каждый mesh.
- Единая очередь без size-class: маленький buffer может быть выдан под большой
  запрос (best capacity), а большие остаются.

**Fix idea:** `AtomicInteger` count для O(1) size; несколько очередей по
bucket-size (4K/8K/16K/…) или `Long2Object` buckets; выдавать минимально
подходящий bucket. Не менять семантику «не выдавать retained copy».
**Impact:** moderate; measure `MeshBufferPool.acquire/release` with JFR/profiler.

### B6. `ChunkBuilder.filterChunkBuilds` — map на каждый upload frame (P2, `parsed only`)

Файл: `ChunkBuilder.java:181-199,208-216`.

`performPendingUploads` создаёт `new Reference2ReferenceLinkedOpenHashMap` и
`new DequeDrain<>(...)` на каждый кадр с непустой uploadQueue. Максимум
`MAX_UPLOADS_PER_FRAME=24`; map нужен для замены rebuild/sort результатов.
**Fix idea:** переиспользовать map/iterator/scratch (clear + put) или
массивы; убрать `DequeDrain` allocation. Low/moderate.
**Kill:** JFR не показывает эти классы; тогда low.

### B7. Per-frame `Vec3d` для камеры/cull (P3, `parsed only`)

- `ChunkBuilder.setCameraPosition` (`:251-253`) создаёт `new Vec3d` каждый кадр
  из `SodiumWorldRenderer.updateChunks:217`;
- `ChunkRenderManager.iterateChunks` (`:191`) создаёт `new Vec3d` на каждый
  cull;
- `ChunkRenderManager.addChunk`/`ChunkRenderContainer` вычисляют расстояния
  скалярно; можно передавать `double`/float без `Vec3d`.

**Fix idea:** хранить camera x/y/z в `ChunkBuilder`/manager; передавать
`Vec3d` только в API, которому он реально нужен; для culler — перегрузка с
`double x,y,z`. Low impact, но убирает шум из JFR.

### B8. `ChunkRenderData`/sort task allocations (P2, `parsed only`, old plan)

- `ChunkRenderData.copyAndReplaceMesh` (`:100-129`) создаёт `new ChunkRenderData`,
  `new EnumMap`, `new ObjectArrayList` на каждый DYNAMIC sort;
- `ChunkRenderTranslucencySortTask` (`:56-103`) создаёт `new HashMap`,
  `new ChunkMeshData`, `VertexData` на sort;
- `ChunkRenderRebuildTask` создаёт `ChunkRenderData.Builder`, `VisGraph`,
  `ChunkRenderBounds.Builder`, `BlockPos.MutableBlockPos` на rebuild.

JFR 2026-11-27 не показал их как основной GC-источник, но сортировки/rebuild
ещё могут давать всплески. Не переиспользовать до измерения жизненного цикла;
`ChunkRenderData.Builder.build()` отдаёт `meshes`/`blockEntities` без копий.

### B9. `Multidraw`: per-pass command/uniform rebuild (P2, `parsed only`)

Файл: `MultidrawChunkRenderBackend.java:315-340,373-427`.

На каждый pass:
- `buildCommandBuffer` заново собирает command buffer и сортирует
  `pendingBatches` по `camDistance`;
- `setupDrawBatches` заново заполняет uniform buffer для всех видимых секций;
- `render` загружает command/uniform buffer каждый pass.

Modern Sodium кэширует per-region draw batches и обновляет только при
изменении секции/камеры. Это старый план Phase 2; требует координаты с
Oculus `addIndirectDrawCall`. Не менять сигнатуру.

---

## 3. Culling / граф

### C1. Section-level occlusion консервативен (P1, `verified` по логам)

- `occlusion=true`, `rendered` 1–4k vs `visible` 9–27k;
- `search` 16–23 ms и `add` 12–37 ms на ~20k кандидатов;
- пещера режется (полностью непрозрачные секции), гора — нет, потому что
  `VisGraph`/`SetVisibility` работает на 16³ и не знает per-pixel occlusion.

**Идеи:**
1. async cull + temporal reuse (modern Sodium PR #2887; старый план Phase 1);
2. budget/optimize `ChunkGraphCuller` BFS/add;
3. GPU occlusion queries/per-pixel — отдельный большой срез, не в 1.12-порте
   без координации с Oculus.

### C2. `SodiumWorldRenderer.isEntityVisible` вызывает `getRenderBoundingBox` (P2, `parsed only`)

Файл: `SodiumWorldRenderer.java:450-485`.

На каждую сущность каждый кадр — `entity.getRenderBoundingBox()`. Vanilla
часто возвращает `getEntityBoundingBox()` без аллокации, но модные/override
могут создавать `AxisAlignedBB`; JFR 2026-11-27 показывал `AxisAlignedBB`
33 MB — часть может быть здесь. Кэш по entity/позиции сложен; сначала
проверить, какие `Entity` override аллоцируют.

### C3. `ChunkRenderManager` graph search/add (P1, `verified` логами)

`visible` ~20k, `rendered` ~4k; `search`/`add` — основные cull-спайки.
`ChunkGraphIterationQueue` preallocated 4096, растёт до 20k+; `bestNodes`
fallback reuse уже сделан. Дальше: async cull, budget, или BFS-оптимизация;
не менять `MixinChunkRenderManager`/shadow swap.

### C4. Depth/HZB occlusion: не то, что делает современный Sodium (P2, `parsed only`)

Проверено по локальному современному Sodium
(`I:\MINECRAFT_MODS\sodium\common\src\main\java\net\caffeinemc\mods\sodium\client\render\chunk`):

- `occlusion/OcclusionCuller.java`, `occlusion/VisibilityEncoding.java`,
  `occlusion/GraphDirection.java` — **section visibility graph**;
- `async/CullTask.java` — асинхронный cull, `CullType`/`SectionTree`;
- в grep нет `SAMPLES_PASSED`, `GL_ANY_SAMPLES`, `HZB`, `HiZ`, `occlusionQuery`.
- Embeddium использует тот же `OcclusionCuller`/`VisibilityEncoding`.

То есть «новая версия» в нашем референсе — это async graph cull, а не
depth-map/HZB. C4 — отдельная технология:

**GPU occlusion queries:** рисовать AABB секций/регионов с depth-test против
глубины предыдущего кадра, `GL_ANY_SAMPLES_PASSED`, async query pool.
Плюсы: реально режет «за горой». Минусы/ограничения:
- main depth 1.12 — renderbuffer (не sampleable); нужен depth texture/FBO
  (Oculus владеет depth только в shader path; shaders off — нет);
- forward renderer: нет готового depth prepass; нужен собственный проход
  AABB по предыдущей глубине или копирование/резолв;
- latency 1 кадр, query pool, stalls при readback;
- 4k секций на запрос — дорого; нужно группировать регионы/деревья;
- Oculus seam: FBO/depth/pass ownership и shadow pass; менять нельзя без
  координации.

**HZB:** depth mip-chain + compute/occlusion test. Ещё дороже: GL 4.3
compute, depth texture, resolve, бинард-пирамида; Java 8/LWJGL2 + Oculus;
не дефолт для 1.12.

**CPU readback depth:** слишком медленно; не рассматривать.

**Решение:** практичный следующий шаг — async graph cull/budget (как modern
Sodium), а depth/HZB/queries — отдельный экспериментальный срез, только если
нужно именно «ничего за горой» и есть бюджет на Oculus/FBO-координацию.
Не включать в текущий cull-фикс.

---

## 4. Старая архитектура Minecraft, которая остаётся

| Механизм 1.12.2 | Почему плохо | Что можно сделать |
| --- | --- | --- |
| `VisGraph`/`SetVisibility` per 16³ | консервативно; не режет частичную гору | async/edge cull, GPU queries |
| `BufferBuilder`/immediate mode для entity/item/particle | аллокации, per-draw state | не трогать: Oculus/OptiFine контракт; entity batching только shaders-off |
| `ExtendedBlockStorage`/NibbleArray | копирование в `WorldSlice` | pool contexts; не менять формат |
| `GlStateManager` | tracked state, per-draw checks | Oculus owns; не менять |
| `TileEntityRendererDispatcher` per pass | много state/draw | block-entity batch risk; Oculus shadow |
| `Entity.getRenderBoundingBox` | возможные аллокации | cache/limit; measure |
| `ChunkBuilder` per-task objects | futures/tasks/upload map | pool/reuse where ownership clear |
| `ChunkRenderManager` graph 67k | cull BFS 20k | async/reuse/budget |
| No index buffers | vertex copy/upload for DYNAMIC | index-buffer R-10 with Oculus |

---

## 5. Инструментация / cleanup debt

- `[CULL]` probe (`ChunkRenderManager:212-247`) — TEMPORARY; убрать вместе с
  `cullPrepareNanos/search/add`, `lastCullLog`, `usedFallback...`/`usedOcclusion...`,
  когда cull-фикс проверен.
- `[DRAW COUNT]` и `statCalls/statCommands/statWindow` в
  `MultidrawChunkRenderBackend` — TEMPORARY.
- `[FRAME]`/`FrameProfiler` — постоянный, но проверить стоимость при F3 off.
- `ChunkGraphCuller.bestNodes` reuse — полезен, не удалять.
- `SodiumWorldRenderer.lastFogDistance` — мёртвое поле.
- `ChunkRenderManager` `sortThreshold` локально присваивается 4.0, затем 1.0
  (`:133-142`); dead store, можно упростить.
- Untracked JFR/логи/init-скрипты в корне — не коммитить; добавить в
  `.gitignore`/убрать.

---

## 6. Приоритетный порядок (не план внедрения, а очередь аудита)

1. **A1** `method_15756` — functional bug; сначала сравнить с оригиналом.
2. **A2** `getVelocity` — убрать аллокации в fluid heavy scenes.
3. **B1** `getQuads` после cull — крупный worker-выигрыш, проверить моды.
4. **C3/C1** cull search/add — async/budget; уже есть `[CULL]`.
5. **B5/B6/B3** pool/map/biome — средние аллокации, JFR после.
6. **B2/B4/B8** VisGraph/WorldSlice/render-data — только после JFR-стека.
7. **B9** multidraw кэш — координация с Oculus.
8. **C2** entity bounding box — измерить; не кэшировать вслепую.

---

## 7. Открытые вопросы

1. `method_15756`: как выглядит оригинал 1.12.2/1.16.5? Какие оси в 3×3×3?
2. `ClonedChunkSectionCache.release` пустой — by design LRU или забытый pool?
3. `VisGraph.computeVisibility` виден ли в JFR при загрузке 15k rebuild?
4. `BlockRenderer` перестановка cull/getQuads — ломает ли модные модели/CTM?
5. `MeshBufferPool` O(64) — заметен ли при 15k build/load?
6. `SmoothBiomeColorBlender` 16 вызовов — доля worker-времени на траве?
7. `SodiumWorldRenderer.isEntityVisible` — сколько `AxisAlignedBB` из него?
8. Cull `search` 16–23 ms: BFS или GC внутри span? Нужен JFR на спайке.
