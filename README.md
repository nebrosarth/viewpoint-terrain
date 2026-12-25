# ViewpointTerrain

Runtime-компаньон для Project Zomboid: даёт сгенерированным картам реальный
рельеф через мод **Viewpoint**. Отдельный Java-мод (JAR), который патчит
Viewpoint через **ZombieBuddy** и рендерит настоящий DEM-рельеф под картами.

Репозиторий — только рантайм-часть. Генератор карт и pack-time-фиттер
(`viewpoint.terrain.Bake`) живут в отдельном репозитории и в этот мод не
входят.

## Что делает

- **`Patches.java`** — ZombieBuddy-патчи, выполняемые в игре: включает у
  Viewpoint режим рельефа, подменяет его Heights/Relief, рисует палубы мостов
  прямо в рельефе.
- **`Bridge.java`** — общее ядро companion'а: кэш и digest рельефа, выбор
  нативных холлов (Viewpoint Rolling Hills), подъём палуб мостов.

## Состав

| Путь | Что |
|---|---|
| `java/viewpoint/terrain/{Bridge,Patches}.java` | исходник companion'а |
| `tools/build_viewpoint_terrain.py` | сборка JAR (только stdlib) |
| `data/ViewpointTerrain.jar` | готовый артефакт |
| `mod.info` | шаблон манифеста мода |

## Сборка

Нужен JDK 17+ (`javac --release 17`) и `ZombieBuddy.jar` в classpath:

```
python tools/build_viewpoint_terrain.py <путь-к-ZombieBuddy.jar>
```

На выходе — `data/ViewpointTerrain.jar`. Сторонних классов в JAR нет.

## Установка

В `Zomboid/mods/ViewpointTerrain/`:

```
mod.info                                   ← шаблон из корня репозитория
42/mod.info
common/mod.info
42/media/java/client/ViewpointTerrain.jar
```

`mod.info` пишется в три папки (корень / `42` / `common`), JAR — в
`42/media/java/client/`. Ровно это делает установщик на стороне генератора
карт.

## Версии

- Project Zomboid: **42.22 – 42.23**
- ZombieBuddy: **≥ 2.3.0**
- `require`: `\ZombieBuddy`, `\Viewpoint`
- `loadModAfter`: `Viewpoint`, `ViewpointRollingHills`

Viewpoint Rolling Hills опционален — рендер даёт сам Viewpoint; companion лишь
переключает Rolling Hills в режим рельефа через рефлексию.