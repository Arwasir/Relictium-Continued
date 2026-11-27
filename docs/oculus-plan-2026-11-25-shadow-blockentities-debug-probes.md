# План: Oculus 1.12.2 — shadow pass, debug probes и шейдерный путь (handoff)

Дата: 2026-11-26. Статус: **план; код Oculus после `e5a878fd9` не менялся**.
Основание — прогон 21:47–22:01, распакованные паки в
`I:\MINECRAFT_MODS\Shaders_examples` и чтение кода обоих проектов.
Relictium: ветка `opencode_branch`, `3525e02`; hotfix `28fd1eb` собран
(`build\libs\relictium-1.2.0.jar`, 1 341 899 B), но **не задеплоен** — клиент
был запущен.

Статус-слова: `implemented` · `partially implemented` · `parsed only` ·
`compiled only` · `unverified` · `verified <дата>` · `DEAD <что опровергнуто>`.

---

## 0. С чего начать следующему ИИ

1. Прочитать этот файл, затем верх `docs/agent-handoff.md` и `docs/kanban.md`.
2. Проверить, какие jar'ы реально лежат в
   `G:\Minecraft\game\home\Forge 1.12.2\mods`: Oculus
   `oculus-mc1.12.2-0.1.jar` (не `-all`, не `-dev`) и Relictium
   `relictium-1.2.0.jar` (не `-dev`). Последний наблюдавшийся Oculus-jar —
   3 259 183 B от 16.11 22:17; исходник — checkpoint `e5a878fd9` от
   17.11 21:25. **Сначала пересобрать Oculus из текущего исходника**, иначе
   нельзя приписывать поведение коду.
3. Начать с T0 (исправить зонды) и T1 (чистый fixed-function), затем T3
   (translucency после hotfix Relictium). T2/T4/T5 — после T0.
4. Не менять Relictium в рамках этого плана. Шов — публичный API, см. §3.3.
5. Каждый срез: `clean compileJava`, `reobfJar`, бэкап
   `<jar>.bak-yyyyMMdd-HHmm`, деплой точного reobf-jar, затем `log-probe`.

---

## 1. Что опровергнуто с плана 25.11 (`DEAD`)

### 1.1. `DEAD: shadowBlockEntities парсится, но не применяется`

Старый план утверждал, что `ShadowRenderer.renderBlockEntities` не проверяет
флаг. Это неверно: проверка стоит **у вызывающего**.

- `PackShadowDirectives` — путь
  `src/main/java/net/coderbot/iris/shaderpack/PackShadowDirectives.java`
  (не `pipeline`), строки 91–95:
  `shouldRenderBlockEntities = properties.getShadowBlockEntities().orElse(true)`.
- `ShadowRenderer` хранит флаги в полях 96–98 и читает их в 137–139.
- `renderShadows` гейтит вызов на **1417–1418**:
  `if (shouldRenderBlockEntities) renderBlockEntities(...)`.
- Сам `renderBlockEntities` (1204–1232) действительно не проверяет флаг, но
  он и не должен: единственный вызов — под гейтом.

`[SHADOW] be=18` — **не** счётчик отрендеренных block entities. См. 1.2.
Пак Complementary/BSL ставит `shadowBlockEntities=false` (распакованные
`shaders.properties`), поэтому ожидаемое значение `renderedShadowBlockEntities`
— 0, а не 18.

### 1.2. `DEAD: [SHADOW] be=18 доказывает, что shadow pass работал после выключения шейдеров`

Строка `[SHADOW] pass done: be=...` печатает
`ShadowRenderer.visibleBlockEntities.size()` (`MixinLevelRenderer.java:279-281`),
а это **статический список кандидатов**, который заполняется
`MixinSodiumWorldRenderer.java:97` из видимых block entities и
пересоздаётся только в `ShadowRenderer.renderShadows` (1256).

Фактический счётчик отрендеренных — `renderedShadowBlockEntities`
(`ShadowRenderer.java:116`, запись 1229), и он виден только в F3 через
`getBlockEntitiesDebugString()` (1511–1512).

Лог 21:48:44 показывает:
`Replacing existing shader pipeline: DeferredWorldRenderingPipeline` →
`Restored default Sodium shader pipeline` → `Destroying pipeline ... overworld` →
`Creating pipeline ... overworld` → `Restored default Sodium shader pipeline`.
После этого `[TERRAIN FEED]` идёт `override=null`, `HFPModelVertexType`,
`extended=false`. `FixedFunctionWorldRenderingPipeline.renderShadows` — заглушка
(41–43), поэтому `visibleBlockEntities` остаётся от последнего Deferred-кадра,
и зонд продолжает печатать 18. Это **устаревший инструмент**, а не работающий
shadow pass.

### 1.3. `DEAD: toggle-off оставляет Deferred world pipeline / shadow renderer активным`

Опровергается тем же логом 21:48:44: пайплайн уничтожен и создан заново
(`PipelineManager.preparePipeline`, `Iris.reload` → `destroyEverything` →
`loadShaderpack` → `preparePipeline`, `Iris.java:564-597`). Дальше работает
`FixedFunctionWorldRenderingPipeline`, у которого `renderShadows` — stub.
`[SHADOW-ENTITY-CTX]` после этого всё ещё выполняется, потому что
`MixinLevelRenderer.iris$renderTerrainShadows` (164–283) не проверяет тип
пайплайна; это отдельная работа, а не shadow pass.

### 1.4. `DEAD: рост directPool 926→1008 MiB был debug-readback'ами Oculus`

Классификационный прогон 26.11 дал `directPool=2040buf/191.32MiB`
**константой** при `n=0` и `direct=+0.00`. Основной рост прежнего билда — это
retained CPU-копии translucent-секций, а не readback'и. У Oculus остаются
тяжёлые зонды (`shadowMapProbe` читает `float[resolution*resolution]` — при
2048² это 16 MiB за вызов, два вызова в 5 с; PNG раз в 30 с), но их вклад в
directPool не доказан. Их всё равно нужно гейтить (T4), но нельзя продавать
это как объяснение уже исчезнувшего роста.

### 1.5. `DEAD: в block.properties нет простого glass`

В распакованных паках glass есть:

- ComplementaryUnbound `shaders\block.properties:409-410`:
  `block.32008=glass`, `block.32012=glass_pane`; вода — 407:
  `block.32000=water flowing_water`; `layer.translucent=glass glass_pane beacon`
  (424).
- BSL v10.1.8 `shaders\block.properties:219-247`: вода `block.20000`,
  стекло/панели `block.20100` и цветные 20151–20175.

BSL в `program\gbuffers_water.glsl:832-864` и `program\shadow.glsl:233-243`
делит `mc_Entity.x` на 100, поэтому 20100 → glass (`mat=2`). Простое
`[MATID]` логирует только воду по условию
`MixinChunkBuildBuffers.java:72-82`; это не доказывает отсутствие glass-ID.
Гипотеза «пак не знает glass» не поддерживается.

---

## 2. Проверенные факты (2026-11-26, из лога)

### 2.1. Сводная таблица прогонов

| Прогон | Режим | Кадр, ms | render | setup | present | other | directPool | sort max | Примечание |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 25.11, без Oculus | vanilla | **2.11** | 0.58 | 0.40 | 0.30 | 0.99 | 296–394 MiB | 44–60 | baseline |
| 25.11 22:27, Oculus | shaders off, старый билд | 6.40 | 1.45 | 0.99 | 0.63 | 3.71 | 926→1008 MiB | — | `never-entered` |
| 25.11 22:29, Oculus | Complementary, XHFP | 12.55 | 1.81 | 1.15 | 0.77 | 8.59 | 926→1008 MiB | 44 | `be=6` |
| **26.11 21:53, Oculus** | Complementary до 21:48:44, затем off | **4.40–4.90** | 1.02–1.16 | 0.80–0.89 | 0.40–0.45 | 2.83–3.12 | **191.32 MiB const** | 37 | `be=18` — stale |
| 26.11 21:59–22:01, Oculus | BSL/E-LITE, shaders on | 12.77–14.22 | — | — | — | 6.32–8.18 | 191.32 MiB const | 94 | скриншот пользователя |

Последняя строка — не чистый Complementary: в 21:58 загружен BSL v10.1.8, в
22:00 — E-LITE. Сравнивать её с 25.11 нельзя без фиксации пака.

### 2.1.1. Прогон 22:16 без Oculus (classification build)

- Oculus-jar отсутствовал; FML: `This world was saved with mod oculus which
  appears to be missing`. Deployed Relictium — classification build
  1 341 673 B (21:37), не hotfix.
- `relictium-options.json`: `translucency_sorting=true`,
  `translucency_sort_threshold=4.0`, поля
  `translucency_static_classification` нет → classification build работал с
  default `true`.
- `[FRAME]` в покое 2.74–3.00 ms, в движении 6.40–7.65 ms; `[QUEUE]`
  max_sort=7; `directPool` 191.32→218.00 MiB на загрузке, затем плоско.
- Стеклянная камера всё равно неверна **без Oculus**: это тот же дефект
  classification/порога, а не шейдерный пайплайн.
- Hotfix 1 341 899 B задеплоен в 22:20 с бэкапом
  `.bak-20261126-2220`; клиент PID 9484 всё ещё держит старый jar. До
  перезапуска вывод о фиксе — `unverified`.

### 2.1.2. Прогон 22:29 с hotfix (без Oculus) - `verified 2026-11-26`

- PID 11072, `relictium-1.2.0.jar` 1 341 899 B (SHA-256 `56B567E5...`),
  Oculus отсутствует. Пользователь подтвердил: стекло корректно, FPS заметно
  лучше.
- `[FRAME]`: 2.30–2.98 ms в покое; render 0.49–0.74, draw setup 0.32–0.52,
  present 0.26–0.37, `other=1.46–1.71`. HUD 230 fps в движении; всплески на
  графике — старт/present, не steady state.
- `[QUEUE]`: max_sort=24 (classification build давал 7), в покое 0;
  max_rebuild=12431 на загрузке. Сортировка идёт только при движении.
- `[FRAME] build`: `directPool=5579buf/317.25MiB` const. Рост с 221 MiB —
  ожидаемая retained-копия для всех `DYNAMIC`; утечки нет (`direct=+0.00`).
- Ошибок `ERROR`/`Exception`/`MixinApplyError`/GL нет. Отдельные `[HITCH]`
  (pass=22.55/gl=21.65, present=40.04, update=27.24) — старт/present/GC,
  не очередь сортировки.
- Для Oculus это новый baseline: сортировка Relictium проверена без Oculus;
  следующий срез — plane-crossing триггеры, затем index-buffer (R-10).

### 2.1.3. Static sort 22:46 - `compiled only`, deployed

- Relictium now sorts `STATIC` translucent sections once at build with the
  canonical normal-relative camera, like Embeddium; `STATIC` has no retained
  CPU copy and never enters the runtime sort queue. `DYNAMIC` keeps the
  retained copy and 1-block threshold.
- Jar 1,343,590 B, SHA-256
  `249BB8C47F07074E7BE0297E56E4EC6C1038CD46E78F3EC0CA695ED47C4F2449`,
  backup `.bak-20261126-2252`. The client must be restarted to load it.
- For Oculus this changes the translucency baseline: verify glass with shaders
  off/on and compare `[QUEUE] sort`/`directPool` against the 22:29 run
  (max_sort=24, 317.25 MiB). Status `compiled only` until the client run.
- The 23:06 run still had `translucency_static_classification=false` in
  `relictium-options.json`, so it remained all-`DYNAMIC` (max_sort=31,
  directPool=314.53 MiB; 2.19-2.41 ms rest, 2.60-3.28 ms motion). The
  environment denies writing that config file; it must be changed manually to
  `true`/`1.0` and the client restarted. Do not use this run as static-sort
  evidence.
- 2026-11-27 21:00 with the option true: static sort is verified. Glass is
  correct; `directPool=2743buf/143.59 MiB`; `sort=0` at rest; `sortMax=24` only
  during a load burst. Frames 2.26-2.36 ms rest / 2.86-2.95 ms motion. The
  perceived x2 is a transient: `present=45.83`, `other=47.40/24.77`,
  `update/cull=30-33`, `uploads=22.88` in `[HITCH]`; the sort queue is not the
  bottleneck. Next: identify present/GC and cull spikes before touching
  dynamic sort/index buffers.
- The 440 -> 160 fps screenshots are a single `frame=49.65ms
  present=45.83` at 21:00:07; the 5-second `avg=2.93ms max=49.65ms` hides it.
  The 444 fps side is ~2.2 ms. Do not compare `[FRAME] avg` with the HUD.
  `20:59:49` is a separate GC-like stall (`other=24.77`, heap 3622->1897 MiB);
  `21:06:51/59` repeat `present=30ms`. JFR/GC correlation is the next step.
- JFR `motion-20261127.jfr` (21:16:03-21:18:03) confirms GC pauses of
  13.6/15.0/16.7 ms align with `[HITCH] other=19.03/32.88/20.59`. The 45 ms
  `present` at 21:00:07 is outside the recording and still unattributed; a
  new recording must reproduce that exact stall.
- JFR `motion-20261127-b.jfr` (21:23:04-21:26:04): GC pauses 8.7/17.4/22.0 ms,
  heap 5.4-5.5 GB -> 1.3-1.5 GB; live heap ~1.3 GB, ~4 GB garbage. Live
  histogram: byte[] 246.7 MB, long[] 99.5 MB, Object[] 48.7 MB, maps ~70 MB.
  `21:24:48 pass=19.17` matches GC; `21:25:18 present=18.23` and the 45.83 ms
  present do not. `21:25:24 cull=26.43` is a separate cull spike. Next:
  allocation/GC reduction and cull budget before present/GPU work.

### 2.2. Что подтверждено в прогоне 21:47–22:01

- `[TERRAIN FEED]` до 21:48:44:
  `pass=SOLID override=IrisChunkProgram vertexType=XHFPModelVertexType
  extended=true`; после — `override=null`, `HFPModelVertexType`,
  `extended=false`.
- `[FRAME]`: 4.10–4.80 ms; render 0.92–1.12, draw setup 0.72–0.87,
  present 0.35–0.44, other 2.71–3.07.
- `[FRAME] build`: `directPool=2040buf/191.32MiB` постоянно; heap растёт
  3155→3843 MiB; `n=0`, `direct=+0.00`.
- `[QUEUE]`: max_sort=37, max_rebuild=21949 (загрузка); в покое все нули.
  В шейдерном прогоне 21:56 max_sort=94.
- `[SHADOW]`: `be=18` с 21:48:45 до 21:54:02 — stale (см. 1.2).
- `[MATID]` один раз: вода `blockId=32000` (Complementary).
- GL 1282: три `[TERRAIN FB]` в 21:48:35,
  `viewport=0,0,2048,2048 gbufSize=2560x1372 err=1282`; после выключения
  шейдеров ошибок нет. Зонд читает `err` в
  `DeferredWorldRenderingPipeline:2090` **до** своих readback'ов; источник не
  локализован.
- Парсерные WARN: `BIOME_NETHER_WASTES`, `BIOME_CRIMSON_FOREST`,
  `BIOME_WARPED_FOREST`, `BIOME_BASALT_DELTAS`, `BIOME_SOUL_SAND_VALLEY`,
  `block.10516` — современные ID пака, не краш.
- `MixinApplyError` и `@Shadow ... was not located` отсутствуют.

### 2.3. Relictium hotfix — состояние на момент плана

- Код: `28fd1eb`; документация: `3525e02`; ветка `opencode_branch`.
- `translucency_static_classification=false` по умолчанию; все translucent
  секции — `DYNAMIC`; порог движения принудительно 1 блок, когда
  классификация выключена.
- Собранный jar: `relictium-1.2.0.jar`, 1 341 899 B, 22:03:13; dev-jar
  1 326 515 B. Задеплоен пока прежний classification-jar 1 341 673 B.
- **Перед проверкой translucency задеплоить hotfix**; иначе тест повторяет
  старый дефект.

---

## 3. Relictium 1.2.0: что Oculus обязан знать

### 3.1. Сборка и деплой

- Oculus компилируется против MCP-dev-jar:
  `Oculus-1.12_\build.gradle:70` —
  `implementation files("libs/relictium-1.2.0-dev.jar")`.
  Если меняется шов Relictium, обновить этот dev-jar; **никогда** не деплоить
  его в `mods`.
- `reobfJar` Oculus берёт вход из `shadowJar` (`build.gradle:133-135`).
  Деплой — только `build\libs\oculus-mc1.12.2-0.1.jar`; `-all.jar` и
  `-dev.jar` — никогда.
- Relictium деплой — только `build\libs\relictium-1.2.0.jar`; бэкап
  `<jar>.bak-yyyyMMdd-HHmm`.
- Java 8 Zulu: `N:\Programs\Java_8_ZULU`. Команды из `docs/agent-handoff.md`:
  `.\gradlew.bat clean compileJava`, затем `.\gradlew.bat reobfJar`.
  Не продолжать после упавшей сборки; не убивать Java-процессы вслепую.

### 3.2. Translucency-путь Relictium

- Опции: `SodiumGameOptions.java:40-42` —
  `translucencySorting=false`, `translucencyStaticClassification=false`,
  `translucencySortThreshold=1.0F`.
- `ChunkBuildBuffers.java:126-138`: по умолчанию `DYNAMIC`; `classify()`
  вызывается только при включённой классификации; при `NONE` сортировка не
  выполняется; уровень пишется в `ChunkMeshData`.
- `ChunkBufferSorter.classify` (`:47-157`) различает `NONE` (≤1 квад или
  копланарные), `STATIC` (параллельные плоскости), `DYNAMIC` (разные
  нормали). `sortStandardFormat` (`:159-201`) поддерживает HFP/XHFP/SFP;
  чужие форматы не трогает.
- `ChunkRenderManager.java:130-145`: при выключенной классификации порог
  принудительно 1.0; `:202-220` — постановка в `sortQueue` только для
  `DYNAMIC`, с `sortQueued` и проверкой расстояния; `:573-586` — валидация
  при dequeue (`needsSort && !needsRebuild && canRebuild`).
- `ChunkRenderContainer.java:40-44,120-163,180-188,305-315`:
  `rebuildableForTranslucents = (level == DYNAMIC)`, `needsTranslucencySort`,
  `markTranslucencySort`, `sortQueued`.
- `ChunkRenderTranslucencySortTask.java:56-103`: копирует retained CPU-буфер,
  сортирует и создаёт новый mesh; только `DYNAMIC`.
- Retained copy: `MultidrawChunkRenderBackend.java:152-161` и
  `ChunkRenderBackendOneshot.java:55-61` — только для `DYNAMIC`.
  `directPool` в 191.32 MiB — это и есть цена DYNAMIC-only.
- `ShaderPipelineManager` (`:21-48`) при смене пайплайна удаляет старый;
  Oculus `PipelineManager.destroyPipeline` (`:123-145`) сначала сбрасывает
  активный пайплайн, затем чистит карту. Не менять этот порядок.

### 3.3. Шов — не ломать

- `ChunkRenderShaderBackend` делегирует `createShaders` / `begin` / `end` /
  `delete` / `getVertexType` активному `IShaderPipeline`
  (`ChunkRenderShaderBackend.java:72-159`).
- Oculus инжектится в **`begin(BlockRenderPass)`** HEAD. Relictium никогда не
  вызывает no-arg `begin()`; не переименовывать и не менять арность.
- Не менять `setupDrawBatches`, `addIndirectDrawCall(IIII)`,
  `createRegionTessellation`.
- Атрибуты 0–9, `u_TextureScale`, XHFP stride 44, смещения — контракт с
  патченными шейдерами.
- В render package — **ноль** `bindTexture`; атлас unit 0, lightmap unit 1.
- Поля shadow-list swap и `MixinChunkRenderManager` — не менять:
  `ObjectArrayFIFOQueue` для `importantRebuildQueue`/`rebuildQueue`
  (`MixinChunkRenderManager.java:33-38`), redirect'ы `reset()V`
  (127–151), `updateChunks()V` HEAD cancel (153–158), `addChunk`
  `canRebuild` redirect (106–116).
- `MixinChunkRenderRebuildTask` — `require=1` redirect'ы
  (`setRenderOffset`, `renderModel`, `FluidRenderer.render`,
  `hasTileEntity`); вызовы не удалять.
- `MixinBlockRenderer` — HEAD/renderQuad `ColorABGR.mul`.
- `MixinSodiumWorldRenderer` — swap visibility state и
  `visibleBlockEntities` (94–99); не ломать.
- Oculus-пайплайн прямой, gbuffer не пишет; не добавлять сюда gbuffer-вывод.

---

## 4. Задачи

### T0 — исправить инструмент `[SHADOW]` (P0)

Файлы: `ShadowRenderer.java`, `MixinLevelRenderer.java`,
`DeferredWorldRenderingPipeline.java`/`Iris.java`.

1. Добавить публичный getter для `renderedShadowBlockEntities` (или
   `debugSummary()`), чтобы `MixinLevelRenderer` печатал:
   `be_rendered=... be_visible=... pipeline=...`.
2. В `ShadowRenderer.destroy()` (1483–1485) сбрасывать статические
   `visibleBlockEntities = null`, `renderedShadowBlockEntities = 0`,
   `renderedShadowEntities = 0`; при необходимости — в
   `Iris.destroyEverything` рядом с `ShadowRenderingState.resetDirectives()`
   (`Iris.java:615`). Иначе после teardown зонд снова покажет чужой список.
3. Поправить комментарий у зонда (`MixinLevelRenderer:269-275`): сейчас он
   утверждает, что `be=never-entered` означает early-return по shadow
   distance; это неверно и для FixedFunction, и для stale-списка.
4. В `MixinLevelRenderer` после получения `pipeline` (207) и до
   `iris$shadowLevelRenderer`/`prepare` (213–265) выйти, если
   `pipeline instanceof FixedFunctionWorldRenderingPipeline`. Это убирает
   `[SHADOW-ENTITY-CTX]` и подготовку диспетчеров в fixed-function, где
   `renderShadows` — stub. Проверить, что vanilla `RenderGlobal.renderEntities`
   по-прежнему сам готовит диспетчеры (он это делает позже).
5. Acceptance: при `enableShaders=false` в логе либо нет `[SHADOW]`, либо
   `pipeline=FixedFunction be_rendered=0 be_visible=0`; `[SHADOW-ENTITY-CTX]`
   отсутствует; визуальных изменений нет.

**Статус:** `parsed only` до клиентского прогона.

### T1 — чистый fixed-function: измерить остаток `other` (P0)

1. Пересобрать Oculus из текущего исходника и задеплоить точный jar.
2. Запустить **сразу** с `enableShaders=false` (не toggle), та же сцена,
   F3 закрыт, 60 с. Снять `[FRAME]`, `[FRAME] build`, `[QUEUE]`, `[SHADOW]`.
3. Сравнить с no-Oculus 2.11 ms. Ожидание: после T0 `[SHADOW]` не врёт;
   если `other` всё ещё ~2.7 ms, добавить один таймер вокруг
   `pipeline.renderShadows` и `beginLevelRendering` (глобальный лимит 5 с)
   и проверить, покрывает ли он разницу. Убийственное условие: если сумма
   таймеров < 0.5 ms, остаток — present/драйвер, а не shadow.
4. Не сравнивать fixed-function с шейдерным прогоном и не приписывать
   разницу чанк-пути: `[TERRAIN FEED] override=null` означает дефолтный
   HFP-шейдер Relictium.

**Acceptance:** разница объяснена измеренным span'ом; иначе — `unverified`.

### T2 — shadow block entities: проверить, а не «чинить» (P1)

1. Использовать исправленный зонд T0. Паки: ComplementaryUnbound
   (`shadowBlockEntities=false`), BSL (`false`), Shrimple (`true`).
2. Ожидание: `be_rendered=0` и F3 «disabled by pack» для false; >0 для true.
3. Если при false `be_rendered>0`: залогировать `shouldRenderBlockEntities`
   из `ShadowRenderer` и `PackShadowDirectives` (91–95), проверить
   профильные директивы пака. Только после этого трогать гейт; вероятная
   причина — не парсинг, а профиль/переопределение.
4. Не менять Relictium.

**Acceptance:** `verified` по трём пакам; иначе — `unverified`.

### T3 — translucency со включёнными шейдерами (P0, cross-project)

1. Задеплоить Relictium hotfix 1 341 899 B (бэкап обязателен). Проверить
   `[TERRAIN FEED] pass=TRANSLUCENT override=IrisChunkProgram
   vertexType=XHFPModelVertexType extended=true`.
2. Тот же стеклянный стенд, **отдельно** ComplementaryUnbound и BSL из
   `I:\MINECRAFT_MODS\Shaders_examples` (не zip'ы). F3 закрыт.
3. При `translucency_static_classification=false` в движении `[QUEUE] sort`
   должен быть >0; в покое 0. Если порядок исправился — причина была в
   classification/пороге. Если нет — перейти к 4.
4. Одноразовый `[MATID]` для `Blocks.GLASS`, `Blocks.STAINED_GLASS`,
   `Blocks.STAINED_GLASS_PANE` в `MixinChunkBuildBuffers.iris$setMaterialId`
   (TEMPORARY, cleanup list). Ожидание: Complementary 32008/32012, BSL
   20100; вода — 32000/20000. Если `blockId=-1` — смотреть
   `BlockContextHolder:35-38`, `BlockRenderingSettings`/`LegacyIdMap`.
5. Сверить ветки распакованных паков:
   Complementary `program\gbuffers_water.glsl:195-197` (вода),
   `lib\materials\materialHandling\translucentMaterials.glsl:74-88`
   (glass/pane), `program\shadow.glsl:59-71,157-167`;
   BSL `program\gbuffers_water.glsl:832-864` (деление на 100),
   `program\shadow.glsl:233-243`.
6. Если material ID корректен, остаётся ограничение per-section сортировки:
   следующий срез — plane-crossing триггеры для `DYNAMIC`, затем
   index-buffer сортировка с Oculus (R-10). Не менять шов без отдельного
   согласования.

**Acceptance:** стекло корректно и с Complementary, и с BSL; `[QUEUE] sort>0`
в движении; `directPool` стабилен; нет `MixinApplyError`.
Если корректно только с одним паком — зафиксировать оба результата, не
выбирать молча.

### T4 — гейтинг debug-проб (P1)

Файлы: `DeferredWorldRenderingPipeline.java`, `ShadowRenderer.java`,
`IrisChunkProgram.java`, `IrisConfig.java`.

- `IrisConfig.areDebugOptionsEnabled()` уже есть (`IrisConfig:33,51,107-108`);
  сейчас он включает только debug-callback, но не пробы.
- Под одним флагом (`enableDebugOptions`, по умолчанию false) убрать:
  `debugReadback*` (1176–1210, 1218+), `debugHandProbe` (1475+),
  `debugDepth*` (1278+), `[TERRAIN FB]` (2087–2119), `[ENTPROBE]` (649),
  `[HAND-PRE]` (1402), `[HANDFINAL]` (1449), `[SYNC DEBUG]`,
  `[SHADOWMAT]` (`IrisChunkProgram:155-188`), `shadowMapProbe`/
  `[SHADOWMAP]`/`[SHADOWPNG]` (`ShadowRenderer:586-722,1366,1446`),
  `[SHADOWGL]`.
- Оставить lifecycle-строки (`Installed`/`Restored`, `Destroying`/`Creating`)
  и одну строку `[SHADOW]`.
- `shadowMapProbe` читает `float[resolution*resolution]` (16 MiB при 2048²)
  каждые 5 с и пишет PNG раз в 30 с; это отдельный источник аллокаций/хитчей.
- Acceptance: при выключенном флаге нет `[READBACK]`/`[HAND]`/`[DEPTH]`/
  `[SHADOWMAT]`/`[SHADOWMAP]`/`[SHADOWPNG]`/`[SYNC DEBUG]`; `other` и
  hitches измерены до/после; `directPool` в покое не растёт. Не заявлять
  падение directPool как доказательство — он уже 191 MiB.

**Статус:** `parsed only` до прогона.

### T5 — GL 1282 в переходе шейдеров (P2)

- Воспроизвести 21:48:35: три `[TERRAIN FB] err=1282` при
  `viewport=2048x2048`, `gbuf=2560x1372`, до выключения шейдеров.
- Зонд читает `err` в `DeferredWorldRenderingPipeline:2090` **до** своих
  readback'ов, поэтому виноват не `readPixels` этого зонда. Локализовать
  `GlErrorProbe.check` на: создание/удаление пайплайна, bind shadow FBO,
  bind gbuffer, `GlFramebuffer` attachment. Не маскировать `glGetError`.
- Acceptance: в steady state 1282 нет; если ошибка только в переходе —
  записать точный вызов и не считать её причиной постоянного дефекта.

### T6 — совместимость паков (P3)

- Photon: собрать compile/link лог, зафиксировать partial/unsupported.
- WARN `BIOME_*` и `block.10516` — современные ID; не краш, но ограничение
  пака. Не заявлять поддержку без лога.

---

## 5. Протокол проверки (обязателен)

1. Один и тот же ракурс/сцена, F3 закрыт, окно 60 с; записать pack, его
   версию, `enableShaders`, render distance, разрешение, jar SHA-256.
2. Режимы: shaders off (fixed-function) и on; ComplementaryUnbound и BSL;
   при необходимости Shrimple/Photon.
3. Снять: `[FRAME] frames`, `[FRAME] build` (directPool/heap),
   `[QUEUE]` (max rebuild/sort), `[SHADOW]` (после T0 — rendered/visible/
   pipeline), `[DRAW COUNT]`, `[HITCH]`, `[TERRAIN FB]`, `[MATID]`.
4. Nsight — только при выключенной подсветке frame debugger; террейн-инвариант
   ~209 multi-draw / ~11.6k команд / ~0.41 ms.
5. Ожидания T0: `[SHADOW]` не врёт; `[SHADOW-ENTITY-CTX]` молчит в
   fixed-function. T2: `be_rendered=0` при `shadowBlockEntities=false`.
   T3: `[QUEUE] sort>0` в движении, стекло корректно.
6. После каждого deploy-and-play — `log-probe`, не читать `latest.log`
   вручную.

Шаблон таблицы:

| run | pack | shaders | jar | frame | render | setup | present | other | directPool | sort max | shadow rendered/visible |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |

---

## 6. Ловушки

- **Не верить `[SHADOW] be`** до T0. Это `visibleBlockEntities.size()`, а не
  `renderedShadowBlockEntities`.
- **Не считать `[SHADOW-ENTITY-CTX]` доказательством shadow pass**: он
  выполняется и в fixed-function, до `renderShadows`.
- **Не приписывать toggle-off активный Deferred-пайплайн**: лог показывает
  `Destroying pipeline` → `Creating pipeline`.
- **Не приписывать directPool readback'ам**: 191.32 MiB const — это
  DYNAMIC-only retained copies; зонды всё равно гейтить, но мерить отдельно.
- **Не искать отсутствующий glass в block.properties**: 32008/20100 есть;
  BSL делит ID на 100.
- **Не сравнивать прогоны с разными паками**: 21:59 — BSL, 22:00 — E-LITE,
  не Complementary.
- **Не трогать шов Relictium** без указания, какой код Oculus сломается:
  `begin(BlockRenderPass)`, `setupDrawBatches`,
  `addIndirectDrawCall(IIII)`, `createRegionTessellation`, атрибуты 0–9,
  `u_TextureScale`, XHFP stride 44, `ObjectArrayFIFOQueue`, shadow-list swap.
- **Не добавлять `bindTexture`** в render package.
- **Не деплоить** `oculus-mc1.12.2-0.1-all.jar` / `-dev.jar` и
  `relictium-1.2.0-dev.jar`.

---

## 7. Открытые вопросы

1. Почему fixed-function Oculus всё ещё ~4.4–4.8 ms против 2.11 ms без
   Oculus, если shadow pass — stub? Проверить `[SHADOW-ENTITY-CTX]`,
   `MixinLevelRenderer` hooks, present/composite. Ответ — только после T0/T1.
2. Что именно даёт GL 1282 в 21:48:35: shadow FBO 2048×2048 против
   gbuf 2560×1372? Нужен точный GL-вызов.
3. Стекло после hotfix: classification/порог или per-section сортировка?
   Проверить Complementary и BSL отдельно.
4. `shadowBlockEntities` при false: `be_rendered=0`? Если нет — профиль пака
   или парсинг `PackShadowDirectives`.
5. Photon: какие программы не компилируются/не поддерживаются в 1.12-порте.
6. Нужен ли отдельный `enableProbes` вместо `enableDebugOptions`, чтобы
   диагностика не зависела от debug-callback? Решить по T4.
