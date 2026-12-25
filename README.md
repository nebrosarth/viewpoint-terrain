# KnoxMapViewpointTerrain

Runtime-компаньон для сгенерированных карт **KnoxMap**: даёт им реальный рельеф
через мод **Viewpoint**. Отдельный Java-мод (JAR), который патчит Viewpoint
через **ZombieBuddy** и рендерит настоящий DEM-рельеф под картами KnoxMap.

Извлечён из репозитория-генератора `KnoxMap` (сам генератор остаётся там; этот
репозиторий — только рантайм-часть).

## Что делает

- **`Patches.java`** — ZombieBuddy-патчи, выполняемые в игре: включает у
  Viewpoint режим рельефа, подменяет его Heights/Relief, рисует палубы мостов
  прямо в рельефе.
- **`Bridge.java`** — общее ядро companion'а: кэш и digest рельефа, выбор
  нативных холлов (Viewpoint Rolling Hills), подъём палуб мостов. Используется
  **и** при генерации (`Bake`), **и** в рантайме (`Patches`).
- **`Bake.java`** — pack-time fitter: запускается изолированным JVM на этапе
  упаковки карты и «вписывает» DEM-рельеф в данные Viewpoint.

## Состав

| Путь | Что |
|---|---|
| `java/knoxmap/terrain/{Bake,Bridge,Patches}.java` | исходник companion'а |
| `tools/build_viewpoint_terrain.py` | сборка JAR (только stdlib) |
| `data/KnoxMapViewpointTerrain.jar` | готовый артефакт |
| `mod.info` | шаблон манифеста мода |

## Сборка

Нужен JDK 17+ (`javac --release 17`) и `ZombieBuddy.jar` в classpath:

```
python tools/build_viewpoint_terrain.py <путь-к-ZombieBuddy.jar>
```

На выходе — `data/KnoxMapViewpointTerrain.jar`. Сторонних классов в JAR нет.

> Примечание: в `tools/build_viewpoint_terrain.py` константы `SOURCE`/`OUTPUT`
> поправлены под структуру этого репозитория (`java/knoxmap/terrain`, `data/`).
> В исходном KnoxMap они вели на `java/viewpoint-terrain/...` и
> `knoxbuild/data/...`. Логика сборки не изменена.

## Установка

В `Zomboid/mods/KnoxMapViewpointTerrain/`:

```
mod.info                                   ← шаблон из корня репозитория
42/mod.info
common/mod.info
42/media/java/client/KnoxMapViewpointTerrain.jar
```

`mod.info` пишется в три папки (корень / `42` / `common`), JAR — в
`42/media/java/client/`. Ровно это делает `install_companion()` генератора
KnoxMap (`knoxdata/viewpoint_dem.py`).

## Версии

- Project Zomboid: **42.22 – 42.23**
- ZombieBuddy: **≥ 2.3.0**
- `require`: `\ZombieBuddy`, `\Viewpoint`
- `loadModAfter`: `Viewpoint`, `ViewpointRollingHills`

Viewpoint Rolling Hills опционален — рендер даёт сам Viewpoint; companion лишь
переключает Rolling Hills в режим рельефа через рефлексию.

## Связь с KnoxMap

Генератор (`knoxdata/viewpoint_dem.py`) остаётся в репозитории KnoxMap: он
fetch-ит Copernicus DEM, гонит `Bake` при упаковке карты и ставит этот мод
через `install_companion()`. Этот репозиторий — только рантайм-часть (JAR +
исходник + сборка).