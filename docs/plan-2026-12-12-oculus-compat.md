# Агенту Oculus 1.12.2: синхронизация с Relictium e31608c

Oculus `I:\MINECRAFT_MODS\Oculus-1.12_` (`e5a878fd9`), соседний Relictium
`e31608c`. Сначала прочитать Oculus `AGENTS.md`, `docs/agent-handoff.md`.
Совместный запуск **unverified**: сессия 12 декабря 19:26–19:34 без Oculus.

## 1. Сначала зависимость, не переписывать mixin

**verified 2026-12-12** по `build.gradle:70`, `Get-FileHash` и `javap -p`:

| Файл | SHA-256 на момент сверки |
| --- | --- |
| Oculus `libs/relictium-1.2.0-dev.jar` | `6722745869ACEAEFD2CEAE8712B4086DB278B9F9D04D5329A6F120FD81CFB223` |
| Relictium `build/libs/relictium-1.2.0-dev.jar` для компиляции Oculus | `30E8C075CB19ED18A975FD18B413A8F0626781DBDB2E14386E9DE73C170571EC` |
| Клиент `mods/relictium-1.2.0.jar` (reobf), backup `.bak-20261212-1923` | `CA028DF8F97362F4F0607905E84191938F428D9F18DF978839DD986C0850D69F` |

В старом dev нет нового абстрактного `ChunkCuller.setFogCulling(boolean,double)`.
`ChunkGraphCuller` его реализует. Собственный `implements ChunkCuller` в Oculus
не найден. Это расхождение сборок, не доказанный сбой. Не добавлять заглушку.
Из корня Oculus сверить обе версии:

```powershell
$p = 'me.jellysquid.mods.sodium.client.render.chunk'
foreach ($j in 'libs/relictium-1.2.0-dev.jar','../Relictium/build/libs/relictium-1.2.0-dev.jar') {
    Get-FileHash $j
    javap -classpath $j -p -s "$p.ChunkRenderManager" "$p.cull.ChunkCuller" "$p.cull.graph.ChunkGraphCuller"
}
```

Сохранить старый dev вне classpath. Синхронизировать `libs` с dev от той же
сборки, что и reobf, сверить хеши. Чистая сборка Oculus по AGENTS, проверка
refmap. До деплоя backup обоих модов. В mods только `relictium-1.2.0.jar`
и `oculus-mc1.12.2-0.1.jar`, не `-dev` и не `-all`.

## 2. Что проверять в Oculus

Относительно `src/main/java/net/coderbot/iris/compat/sodium/mixin/`:

- `debug/MixinChunkGraphCuller.java:43`: `computeVisible(Vec3d,FrustumExtended,int,boolean):IntArrayList`
  остаётся синхронным, RETURN сохранён. После `370faab` размер результата —
  ID после renderable и fog, не размер BFS. Для кандидатов использовать
  `getLastCandidateCount()` до следующего прохода. Не удерживать возвращаемый
  список: он переиспользуется. Видимость сущностей по `lastVisibleFrame`.
- `e31608c`: проверка RD по направлению шага, вертикальный шаг не меняет XZ.
  Порядок соседей и fallback прежние. `getOrderedIdList()` теперь создаёт
  снимок по запросу; не вызывать каждый кадр. `positions` и `centerChunkY`
  удалены. Не переводить shadow pass на async BFS.
- `shadow_map/MixinChunkRenderManager.java:80–153`: сохранить swap списков,
  `ObjectArrayFIFOQueue` у `rebuildQueue` и `importantRebuildQueue`, защиту
  их чтения в `reset()V`, `updateChunks()V` HEAD и `computeVisibleFaces`.
  Проверить redirect обоих вызовов `ChunkRenderContainer.canRebuild()Z`
  в `addChunk` (rebuild и sort), не ограничивать ordinal=0. В тенях нельзя
  пополнять или очищать main-очереди. `sortQueue` переживает reset. STATIC
  сортируется при сборке, DYNAMIC повторно при перемещении.
- `shadow_map/MixinSodiumWorldRenderer.java:79–173`: сохранить разные frame
  (`| 0x40000000` для shadow) и возврат состояния к main. Если пропадают
  дальние тени, сравнить fog occlusion on/off при одинаковой камере. Если
  кастеры возвращаются, проверить **оба** места фильтрации (`setFogCulling`
  и `addChunk`) и shadow `fastAabbTest`. Если нет разницы, не менять fog.
- `0cfabf6`: TEMPORARY `[TICK]` только для диагностики, не shader hook.
  Удалить из Relictium после атрибуции, не создавать зависимость Oculus.

## 3. Что не менять без воспроизведения

`ChunkRenderShaderBackend` → `IShaderPipeline` / `DeferredWorldRenderingPipeline`,
HEAD `begin(BlockRenderPass)` (не `begin()V`), redirect `ShaderLoader.loadShader`,
`setupDrawBatches`, `addIndirectDrawCall(IIII)`, `createRegionTessellation`.
XHFP stride 44, атрибуты 0–9, `u_TextureScale`. Ноль `bindTexture` в render:
атлас на unit 0 и lightmap на 1 приходят извне. Не добавлять gbuffer в Relictium.

## 4. Клиентская проверка — unverified

RD32 на одном сохранении: Oculus без пака, затем с реальным паком с тенями
(например Complementary). Вращение, полёт, стекло за водой, граница теней,
Overworld → Nether → обратно. Проверить main после shadow, отсутствие поворота
теней вместе с камерой, зависших rebuild и Mixin/GL ошибок. Через log-probe
сохранить обе SHA, пак, время и раздельные frame/visible/candidates. Без
воспроизводимого расхождения не менять миксины профилактически.
