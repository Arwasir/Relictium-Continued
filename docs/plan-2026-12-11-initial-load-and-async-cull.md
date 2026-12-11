# План: initial load, fog-очереди и cull (2026-12-11)

Статус: **план; код ещё не менялся**. Основание — `latest.log` прогона
22:03–22:21 (jar `relictium-1.2.0.jar`, 1 344 709 B, SHA-256
`9324304F0AAEFD66ED698734D62C513A3A53FAD9791EBEE0A4B0F6C0092BBA5F`),
`docs/plan-2026-11-25-jfr-profile.md`,
`docs/audit-2026-12-09-old-architecture-hotspots.md` и
`docs/plan-2026-11-27-motion-stalls.md`.

Статус-слова: `implemented` · `partially implemented` · `parsed only` ·
`compiled only` · `unverified` · `verified <дата>` · `DEAD <что опровергнуто>`.

Продуктовое ограничение прежнее: обычный запуск Forge 1.12.2 / Java 8, без
кастомных JVM-ключей; Relictium остаётся рендерером, Oculus seam не ломается.

---

## 0. Проверенный baseline 22:03–22:21

| Метрика | Значение | Где |
| --- | --- | --- |
| Статика, полная сцена | 2.0–2.4 ms (`[FRAME] avg`) | 22:09:03, 22:15 |
| Движение, полная сцена | 3.0–3.3 ms | 22:09:13, 22:09:38 |
| `cull search` | 10.41 ms на 23 939 кандидатах | `[CULL] 22:06:12` |
| `cull add` | 10.99 ms на 21 160 кандидатах | `[CULL] 22:05:06` |
| Upload-спайк | **21.29 ms** за кадр, `update=24.50` | `[HITCH] 22:04:38` |
| Nether `[QUEUE] rebuild` | 7 296 → 10 918 (две выборки) | 22:04:28 / 22:04:43 |
| `use_fog_occlusion` | `true` | deployed config |
| Всего секций | 67 600 (65×65×16) | `C: …/67600` |

`19593` из прошлых обсуждений **в этом логе и в docs не найдено**; не
использовать как факт, пока нет строки лога.

---

## 1. Что уже установлено

1. **FIFO-очереди — жёсткий seam.** `importantRebuildQueue`/`rebuildQueue` —
   `ObjectArrayFIFOQueue`; `MixinChunkRenderManager` (Oculus) shadow'ит их и
   редиректит `reset()`. Замена на `ObjectHeapPriorityQueue` уже откатывалась
   как seam break (`plan-2026-11-25-jfr-profile.md:72–83`). FIFO-порядок — это
   порядок visible-list, уже примерно near-first.
2. **JFR 2026-11-25:** `computeVisible` (BFS) — 2 003 сэмпла, `addChunk`
   enqueue — 2 099 сэмплов на client thread. Это CPU, не GC.
3. **Async cull в modern Sodium** (`RenderSectionManager`, `CullTask`) устроен
   так: BFS/деревья считаются одним worker'ом, а **построение render list
   остаётся на render thread**. Oculus-1.12_ дополнительно:
   - инжектится в `ChunkGraphCuller.computeVisible` RETURN (`MixinChunkGraphCuller`)
     и ожидает синхронный результат;
   - `ShadowRenderer` полагается на синхронную разметку `lastVisibleFrame` с
     disjoint frame-диапазоном (shadow `| 0x40000000`);
   - `MixinChunkRenderManager.iris$swapVisibilityState()` меняет
     `chunkRenderLists`/`tickableChunks`/`visibleBlockEntities`/`dirty` местами
     между проходами; off-thread list fill гоняется с этими свопами.
   Поэтому **async BFS в этот срез не входит** — сначала безопасные
   синхронные сокращения стоимости.
4. **`fastAabbTest` сейчас не быстрый.** `MixinFrustum` вызывает ванильный
   `Frustum.isBoxInFrustum`, а тот через `ClippingHelper` проверяет **8 углов
   на каждой из 6 плоскостей** (`ClippingHelper.java:22–35`). Для 20–26k
   секций это и есть значительная часть `search`.
5. **`add` на пустой очереди.** В кадре 22:05:06 `rebuild=0`, `rendered=3179`,
   но `add=10.99 ms`: `addChunk` обходит ~17–18k пустых секций, у которых
   `render.isEmpty() && !needsRebuild`. Их можно не отдавать в `iterateChunks`
   вовсе.

---

## 2. Гипотезы и kill conditions

| Гипотеза | Confirm | Kill |
| --- | --- | --- |
| H1. В Nether fog-cutoff ~96 блоков (LINEAR + `doesXZShowFog`), но rebuild ставятся в очередь за туманом | `[QUEUE] rebuild` после фикса заметно падает; `[FRAME] update`/`uploads` падают | fog cutoff = 0 или очередь не изменилась — тогда fog не при чём |
| H2. 24 upload'а за кадр дают 21 ms спайк | адаптивный бюджет 3 ms убирает `[HITCH] uploads > 5 ms` | uploads остаются >10 ms — виноват backend/GC, не бюджет |
| H3. 8-угловой vanilla frustum test — горячая точка BFS | `[CULL] search` падает в 2–4× при том же `visible` | search не меняется — BFS упирается в обход объектов |
| H4. `add` тратит время на пустые секции | `[CULL] add` падает на кадрах с `rebuild=0`; `visible` (renderable) ≈ `rendered` | add не меняется — дорог enqueue/GC |
| H5. Async BFS | — | **Отложено**: контракт shadow pass выше; сначала измерить H3 |

---

## 3. Срез этого билда

### P1.1. Fog-gate до постановки в rebuild/sort

`ChunkRenderManager.addChunk`: проверку
`getSquaredDistanceXZ >= fogRenderCutoff` поднять **до** ветки
`needsRebuild`/`shouldRebuildForTranslucents`. Секция за туманом сейчас не
рисуется (проверка стоит перед render-list), но всё равно ребилдится и
upload'ится. В Nether `WorldProviderHell.doesXZShowFog()` включает короткий
LINEAR fog: `fogEnd = min(farPlaneDistance, 192) * 0.5` = 96 блоков при RD 32;
плюс `FOG_PLANE_OFFSET` 12 → cutoff 108, ~6.75 чанка. Это основная часть
очереди 7–10k.

Риск: секция за туманом появится на 1–3 кадра позже при входе в fog-радиус.
Fog её скрывает; near-first FIFO и 4 worker'а должны успеть. `canRebuild()` в
`addChunk` сохраняется — Oculus redirect продолжает применяться.

### P1.2. Адаптивный upload-бюджет

`ChunkBuilder.performPendingUploads`:
- `MAX_UPLOADS_PER_FRAME = 24` остаётся верхней границей;
- стартовый бюджет 4;
- после каждого батча: если elapsed > 3 ms, бюджет масштабируется вниз
  пропорционально (`budget * 3 ms / elapsed`), иначе растёт на 1;
- пол 1, потолок 24.

Это убирает 21 ms спайк, не меняя FIFO-порядок и API. `filterChunkBuilds`
и `DequeDrain` не переписываются. Загрузка может стать на 1–2 с длиннее —
приемлемо ради ровных кадров.

### P0.1. Настоящий AABB-vs-frustum тест

`MixinFrustum.fastAabbTest`: вместо `Frustum.isBoxInFrustum` (8 углов × 6
плоскостей) — точный тест «положительного угла»:
для каждой плоскости `(a,b,c,d)` берётся угол AABB, максимизирующий
`a*x+b*y+c*z`; если максимум `<= 0`, весь бокс вне плоскости. 6 плоскостей ×
3 умножения вместо 6 × 8. Результат математически идентичен 8-угловому тесту
для AABB; камера-относительные координаты вычитаются так же, как в
`Frustum.isBoxInFrustum`.

`Frustum` поля: `@Shadow private final ClippingHelper clippingHelper;`
(`ClippingHelper.frustum` — public `float[6][4]`) и `@Shadow private double
x, y, z;`. Сигнатура `FrustumExtended.fastAabbTest` не меняется; Oculus в неё
не инжектится.

### P0.2. Renderable-only visible list

`ChunkGraphNode` получает `boolean renderable`; `ChunkCuller` —
`onSectionRenderStateChanged(x,y,z,boolean)`; `ChunkGraphCuller` собирает
`IntArrayList renderableIds` во время того же BFS и возвращает её из
`computeVisible`. `isSectionVisible`/`lastVisibleFrame` по-прежнему
размечаются для **всех** посещённых узлов — entity culling, shadow frame split
и Oculus-probe не меняются.

Флаг ставится:
- при загрузке секции: `render.needsRebuild() || !render.isEmpty()`;
- в `ChunkRenderManager.scheduleRebuild`, когда `scheduleRebuild` вернул
  `changed`: `true`;
- в `onChunkRenderUpdates`: `!data.isEmpty() || render.needsRebuild()`
  (ставится до/после `setData` безопасно: `needsRebuild` уже сброшен
  `createRebuildTask`, но повторный block update мог его поднять).

`computeVisible` возвращает только renderable-ID; `[CULL]` логирует
`visible=` (renderable) и `candidates=` (весь BFS). Пустые секции без
rebuild больше не доходят до `addChunk`.

---

## 4. Oculus seam: что не меняется

- типы `importantRebuildQueue`/`rebuildQueue`/`sortQueue` — FIFO, `reset()`
  продолжает вызывать `clear()` на двух rebuild-полях;
- `updateChunks()` остаётся cancellable at HEAD;
- `addChunk` сохраняет `render.canRebuild()` (redirect shadow pass) и
  `computeVisibleFaces` (inject shadow pass);
- `computeVisible`/`isSectionVisible` сигнатуры и main/shadow frame split — без
  изменений; `computeVisible` по-прежнему синхронный;
- `chunkRenderLists`/`tickableChunks`/`visibleBlockEntities`/`visibleChunkCount`/
  `dirty` — типы и свопы не трогаются;
- атрибуты 0–9, XHFP stride 44, `u_TextureScale`, `bindTexture`, `begin(BlockRenderPass)`,
  `setupDrawBatches`, `addIndirectDrawCall(IIII)`, `createRegionTessellation` — без
  изменений.

`ChunkCuller` получает новый метод; в дереве только `ChunkGraphCuller`
реализует интерфейс, Oculus его не реализует (проверено grep по
`Oculus-1.12_`).

---

## 5. Acceptance

Один и тот же мир/позиция, Oculus off, shaders off, RD 32:

1. **Nether start:** `[QUEUE] rebuild` peak ≤ ~1/3 от 7 296; нет
   `[HITCH] uploads > 5 ms`; загрузка не дольше ~1.5×.
2. **Movement 60 s:** `[CULL] search` и `add` без спайков > 5 ms на
   20–26k candidates; `[FRAME] avg` ≤ 2.8 ms (цель ~400 fps), static не хуже
   2.0–2.4 ms.
3. **Корректность:** нет пропавших/мигающих чанков на границе тумана; стекло
   и static sort корректны; Oculus mixins применяются (`MixinApplyError` нет);
   `[CHUNKGRAPH]` shadow/main frame не совпадают.
4. **Регрессии:** `directPool` не хуже 143.59 MiB; `[QUEUE] sort` не растёт в
   покое.

Если H3 не подтвердится (`search` не падает), следующий срез — async BFS с
copy-on-write графом и отдельным shadow-слотом; только после отдельного
плана и проверки Oculus shadow pass.

---

## 6. Rollback

- Перед деплоем: backup `<jar>.bak-yyyyMMdd-HHmm`.
- Откат — только этот срез; static sort `bdab592` не откатывать.
- Если `MixinFrustum` не применится (`@Shadow` field not located) — вернуть
  старый jar; shadow-поля сверить с MCP `Frustum.java`.
- Если появятся дыры на границе тумана — откатить P1.1, остальные пункты
  оставить.

---

## 7. Явно не в этом срезе

- async/off-thread BFS и double-buffered visible list (H5, shadow-контракт);
- distance-priority очереди (seam break, уже откатывались);
- depth/HZB/queries (отдельный экспериментальный срез);
- GC/allocator и JVM-флаги (`DEAD (out of scope)`);
- index-buffer translucency (P4, только после cull/present).

---

## 8. Статус реализации 2026-12-11 (`compiled only`, deployed)

- P1.1 fog-gate, P1.2 adaptive uploads, P0.1 fast AABB, P0.2 renderable list:
  `implemented`; `compileJava` + `reobfJar` SUCCESS; клиент не запускался.
- Jar: `relictium-1.2.0.jar`, **1 346 064 B**, SHA-256
  `237F26A08965BAC94BF5B90B74392135F24242F38C8931B686580630386C9F39`;
  backup `.bak-20261211-1947`; `relictium-1.2.0-dev.jar` не деплоился.
- Build environment: артефакт RFG 1.4.1 не резолвился из настроенного Maven
  (offline), поэтому локальная сборка шла Gradle 8.5 + кэшированный RFG
  1.3.26 через untracked init-скрипты `src/main/java/.rfg-init.gradle` и
  `empty-draws-local.init.gradle`. Изменений `build.gradle`/`gradle.properties`
  в срезе нет.
- Runtime status: `verified 2026-12-11` по прогонам 19:57–20:57; см. §9–12.
  Собирать `[FRAME]`, `[HITCH]`, `[CULL]`, `[QUEUE]`; acceptance — §5.
- Async BFS остаётся отложенным: fast AABB — первая проверка H3. Если
  `[CULL] search` всё ещё >5 ms, следующий срез — copy-on-write async с
  отдельным shadow-слотом и проверкой `MixinChunkGraphCuller`/
  `ShadowRenderer` контракта.

---

## 9. Прогон 19:57–20:27 (jar 1,346,064) — результат

- Новый jar загружен: в `[CULL]` есть `candidates=`; Mixin/GL/crash-ошибок
  нет.
- **P1.2 uploads — `verified 2026-12-11` по логу:** `[FRAME] uploads=0.17–0.20
  ms`; спайк 21.29 ms исчез.
- **P1.1 fog-gate:** вход в Nether — `[QUEUE] rebuild=0/1/2`; очередь
  проходит мгновенно, как и ожидалось. `rebuild=8503` в 20:27:11 — это
  возврат/переход, не вход.
- **P0.2 renderable — insufficient в полном Nether:** почти все секции
  непустые, поэтому `visible≈candidates` (25–27k). `[CULL] 20:26:45
  add=28.24 ms visible=27352 rendered=356`.
- **P0.1 fast AABB — работает:** на том же кадре `search=1.84 ms`, BFS больше
  не главный.
- Остальные спайки: `tick=39.82 ms` (20:26:11), `other=77.06 ms` (вход в
  Nether), `cull=100.41 ms` (20:27:12; природа не доказана — возможен GC),
  server `Can't keep up! 8122 ms behind`. Это worldgen/tick/GC, не очередь.
- Heap 935 → 4784 MiB; direct pool ~212 MiB; `gc.log` отсутствует.

Вывод: fog-gate и uploads сработали; оставшийся renderer-side hotspot —
`add` по 27k секций за туманом. Добавлен fog-фильтр в
`ChunkGraphCuller.computeVisible`.

## 10. Срез 2026-12-11b: fog-filtered cull list (`compiled only`, deployed)

- `ChunkCuller.setFogCulling(enabled, cutoffSq)`; `ChunkGraphCuller` фильтрует
  `renderableIds` по тому же XZ fog-plane, что `ChunkRenderManager.addChunk`
  (центр секции, `< cutoff`); `isSectionVisible`/`lastVisibleFrame` по-прежнему
  размечают все посещённые узлы. `computeVisible`/`isSectionVisible`
  сигнатуры не менялись; Oculus mixer не затрагивается.
- Jar `relictium-1.2.0.jar` **1 346 438 B**, SHA-256
  `C1178B6AF9FAE0CC2FB124D928E6B2E2CC3AE372FEEC0F2FD536656E1E84EE8C`;
  backup `.bak-20261211-2032`; **`verified 2026-12-11`**: Nether
  `visible=206/335` против `candidates=15844/26169`, `add=0.06–0.10 ms`
  (см. §11–12).
- Acceptance: `[CULL] add` на ~27k кандидатах падает до ~1 ms; `visible`
  ≈ rendered + rebuild/sort внутри тумана. Если `cull=100 ms` остаётся при
  малом `visible`, это GC/пауза, а не add.

## 11. Прогон 20:42–20:47 (jar 1,346,438) — GC/present separation

- **Fog-фильтр работает:** `[CULL] 20:45:32 visible=206 candidates=15844
  rendered=195 add=0.06 ms`; `20:43:58 visible=5300 candidates=26406
  rendered=4032`; `20:44:37 visible=3706 candidates=23473 rendered=3458`.
  `add` — 0.06–2.04 ms.
- **Steady Nether `[FRAME]`:** `20:43:25 avg=2.91 ms max=101.27`;
  `20:45:45 avg=3.41 ms max=94.06`. Спайки 4–10/10–20/20+ ms:
  305/97/7 и 424/35/13. F3 94–128 fps — мгновенное значение после спайка;
  5-секундное среднее 293–343 fps.
- **`search`-спайки — GC:** `20:44:37 search=17.57 ms` при GC real=10 ms /
  STW=15.1 ms; `20:45:32 search=25.55 ms` при GC real=20 ms / STW=23.8 ms.
  `add` при этом мал. Fast AABB работает; **`DEAD: async BFS для устранения
  search-спайков`** — они GC-коррелированы, не CPU BFS.
- **`present` 30–78 ms — не GC:** `20:43:17 present=78.05` при STW=0.1 ms;
  `20:44:00 present=43.79` STW=0.1; `20:44:35/40 present=30.78/31.74`
  STW=0.1–0.2. Это доминирующая фаза игровых >20 ms кадров — P3.
- `other=94.32 ms` в 20:44:50 — перезагрузка измерения; `tick=31.03 ms` в
  20:45:05; server `Can't keep up! 2916 ms behind` — worldgen/server.
- Крупнейшие GC: 80 ms в 20:42:53/20:44:54, 70 ms в 20:45:47, 60 ms в
  20:45:44 — вокруг загрузки/перезагрузки Nether. G1 уже с
  `MaxGCPauseMillis=50`; кастомный GC/JVM-ключи — вне продукта.
- **Контрольный прогон P3:** 60 с в Nether с **закрытым F3** и без
  скриншотов. Если `present`-спайки исчезают — это был измеритель/снимок
  экрана; если остаются — добавить GPU-таймер (`GL_TIME_ELAPSED`) или
  Nsight и отделить GPU от driver/compositor.

## 12. Контрольный прогон 20:55–20:57 (та же сессия) — present снят

- Nether #2: 20:55:12–20:56:05; Nether #3: 20:56:50–20:57:47 (paused).
- **`present`-спайки исчезли:** `present ≤1.49 ms` во всех новых Nether-окнах
  против 78.05/43.79/31.74/30.78 ms ранее. Это **не chunk renderer**;
  вероятная причина — F3-график/оверлей или снимок экрана (один скриншот
  20:55:09 всё же был, но вне Nether-окон). `present` в P3 закрыт как
  измеритель/оверлей, не рендерер.
- Fog-фильтр: `[CULL] 20:55:44 visible=335 candidates=26169 add=0.10 ms`;
  очередь в Nether #3 почти всегда `rebuild=0`. В 20:55:59 был load-всплеск
  `rebuild=10135` + server `Can't keep up! 2368 ms behind`.
- Оставшиеся 20+ ms спайки — **GC/worldgen/tick**, не cull:
  - `20:56:30 draw setup=47.46 ms` ↔ GC 40 ms (20:56:30.558);
  - `20:57:46 add=74.71 ms` ↔ GC 70 ms (20:57:46.804) + `Saving and pausing
    game` 20:57:47; `visible=2255`, add сам по себе мал;
  - `20:55:59 search=87.08 ms` при server `Can't keep up!` и
    `rebuild=10135`; `20:57:05 frame=126.9` при `tick=38.42` и GC 80 ms.
- Steady Nether #3 `[FRAME]`: `avg=1.84–3.68 ms` (272–543 fps) в тихих
  окнах; 20+ ms спайки — загрузка/GC. 4–10/10–20/20+ counts остаются
  высокими, но это build/world/GC, не draw path.
- GC по минутам: 20:47–20:54 — 1–3 GC/мин (max 20–30 ms); 20:55–20:57 —
  8–12 GC/мин (max 100/80/70 ms). Это загрузка Nether/чанков; G1
  `MaxGCPauseMillis=50` превышается на load; кастомный GC/JVM-ключи — вне
  продукта.
- **Вывод:** renderer-side cull/queue/upload закрыты; target 400 fps
  достигается в тихих окнах. Остаточные stutter'ы — integrated server/
  worldgen и GC на загрузке; без смены JVM/GC или предгенерации мира их
  нельзя убрать клиентским рендерером.

## 13. Чистая сессия 21:04–21:09 — load benchmark, не steady state

- Launch 21:04:30; тот же тестовый мир `New World` (не новый сейв)
  21:07:35; Nether 21:07:43–21:08:36 (53 с); quit 21:09:10.
- **`[FRAME]` в Nether (avg / max / tick / other / cull, ms):**
  - 21:07:44 4.11 / 578.68 / 0.56 / 2.64 / 0.12 (вход/load)
  - 21:07:49 9.11 / 172.08 / 3.79 / 3.16 / 1.17
  - 21:07:54 7.83 / 134.31 / 3.66 / 1.29 / 2.08
  - 21:07:59 6.24 / 53.59 / 2.29 / 1.29 / 1.89
  - 21:08:04 5.26 / 51.26 / 1.76 / 0.91 / 1.87
  - 21:08:09 4.60 / 64.52 / 1.32 / 0.97 / 1.65
  - 21:08:14 4.28 / 67.32 / 1.03 / 0.91 / 1.62
  - 21:08:19 3.64 / 41.10 / 1.06 / 0.65 / 1.31
  - 21:08:24 3.64 / 42.97 / 0.48 / 0.87 / 1.59
  - 21:08:29 2.32 / 150.00 / 0.11 / 1.23 / 0.32 (transition; GC 90)
  - 21:08:34 6.45 / 26.47 / 0.35 / 1.87 / 2.40 (straddles unload;
    overworld rebuild)
- 20+ ms кадры в Nether — **tick 20–42 ms** (серверная загрузка/генерация
  чанков) и **GC 60–90 ms**; cull 1.3–2.1, add 0.06–0.9, uploads ~0,
  present 0.2–0.9. `[CULL] 21:07:58 visible=373 candidates=24186
  add=0.24` — fog-фильтр. `[QUEUE]` в Nether всё время 0;
  `rebuild=8830` в 21:08:29 и `14118` в 21:08:34 — переход/overworld.
- Steady mid-Nether (21:08:19/24) = **3.64 ms (275 fps)**; прогретый
  контроль ранее — 1.84–3.68 ms (272–543). 110–234 fps — холодная
  загрузка Nether, не очередь/cull. 400 fps в момент холодной загрузки —
  не цель рендерера.

## 14. Долгая сессия 21:38–21:42: элитры, очередь пуста

- 315 с; Nether-полёт 21:39:20–21:42:02. `[QUEUE]` пики только на входе:
  `21:39:13 rebuild=3738 build=21 busy=4`; `21:39:18 1730/33/busy=4`;
  `21:39:25 49/busy=4`. После 21:39:25 — `rebuild=0 busy=0` весь полёт.
  Чанки предзагружены; **рендерер их не перестраивает**.
- `[CULL]` в Nether: `visible=315–350` против `candidates=21.9–26k`,
  `add=0.08–0.12`; `search=1.1–2.1 ms` устойчиво, спайки 16.49/27.32/
  54.09/56.33 ms. 56 ms совпал с GC 50 ms (21:40:23.979) — это GC, не BFS.
- `[FRAME]` после загрузки: `avg=3.65 ms` (274 fps) в лучшем окне;
  `21:39:18 avg=12.85 max=123.92` на входе (`build n=7272`).
- >20 ms кадры: **клиентский tick 17–58 ms** в ~55 из 60 (это
  `Minecraft.runTick`, сумма тиков в кадре до 10 при догоне) и **GC
  30–60 ms**; uploads/pass/draw/present — не доминируют. Два cull-выброса
  56.63/27.65 ms тоже GC-коррелированы.
- **Вывод:** stutter на элитрах — **клиентский tick/GC/чанк-стриминг**,
  не очередь, не предзагруженные чанки и не cull-list. `chunk_builder_threads`
  простаивают (`busy=0`); увеличивать их бесполезно. Единственная
  renderer-side статья — cull search 1–2 ms; её может срезать только
  async BFS, но tick-спайки он не уберёт.
