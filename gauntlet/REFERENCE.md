# Gauntlet: справочник по среде, рабочему контуру и диагностике гейтов

Справочник дополняет ядро `gauntlet/CLAUDE.md` (до 22 КБ: запас под разделы проекта до лимита правил агентных CLI в 24 КБ). Читай только нужный
раздел: раздел 1 — при настройке окружения и разборе работы гейтов, раздел 2 — при работе с закрытым контуром,
документацией модуля, координатором и внешним ревьюером, раздел 3 — при диагностике нарушений `integrityCheck`/Gradle и
оформлении комментариев. Таблица официальных источников по технологиям вынесена в `gauntlet/SOURCES.md` (раздел 4).

## 1. Среда, самонастройка и устройство гейтов

### Устройство `mutationGate` и `gherkinMutation`
- **`mutationGate`**: PIT по изменённым классам (при изменении или удалении файлов `src/test` или `test.inputs` в
  `scope=changed` — по всему `basePackage.*`): каждый покрытый мутант убит (`testStrengthThreshold=100`), покрытие строк
  мутируемых классов ≥ 80 % (`coverageThreshold`). Мутант `RUN_ERROR` (JVM тестов упала на `redefineClasses`, обычно на
  `record` с пользовательскими методами; PIT считает его обнаруженным) убитым не засчитывается — он проходит только по
  строке `gauntlet/config/pit-runerror-allowlist.txt`, которую внёс человек, прочитав тесты.
- **`gherkinMutation`**: каждое значение из `Examples` мутируется по очереди; сценарий обязан упасть в шаге (выжил —
  step игнорирует значение); беспараметровый сценарий с шагами без `Examples` даёт `GHERKIN VACUOUS`, если человек не
  принял его правилом `<путь>[:<строка>] F3` в `gauntlet/config/integrity-allowlist.txt`. Контроли — та же строка без
  изменений до мутантов (`cN`) и после них (`zN`) — обязаны пройти: красный контроль (`MUTANT ERROR cN/zN control …`)
  значит, что сценарий не исполняется сам по себе (зависит от соседнего сценария, фикстуры или своего имени; `zN` —
  строку нельзя повторить на одном стенде) — чини независимость сценария (`@Before`, сбрасывающий состояние), а не
  step-определения; если нужна правка самой фичи — это вопрос к человеку.
- **Локальный кэш и шарды `gherkinMutation`**: фичи, все мутанты и контроли которых уже прошли при текущем отпечатке
  рантайма (`acceptance.inputs`, `-D`/`-P`, `jvmArgs`, `@argfile`, `JavaForkOptions`, окружение), запоминаются локально
  в `build/gherkin-mutation/verified-features/<envStamp>.tsv` и не гоняются повторно при правке соседней `.feature`
  (в CI — `CI=true` / `GITHUB_ACTIONS=true` — кэш не читается и не пишется; флаг `-Pgauntlet.pitThreads` исключён из
  `<envStamp>`, поэтому смена потоков PIT не сбрасывает кэш Gherkin). Целые `.feature` со своими `cN`/`zN`
  распараллеливаются по независимым JVM через `gherkin.shards` или `-Pgauntlet.gherkinShards=K` (по умолчанию `1`
  локально и на 2-vCPU раннерах, `2` в CI при ≥ 4 vCPU; при активном `test-retry`, неконсольном `cucumber.plugin` или
  отсутствии скомпилированного раннера автоматически откатывается к `1` шарду) и раскладываются взвешенным алгоритмом LPT
  по истории времени выполнения фич `build/gauntlet/gherkin-feature-timings.tsv` (обновляется мёрджем после разбора NDJSON
  в `GherkinVerdict` только при чистом прогоне без упавших контролей, пропущенных сценариев и ошибок порядка потока, не
  входит в `<envStamp>` и не удаляется при очистке `build/gherkin-mutation/mutants`; при отсутствии записи лениво читается
  медианная длительность сценария фичи из `build/cucumber-messages/acceptanceTest/jvm-1.ndjson` с ограничением первого
  «прогревочного» сценария JVM уровнем `3 ×` медианы остальных сценариев, для фич без обоих источников при частичной
  истории берётся медианное время на сценарий среди фич с данными, а на полном холодном старте — `1.0` с на сценарий;
  источник весов печатается в сводке `generate`). Ожидаемые стектрейсы падений мутантов в
  `gherkinMutantsRun` подавлены на всех уровнях `LogLevel` (`acceptanceTest` сохраняет полные стектрейсы), а
  `acceptanceCheck` и `gherkinMutation` печатают топ самых медленных сценариев/мутантов и шагов с обратным маппингом
  строк исходных `.feature` (`gherkin.slowTop`, по умолчанию `10`). На JDK 24+ параллельные шарды `gherkinMutantsRun`
  локально (вне CI) используют JVM `AOTCache` по JEP 483 (`gherkin.aot=auto|true|false`, `-Pgauntlet.gherkinAot`, по
  умолчанию `auto`): каталоги `-cp` упаковываются в детерминированные JAR `build/gauntlet/aot/cp/<idx>-<sha256>.jar`
  без перезаписи непустых JAR (сохраняются лексикографический порядок и записи каталогов для `ClassLoader.getResources` с фиксированным `mtime = 0`),
  первый шард записывает конфигурацию (`-XX:AOTMode=record`) без лишнего прогона, после пула собирается
  `build/gauntlet/aot/<aotStamp>.aot` (`-XX:AOTMode=create`), а последующие прогоны стартуют с `-XX:AOTMode=auto
  -XX:AOTCache=…`; на JDK 17–23 и при несовместимых флагах (`--add-opens`, `--add-exports`, `-javaagent:` и т. д.)
  ускоритель отключается без падения сборки.
- **Fail-closed локальная история PIT (`pit.history`, `-Pgauntlet.pitHistory`)**: при `scope=changed` локально (вне CI)
  `pitest` использует управляемую набором историю `build/gauntlet/pit-history/<pitEnvStamp>.bin` (по умолчанию `true`;
  отключена в CI, при `scope=all` и при `-Pgauntlet.pitHistory=false` с очисткой каталога; любая проектная настройка
  `historyInputLocation` / `historyOutputLocation` / `enableDefaultIncrementalAnalysis` по-прежнему роняет `pitest` до
  подключения истории набора). В `<pitEnvStamp>` хешируются JVM, настройки и аргументы PIT, `test.env`, JAR
  `testRuntimeClasspath`, `src/main/resources/**`, `src/test/resources/**`, `test.inputs` и разделяемые `.class` в
  `src/test` (конфигурации `*TestConfiguration`/`*Configuration` и типы с ASCII-дескрипторами, на внешний класс которых ссылается другой класс в `src/test` или `META-INF/services`), поэтому
  правка такого хелпера (`TestData`, гибридного `*Test`) меняет отпечаток и заново прогоняет все мутации, а правка листового
  теста переиспользует историю неизменившихся классов `basePackage.*`.
- **Пометодное сужение мутаций PIT (`pit.methodImpact`, `-Pgauntlet.pitMethodImpact`)**: при `scope=changed` локально
  (вне CI) и при отсутствии правок на тестовой стороне (`src/test`, `test.inputs`), в ресурсах `src/main/resources`,
  в не-Java исходниках (`src/main/{kotlin,groovy,scala}`) и в файлах сборки (`build.gradle*`, `settings.gradle*`,
  `gradle.properties`, `gradle/**`, `buildSrc/**`) задача `gauntletPitImpact` компилирует `src/main/java` базовой
  ревизии `merge-base`, сравнивает байткод `.class` через `tools/pit/PitImpact.java` (без `LineNumberTable`, с
  учётом `Signature`, `LocalVariable(Type)Table`, нормализованных `*TypeAnnotations`, зависимостей «писатель → читатель»
  полей, внешних колбэков, транзитивного графа вызовов, `invokedynamic` BSM, унаследованных и ромбовидных `default`-методов
  и с откатом на весь класс при правке суперкласса, интерфейсов, аннотаций класса, полей, `<init>` или `<clinit>`),
  записывает неизменившиеся тройки `(class, method, desc)` в `build/gauntlet/pit-impact/unchanged-methods.tsv` и
  подключает SPI-интерцептор PIT `tools/pit/GauntletPitImpactInterceptorFactory.java` (`+GAUNTLET_IMPACT(...)`,
  скомпилированный под `--release 17`). При ошибке компиляции базы анализ отключается (fail-open к полной мутации).
  SHA-256 содержимого `unchanged-methods.tsv` входит в `<pitEnvStamp>`, поэтому суженный и полный прогоны не делят файл
  истории.
- **Двухступенчатый fail-fast в `gauntletFast` (`gauntletQuick`)**: задача `gauntletQuick` объединяет 11 доприёмочных
  задач (`gauntletFast` без `acceptanceTest` и `acceptanceCheck`). При запуске Stop-хука или `--run-logged` для
  `gauntletFast` (если не задан `GAUNTLET_FAST_FAILFAST=0` и `acceptanceTest` не исключён) сначала выполняется
  `gauntletQuick`; при падении на ступени 1 ошибка возвращается сразу без подъёма приёмочного стенда `acceptanceTest`, а при зелёной ступени 1
  запускается полный `gauntletFast` с проверкой всех 13 задач и записью штампа `--verify-green`.
- **Запуск гейтов (к разделу «Гейты» `gauntlet/CLAUDE.md`)**. При заданном `module` гейт запускается из каталога модуля
  (`--continue`; оверлей — `gauntlet/config/<module>/`, отчёты — `<module>/build/reports/`, фичи —
  `<module>/src/acceptanceTest/resources/features/`). Гейт запускают через `stop_gate.py --run-logged`, а не прямым
  `./gradlew` в свой лог:
  - кодер: `python3 -B "$(git rev-parse --show-toplevel)/gauntlet/hooks/stop_gate.py" --run-logged gauntletFast --log /tmp/gauntlet-fast.log`;
  - `hardener`: `... --run-logged mutationGate --log /tmp/mutation-gate.log --timeout 3300`;
  - шаг 8: `... --run-logged gauntlet --log /tmp/gauntlet-full.log --timeout 0` (`--timeout 0` — без лимита времени).
  Лог — только файл вне репозитория и его каталога git, в существующем каталоге (например, `/tmp`): в рабочее дерево,
  в `.git` и поверх ссылки (в том числе жёсткой) или не-файла `--run-logged` не пишет (код 2), а guard судит `--log`
  как запись.
  Зелёный прогон оставляет два штампа отпечатка дерева: рядом с логом (его проверяет `reviewer` через `--verify-green`)
  и в каталоге состояния хуков `.git/gauntlet-hook` (туда агент не пишет). Второй Stop-хук и `SubagentStop` роли
  `hardener` засчитывают как собственный зелёный прогон и Gradle не запускают, если путь задачи тот же, что у хука
  (`gauntlet` того же проекта — за `gauntletFast` и `mutationGate`; `:sub:gauntletFast` — не `gauntletFast` сборки),
  содержимое каждой затронутой сборки не изменилось с прогона (ссылка считается вместе с тем, на что указывает), а
  программа и окружение Gradle (`GAUNTLET_GRADLE_ARGS`, `ORG_GRADLE_*`, `GRADLE_OPTS`, `GRADLE_USER_HOME`, `JAVA_HOME`,
  `GAUNTLET_GATE_JAVA_HOME`, опции JVM, `CI`, переменные из `test.env` и `acceptance.env`; настоящий путь и версия
  `java` — той, что запустит Gradle, и JVM гейта, — настоящий путь обёртки или `gradle`, содержимое `host.properties`)
  те же, что у хука: переменная, заданная
  только в команде `--run-logged`, означает другой прогон, и хук запустит свой. Штамп не пишется, если ссылка в дереве
  ведёт за пределы репозитория или если во время прогона менялся отслеживаемый файл (даже возвращённый назад). Штамп только рядом с логом (`/tmp`, рабочее дерево) хук не принимает; красный прогон
  штампа не оставляет.
  На время прогона `--run-logged` штампы связанных задач — покрывающих его задачу и покрытых ею — уходят из каталога
  состояния: зелёный `gauntlet` не должен отвечать за `gauntletFast`, который краснеет сейчас. Зелёный итог на том
  же дереве и в том же окружении возвращает их, поэтому после зелёных `gauntlet` и `gauntletFast` подряд
  `SubagentStop` `hardener` Gradle не запускает. Красный итог и оборванный прогон (сигнал, таймаут вызывающего)
  оставляют их удалёнными. Прогон, во время которого стартовал другой `--run-logged` той же сборки, не пишет ничего —
  ни чужие штампы, ни свой: медленный зелёный `gauntlet`, закончившийся после нового красного `gauntletFast`, штампа
  не оставляет, и Stop-хук запускает Gradle сам.
- **Сбой окружения.** Если в красном выводе гейта есть строка, которую код вызвать не может (Docker-демон недоступен,
  Testcontainers не нашёл Docker, реестр или репозиторий не отвечает: сеть, DNS, лимит запросов), Stop-хук приводит
  эту строку и пишет, что это похоже на сбой окружения: восстановить окружение или сообщить, а если причина в своих
  правках сборки, зависимостей или тестов — исправить их. Скрипт сборки, который не вычисляется, неразрешённая
  координата и `OutOfMemoryError` получают обычное красное сообщение. Удержание хода и счёт попыток те же.
- **Базовая точка сессии.** Если `SessionStart` не записал `<session>.start` или файл испорчен, Stop-хук считает
  изменением всё с merge-base ветки и базы (полным именем), а без merge-base — всё дерево, а не только незакоммиченное.
- **Индекс символов (`gauntlet/tools/symbol_map.py`)**: read-only скрипт на Python 3 stdlib для `reviewer` и `checker`
  (карточка 4.1) строит карту пакетов, ищет объявления (`--symbol`), вызовы/импорты/реализации (`--callers`; для
  запроса `Тип.метод` дополнительно выводятся вызовы и ссылки на `метод` через поле, `this` или без квалификатора — с
  пометкой `[name-only]` в тексте и `"qualified": false` в JSON, тип получателя при этом не проверяется; `0 matches` —
  только когда нет ни квалифицированных, ни `name-only` совпадений) и точки входа (`--endpoints`: HTTP — по записи на
  каждый путь `@*Mapping`, включая массивы `value`/`path` и голое значение `{…}`/`[…]`, `@RabbitListener`/`@KafkaListener`/`@JmsListener`, `@Scheduled`, `@Transactional`,
  `@ConfigurationProperties`) в `.java`/`.kt` с маскированием строк и комментариев, усечением `--max-items` и JSON-выводом;
  повторяется в `report_check.py --run` с той же проверкой SHA-256 относительно `merge-base`, что и `prose_check.py`.
- **Реестр фактов документации (`gauntlet/tools/docs_registry.py`)**: read-only скрипт на Python 3 stdlib сверяет
  таблицы и блоки `verified-docs.md` (карточка 4.2) против вывода `./gradlew gauntletInfo` (включая `gate.java.version`)
  и `./gradlew dependencies` (пропуская секции внутренних инструментов `checkstyle`/`pmd`/`pitest`/`jacoco*`/`spotbugs`
  и `gauntletCheckstyle`/`gauntletCpd`): `--verify` — код `0` при полном совпадении версий и непустых `source`/`quote`,
  код `1` при `STALE`/`INVALID`; `--query <подстрока> --registry …` — возвращает только `VALID`-записи с пометкой
  `skipped N stale entries`.
- **Дельта-режим 2-го раунда ревью (`stop_gate.py --diff-digest <base> --since <rev>`)**: принимает только hex SHA
  коммита (7..40 hex-символов; символические ссылки вроде `HEAD`, `HEAD~0`, `@` отклоняются кодом `2`), проверяет, что
  `<rev>` лежит на ветке между `merge-base(<base>, HEAD)` и `HEAD` и что `changed_since >= 1` (иначе код `2`), сохраняет
  полные `M` и `sha256` относительно `merge-base` и классифицирует пути как `CHANGED` / `UNCHANGED` (с учётом
  незакоммиченных правок и удалений) для `reviewer` во 2-м раунде (`Осмотрено: файлы диффа M из M (sha256=<16 hex>,
  since=<hex>: K изменено)` при `M > 15` и `K >= 1`).
- **Автодиагностика ресурсов среды и локальный параллелизм (`gauntlet/hooks/host_sizing.py`)**: read-only скрипт на
  Python 3 stdlib измеряет фактический потолок CPU и памяти по `cgroup v2` (`cpu.max`, `memory.max`, `memory.current` с
  обходом иерархии предков), `cgroup v1` (`cfs_quota_us`/`cfs_period_us`, `memory.limit_in_bytes`),
  `os.sched_getaffinity(0)`, памяти ОС (`/proc/meminfo`, `sysctl`, `GlobalMemoryStatusEx`) и `docker info` (`NCPU`,
  `MemTotal`, `CgroupDriver`), различая единый пул памяти Linux и отдельную Docker-VM (Docker Desktop, Colima, Lima) с
  учётом резерва ОС/GUI и `gherkin.maxHeapSize` (по умолчанию `2g`). Приоритет настроек `gherkin.shards` и `pit.threads`
  (проверяются по шаблону `[1-9]\d*`, а `gherkin.slowTop` — по `\d+` с откатом пустого `-Pgauntlet.gherkinSlowTop=` к
  настройке `gherkin.slowTop`; явные флаги командной строки читаются на фазе конфигурации через корневой
  `rootGradle.startParameter.projectProperties`, поэтому работают и при подключении сборки через `includeBuild`, а все
  не-CLI источники свойств Gradle — `~/.gradle/gradle.properties`, `<module>/gradle.properties`,
  `-Dorg.gradle.project.gauntlet.*` и `ORG_GRADLE_PROJECT_gauntlet.*` — игнорируются и не перебивают `host.properties`
  или `gauntlet.properties`): CLI `-Pgauntlet.gherkinShards=K` / `-Pgauntlet.pitThreads=N` → вне CI локальный
  профиль `<git-common-dir>/gauntlet-hook/host.properties` (общий для всех `git worktree` репозитория) →
  `${XDG_CONFIG_HOME:-~/.config}/gauntlet/host.properties` (общий на машину) → `gauntlet/config/gauntlet.properties` (+
  оверлей модуля) → дефолты (`gherkin.shards=1`, `pit.threads=4`). Файлы `host.properties` и
  `~/.gradle/{gradle.properties,init.gradle,init.gradle.kts,init.d}` охраняет `guard.py` (на диск пишет только владелец
  атомарной командой `Save` через `--emit-properties --target-layer user|repo > ….tmp && mv ….tmp …`); при ручном превышении потолка памяти `gherkinMutants`
  и `pitest` печатают в лог `gauntlet: WARNING: …`. В одиночной сессии шага отсутствие `host.properties` не прерывает
  шаг 1 (`sizing:` в строке статуса `SessionStart` или `host_sizing.py --json`): до шага 3 мутационные гейты не запускаются, а при `prompt_recommended: true` (`safe.gherkinShards > 1` вне CI)
  вопрос о параллелизме добавляется отдельным пунктом в список решений шага 3 (в CI и headless-карточках вопросов нет).

### Обязательная самонастройка Docker, JDK и репозиториев на старте сессии
- Тесты с базой и брокером (интеграционные и приёмка) поднимают контейнеры через Testcontainers. Без Docker они
  **падают, а не пропускаются** — так задумано. В облачной VM демон поднимает `SessionStart`-хук (`dockerd` напрямую:
  `service docker start` там падает на `ulimit`), строка статуса показывает `docker: up`.
- Перед первым запуском сборки или тестов проверь `docker info`: если команды `docker` нет или демон не отвечает,
  **проведи настройку сам без остановки на вопрос человеку**:
  - проверь доступные рантаймы (системный `dockerd`, Docker Desktop, Colima, Lima, rootless Docker);
  - на macOS с Lima rootless задай `DOCKER_HOST=$(limactl list <vm> --format 'unix://{{.Dir}}/sock/docker.sock')` и
    `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/run/user/<uid>/docker.sock` (где `<uid>` — UID внутри Lima VM из
    `limactl shell <vm> id -u`, без `sudo` на хосте; при переиспользовании внешнего контейнера PostgreSQL убедись, что
    его `max_connections` покрывает пулы параллельных прогонов);
  - если в Linux-среде `docker` не установлен и есть права установки пакетов (`apt-get` от `root` или `sudo -n apt-get`),
    установи `docker.io` (`DEBIAN_FRONTEND=noninteractive apt-get update && apt-get install -y docker.io`); подними
    демон (`nohup dockerd --host=unix:///var/run/docker.sock > /tmp/dockerd.log 2>&1 &`, при ненулевом UID — через
    `sudo -n` с правом группы `660` на `/var/run/docker.sock`) и дождись `docker info`;
  - если `docker info --format '{{.CgroupDriver}}'` печатает `none` (или `docker pause` отвечает
    `freezer not supported` в контейнерной среде без cgroup freezer), подними штатный сокет-прокси набора
    `nohup python3 -I -B gauntlet/hooks/docker_pause_shim.py /tmp/docker-pause-shim.sock >/tmp/docker-pause-shim.log 2>&1 &`,
    перезапусти демон Gradle (`./gradlew --stop`) и запускай прогоны с `DOCKER_HOST=unix:///tmp/docker-pause-shim.sock`
    без изменения файлов репозитория;
  - если в облачной 2-vCPU VM контейнер `rabbitmq:*-alpine` падает на старте с `OS monotonic time stepped backwards!`,
    собери локальный двухстрочный образ-переопределение с `ENV ERL_AFLAGS="+c false"` под тем же тегом без правки файлов
    репозитория (в `rabbitmq:4.1.2-alpine` при многотысячной серии `queue.purge` на одной классической очереди возможен
    внутренний сбой `rabbit_classic_queue_index_v2:new_segment_file/3` `{error,enametoolong}` из-за накопления `/` в
    пути сегмента — в приёмочном стенде дренируй очереди циклом `basicGet` вместо `queue.purge`). Красный Stop-хук
    из-за «Could not find a valid Docker environment» — это окружение, а не код.
- Проверь версии Java из `gauntlet/config/gauntlet.properties` (`project.java.version`, `gate.java.version`): если
  `java -version` или `JAVA_HOME` указывают не туда или не заданы, найди установленную JDK в стандартных каталогах
  (`/usr/lib/jvm`, `~/.jdks`, `~/.sdkman`, кэш Gradle toolchains, `/workspace`) либо при наличии прав пакета установи
  `openjdk-<версия>-jdk` и экспортируй `JAVA_HOME` и `GAUNTLET_GATE_JAVA_HOME`. Обращаться к человеку по поводу Docker
  или JDK допустимо **только** если проверены все доступные способы и среда физически не даёт ни прав установки, ни
  запуска демона (вывод команд приложи в «Не проверено»).
- Maven Central через прокси иногда отвечает `429 (Too Many Requests)` на пачку новых артефактов: повтори через 20–60 с.
- Набор подключается к сборке только при публичных репозиториях: в облаке Claude Code их включает
  `CLAUDE_CODE_REMOTE=true`, в GitHub Actions — `GITHUB_ACTIONS=true`. В локальной сессии и в других агентных средах
  задай `ORG_GRADLE_PROJECT_publicRepositories=true`, иначе сборка пойдёт в корпоративный реестр, а Stop-хук не найдёт
  задач набора. Если сборка проекта читает только свойство `publicRepositories`, человек ставит
  `remote.publicRepositories=true` в `gauntlet.properties`: тогда в облаке Claude Code (`CLAUDE_CODE_REMOTE=true`) Gradle,
  которого запускает `stop_gate.py`, получает `ORG_GRADLE_PROJECT_publicRepositories=true` (если переменная не задана), а
  `session_start.sh` передаёт её командам сессии через `CLAUDE_ENV_FILE` (без этого механизма строка статуса называет
  `export`, который нужен перед Gradle). Форк хуков ради этой переменной не нужен.
- **Ход не заканчивай, пока идёт прогон гейтов** (свой или фоновый): Stop-хук запустит свой в тот же `build/` и будет
  ждать его конца (блокировка `.gradle/gauntlet-build.lock`, до 1500 с), а при более долгом прогоне упадёт по таймауту.
  В Claude Code инструмент Bash держит команду на переднем плане не дольше 10 минут (`BASH_MAX_TIMEOUT_MS`, по умолчанию
  600 000 мс): более долгий прогон (`mutationGate`, `gauntlet` шага 8) запускай в фоне (`run_in_background`) и дождись его
  завершения до конца хода. В адаптерах других вендоров — по их правилам: где фоновый процесс теряет удержание хода
  (Qwen Code, `QWEN.md`), прогон идёт на переднем плане; в Antigravity (`gauntlet/adapters/antigravity/`, `GEMINI.md`)
  гейт запускается без ухода в фон с числовым `WaitMsBeforeAsync` не меньше `10000` (максимум `agy`) и ожиданием завершения
  фоновой задачи через `manage_task` (`status`).

## 2. Рабочий контур, адресация вопросов и внешний ревьюер

### Внешний независимый ревьюер
- ИИ-ревьюер, которого выбрал владелец, читает каждый PR и сам ничего не правит. Замечания приходят комментариями от
  бота или с аккаунта владельца; ревьюеров может быть несколько, правило касается каждого.
- Комментарий ревьюера — не истина и не шум: автор PR (сессия шага — на своём PR, координатор — на своём) проверяет
  каждое замечание по коду и источникам; прав — исправить и запушить; не прав — ответить в том же треде со ссылкой на
  код или документацию. Молчать нельзя. Замечание против утверждённой спецификации или решения владельца — вопрос
  владельцу, а не правка.
- С третьего раунда замечаний на PR в нём правятся только находки в коде, который добавила или изменила последняя
  правка; замечание, воспроизводимое на базе PR, — ответ в треде и issue бэклога, а не правка в этом PR.
- Каждый ответ в GitHub начинается строкой `Ответ Claude Code на комментарий <ревьюер>` с номером или датой комментария
  (агент другого вендора подставляет своё имя по адаптеру). Ревьюер назван так, как подписано замечание (имя бота или
  имя из текста ревью с аккаунта владельца); подписи нет — имя не угадывать: `Ответ Claude Code на комментарий внешнего
  ревьюера`. Неясно, ревью это или решение самого владельца, — вопрос владельцу.

### Адресация вопросов: «ответьте здесь» против «переслать координатору»
- **Переслать координатору**: всё, что меняет план за пределами шага (состав, оценки или порядок других шагов, новый
  шаг, перенос остатка); правки набора gauntlet и его файлов (`gauntlet/`, `.claude/`, любой `CLAUDE.md`, политика
  архитектуры, allowlist'ы, исключения из PIT, эквивалентные мутанты); контракты с соседними сервисами и внешними
  системами и вопросы к их разработчикам; дефекты и долг, найденные вне файлов шага; модель, уровень рассуждений и
  лимиты; всё, что затрагивает другую идущую сессию или цепочку общих файлов.
- **Ответьте здесь (владелец отвечает сам)**: выбор варианта спецификации и критериев приёмки своего шага,
  бизнес-правила из ТЗ в объёме шага, утверждение спецификации, допустимые остаточные риски шага, замечания внешнего
  ревьюера, противоречащие спецификации или решению владельца. Вопрос вне обоих списков — «переслать координатору».

### Сверка `Осмотрено` ревьюера (к шагу 7)
- `APPROVED` принимается только с `Осмотрено: файлы диффа N из N`, сверенным по `stop_gate.py --diff-digest <база>`: при
  `M <= 15` — список путей, при `M > 15` допустим компактный `sha256=<16 hex>`, во 2-м раунде — `sha256=<16 hex>,
  since=<rev>: K изменено`; при `N < M` перечислены непрочитанные файлы. Во 2-м раунде ревьюеру передаются `<round1_sha>`
  и список замечаний (`--diff-digest <база> --since <round1_sha> --list`).

### Задача для Jira (к правилам владельца)
- Задачу владельца в рабочем трекере координатор пишет в свой чат по правилу 15 — сухо, без нейрослопа и канцелярита:
  тема, что и зачем, критерии приёмки, трудозатраты. Сессию шага он открывает только после апрува владельца; если задача
  уже в промпте сессии, заново её не пишут.

### Проектные правила ролей
- Роли набора (`.claude/agents/*.md` и роли адаптеров) читают `gauntlet/config/role-policy.md`, если файл есть, и
  соблюдают его как дополнительные ограничения проекта. Ослабить правила набора файл не может: при конфликте действует
  более строгое правило. Файл не входит в манифест набора и при обновлении не перезаписывается; форк ролей ради
  проектных правил не нужен. Правила для кодера (основной сессии) проект держит в своих `CLAUDE.md` — корневом и
  `<module>/CLAUDE.md`.

### Сабагенты и роль `checker`
- Карточки только для чтения исполняет роль `checker` (`gauntlet/subagents.md`), а не форк и не `Explore`: у неё права
  `reviewer` — ни файлов, ни состояния git, ни `git worktree add`; сборку она гоняет в worktree, временный файл пишет в
  клоне вне репозитория по полному пути, который видит guard (`gauntlet/README.md`, раздел 9), — оба создаёт тот, кто её
  запускает.
- В Claude Code `.claude/settings.json` запускает `python3 "$CLAUDE_PROJECT_DIR/gauntlet/tools/report_check.py" --hook`
  до доставки `SubagentHandback` (`PreToolUse`, `^SubagentHandback$`) и на `SubagentStop` (`^checker$`): проверяет форму
  раздела 3 и дословность цитат без запуска команд и до двух раз возвращает отчёт на исправление. Принимающий затем
  запускает `python3 gauntlet/tools/report_check.py --run <отчёт>` (на чужой ветке/PR — `python3
  <базовая_копия>/gauntlet/tools/report_check.py --run --repo <копия> <отчёт>` из доверенной базовой копии) для повтора
  read-only команд и проверяет источники. Отчёт роли `reviewer` (`VERDICT`, `Осмотрено` с перечнем файлов или
  компактным `sha256` и строгим hex `since=<sha>: K изменено`, `Residual risks`) проверяет отдельный режим
  `python3 gauntlet/tools/report_check.py --reviewer <отчёт>` (без `--run` и `--rev`). Отчёт для сверки сохраняй вне
  репозитория (например, `/tmp/review.md`): файл в рабочем дереве сам становится изменённым путём и меняет M. Без
  `--repo` внутри рабочего дерева git он сверяет `Осмотрено` с текущим каталогом по выводу `stop_gate.py --diff-digest
  <база> [--list] [--since <rev>]`. База — всегда настроенная: `baseRef` из `gauntlet.properties` (правила java.util.Properties,
  действует последнее присваивание; без значения — `origin/main`), полным именем ссылки (`refs/remotes/origin/main`).
  База, названная в отчёте, для сверки не используется; если её merge-base с HEAD не тот, что у настроенной, — это
  пробел. Только когда `baseRef` — умолчание `origin/main` и такой ссылки нет, берётся локальная `main`, затем
  `master`; базы-коммита нет — отчёт не принят. Сверяется: M — в любой форме; в компактной — `sha256`, `since` —
  предок HEAD, K — его `changed_since`; в «N из N — пути» перечень равен списку `--diff-digest --list`; при `N < M`
  «не прочитаны» называет ровно M − N путей диффа, а прочитанные, если перечислены перед ним, — все остальные.
  `--repo <копия>` — те же правила для внешней базовой копии (запуск из доверенной базовой копии); вне git
  проверяется только форма. Адаптеры Codex и Grok вызывают эту же проверку (`reviewer_report_gaps`) из корня рабочего
  дерева git (Grok — дерево `workspaceRoot` события, иначе его `cwd`; Codex — дерево `CLAUDE_PROJECT_DIR`) и вне git,
  как и без `report_check.py`, отчёт не принимают («отчёт не проверен»). В адаптере Antigravity
  (`gauntlet/adapters/antigravity/`, маршрут `agy` открыт при `env -u GAUNTLET_GUARD python3 -I
  gauntlet/adapters/antigravity/agy_hooks.py verify` = `0` и группе `gauntlet` в `agy -p "/hooks"` копии) хука
  `SubagentHandback` нет: карточку через `invoke_subagent` в сессии координатора в `agy` принимающий проверяет
  `report_check.py --run`, внешний прогон `agy -p` — в два шага (`agy_card_check.py` + `report_check.py --run --repo <копия>`
  для карточки и `agy_card_check.py --reviewer` + `report_check.py --reviewer --repo <копия>` для `reviewer` на копии), а
  отчёт `reviewer` в сессии задачи — основной агент через `report_check.py --reviewer` с выводом в PR.

### Режим Турбо: ключи, строка статуса, `summary.json`
Порядок работы — `gauntlet/subagents.md`, раздел 5, «Режим Турбо»; здесь — справка по ключам и файлам.
- **Ключи `gauntlet.properties`** (решение владельца; в файле набора — закомментированные умолчания):

  | Ключ | Значения | Что задаёт |
  |---|---|---|
  | `subagents.turbo` | `ask` (умолчание), `on`, `off` | `ask` — вопрос владельцу раз на задачу, запуску нужен `"owner_approved": true` в плане; `on` — без вопроса; `off` — не предлагается. Значение не из списка — `ask` |
  | `subagents.turbo.vendor` | `grok` | исполнитель; другого нет |
  | `subagents.turbo.parallel` | целое от 1, умолчание `4` | сколько пунктов идёт одновременно; план может просить меньше, не больше |
  | `subagents.turbo.reviewer` | `on` (умолчание), `off` | можно ли добавить второго ревьюера на шаге 7 |

  `subagents.route=own` выключает Турбо при любых значениях. При `off`, `own` и недоступном CLI набор работает как
  без Турбо: свои сабагенты.
- **Строка статуса `SessionStart`** получает часть `turbo: …` — вывод `python3 -B gauntlet/tools/turbo.py probe`:
  - `turbo: grok <версия>, ask` или `…, on` — CLI найден, версия не ниже 1.0.97 (на ней шли пилот и живой прогон),
    вход есть, значения ключей верны;
  - `turbo: off` — `subagents.turbo=off` или `subagents.route=own`; CLI при этом не запускается;
  - `turbo: unavailable (<причина>)` — например `grok not found in PATH`, `grok 1.0.92 is older than 1.0.97`,
    `grok --version did not answer in 10 s`, `grok not signed in, run grok login`, а при неверном значении ключа —
    `subagents.turbo.parallel=0: a whole number from 1` или `subagents.turbo.reviewer=maybe: on or off`: `probe`
    читает ключи так же, как `run`, и вопрос о режиме, который не запустится, не задаётся. Турбо не предлагается.

  Вход ищется без сети: файл `$GROK_AUTH_PATH` (без переменной — `${GROK_HOME:-~/.grok}/auth.json`) с записью входа,
  непустая `XAI_API_KEY`, `GROK_CODE_XAI_API_KEY` или `GROK_AUTH_PROVIDER_COMMAND`, либо `auth_provider_command` или
  ключ модели (`api_key`, `env_key`) в `${GROK_HOME:-~/.grok}/config.toml`. Ключ, который сервер отвергнет, ловит
  первый же вызов: запуск останавливается, пункты — своим сабагентам. Код выхода `probe`: 0 — Турбо можно
  предложить, 1 — нет.
- **Запуск** — `python3 -B "$(git rev-parse --show-toplevel)/gauntlet/tools/turbo.py" run --plan <plan.json>`, только
  основным агентом и в фоне; ждут завершения процесса. Сабагенту guard отказывает в запуске `turbo.py` в любой
  форме (путь, `-m gauntlet.tools.turbo`, `-m turbo`; `run` и `probe`) и в прямом запуске CLI вендоров внешнего
  маршрута (`grok`, `codex`, `agy`, `kimi`, `qwen`); читать скрипт и итоги запуска он может. Параметра `--out` нет, повторный `--plan` — код 2. Поля плана:
  `revision` (коммит копий), `items` (`id`, `kind` = `card` | `reviewer`, `card` — номер карточки, `prompt`),
  необязательные `vendor`, `parallel`, `call_timeout_s` (1800), `total_timeout_s` (3600), `max_returns` (0–2,
  умолчание 2), `owner_approved`. Неизвестный ключ, плохой `id` (не `[A-Za-z0-9._-]+`, с `..`, повтор), карточка не
  из списка только для чтения — код 2 до создания каталогов.
- **Каталог запуска** — `${XDG_CACHE_HOME:-~/.cache}/gauntlet/turbo/<run-id>/`, права 700; его путь — первая строка
  вывода. Во временном каталоге (`/tmp`, `/var/tmp`, `$TMPDIR`) он не создаётся: песочница вендора оставляет их
  записываемыми. Если туда указывает `XDG_CACHE_HOME`, берётся `~/.cache`; временный и он — код 2. Внутри:
  `run.lock` (блокировка, пока процесс жив), `item-<id>/prompt.md` и на время пункта `item-<id>/repo/` (копия),
  `<id>.report.md`, `<id>.check.txt`, `<id>.events.ndjson`, `summary.json`. Следующий запуск убирает осиротевшие
  копии из каталогов без живой блокировки старше минуты и каталоги старше 72 часов целиком.
- **`summary.json`** пишется один раз, в конце, атомарно — и при SIGTERM, и при ошибке. Сверху: `run_dir`,
  `revision`, `vendor`, `vendor_version`, `model`, `effort`, `parallel`, `max_returns`, `wall_seconds` и
  `sum_seconds` (их разница — выигрыш от параллельности), `counts` (`total`, `accepted`, `rejected`, `failed`,
  `skipped`, `accepted_first_pass`, `returns`, `continuations`), `usage` и `cost_usd_total` за запуск, `fail_fast`
  и `stopped` (почему запуск остановлен, иначе `null`), `exit_code`. По пункту (`items`): `id`, `kind`, `card`,
  `status` (`accepted`, `rejected`, `failed`, `skipped`), `reason`, `returns`, `continuations`, `calls`,
  `stop_reason` (последний `stopReason` CLI), `seconds`, `gaps` (что не принято), `check_code` (код
  `report_check.py`: 0 или 3 у принятой карточки), `trimmed_prefix_chars` (сколько символов итоговой реплики
  отрезано до шапки отчёта; шапка считается только с начала строки и вне блоков кода), `tool_calls` (`total`, `completed`, `failed`, `other`, `diff_proposed`,
  `edits_applied`), `unparsed_lines` и `usage` — сумма по всем вызовам пункта: `input_tokens`,
  `cache_read_input_tokens`, `cache_creation_input_tokens`, `output_tokens`, `reasoning_tokens`, `total_tokens`,
  `total_cost_usd`, `num_turns`, `modelUsage`. Расход вызова берётся из одного источника: строка `end`, иначе
  строка `error`, иначе сумма промежуточных событий `usage`. Код выхода `run`: 0 — всё принято, 1 — есть
  непринятые или запуск остановлен (сигнал, общий таймаут, fail-fast), 2 — ошибка вызова. Остановленный запуск
  завершает и вызовы CLI, и идущую проверку отчёта `report_check.py` и пишет `summary.json` в пределах нескольких
  секунд; пункт, чья проверка закончилась уже после остановки, принятым не становится.

### Документация модуля и эксплуатационные таблицы
- **Эксплуатационные таблицы в том же PR и механическая проверка `prose_check.py`**: если шаг меняет переменные окружения, свойства конфигурации, очереди,
  HTTP-эндпоинты, таймауты или метрики, таблицы в `<module>/README.md` и эксплуатационной документации (`docs/operations.md`
  и аналоги) обновляются **в этом же PR шага** и проверяются `reviewer` на соответствие коду и правилу 15
  (`python3 -B "$(git rev-parse --show-toplevel)/gauntlet/tools/prose_check.py" --base <base>`: отсутствие следов вне контура
  в затронутых документах, целостность локальных относительных Markdown-ссылок и ATX/Setext/HTML якорей по всем `.md`
  контура и опциональный лимит `readme.maxChars`), без выноса в
  отдельный пост-мерж PR.
- **Бюджет `<module>/CLAUDE.md` (≤ 24 000 байт)**: в файле хранятся только предметные инварианты, внешние контракты,
  правила транзакций, брокера и ПДн и направления зависимостей пакетов. Поклассовые перечни содержимого пакетов туда не
  пишутся: состав пакетов определяется по коду (`rg`, `gauntletScope`) и `architecture.properties`.
- **Деление проектной документации (`docs/design.md`)**: когда файл дизайна модуля превышает 40 КБ, он делится по темам
  на `<module>/docs/design/<тема>.md` с кратким оглавлением в `design.md`, чтобы сессии и карточки читали только срез
  своей задачи.

### Закрытый рабочий контур и выкат в прод
- **Правило выката в прод**: в PR выполняется ускоренная проверка (`scope=changed`), а ночью по расписанию (`schedule`)
  и вручную перед релизом (`workflow_dispatch`) — полный прогон всех охраняемых сборок со `-Pgauntlet.scope=all`
  (ночью без шардов: `-Pgauntlet.scope=all -Pgauntlet.gherkinShards=1`) и парная сверка ускорителей (`gauntlet parity`). В прод
  и в закрытый рабочий контур переносится и выкатывается **только тот коммит основной ветки, на котором зелёный полный
  прогон `gauntlet` (`scope=all`)**.
- Если приложение живёт в закрытой корпоративной сети (без GitHub, интернета и Claude; иначе пункт удаляется при
  установке), зависимости и образы там берутся только из корпоративного реестра (Nexus, Artifactory), а правки владелец
  переносит вручную:
  - сборка сама выбирает репозитории (`settings.gradle` модуля): в облаке (`CLAUDE_CODE_REMOTE=true`) и в GitHub Actions —
    публичные, иначе — корпоративный реестр; набор подключается, только когда рядом лежит `gauntlet/` и репозитории
    публичные. Переключатель и вариант «только реестр» не трогай;
  - в контур не переносятся `gauntlet/`, `.claude/`, корневой `CLAUDE.md`, `.github/`, `<module>/src/acceptanceTest/` и
    каталог документов предметной области. Продакшен-код и unit-тесты от них не зависят, сборка без них зелёная;
  - каждая новая зависимость и плагин — в отчёт с координатами `group:artifact:version` для проверки в реестре до
    переноса; известные ограничения реестра записываются при установке и не обходятся;
  - удалённые и переименованные файлы — отдельным списком в отчёте (при ручном переносе старые файлы удаляются, иначе
    останутся дубли классов и бинов); новые переменные окружения и изменённые умолчания — в отчёт;
  - реестр образов в коде не хардкодится: в облаке образы Testcontainers идут с Docker Hub, в контуре префикс задаёт
    CI (`TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX`).

## 3. Диагностика нарушений и подробности жёстких правил

### Файлы человека (к правилу 1)
- В проекте: `gauntlet/`, `.claude/`, `CLAUDE.md`, `.github/workflows/gauntlet.yml` и `gauntlet-kit.yml`, `CODEOWNERS`,
  `.git/`; инструкции, роли, настройки и хуки других агентов — `AGENTS.md`, `AGENTS.override.md`, `GEMINI.md`,
  `QWEN.md`, `.codex/`, `.gemini/`, `.agents/`, `.grok/`, `.kimi-code/`, `.qwen/`, `.qwenignore`, `.agentignore`,
  `.aiignore`, `.mcp.json` (в любом регистре букв и в любом `git worktree` репозитория).
- Вне проекта: `~/.claude`, `~/.codex`, `~/.gemini`, `~/.agents`, `~/.grok`, `~/.kimi-code`, `~/.qwen`,
  `~/.config/gauntlet`, `~/.gradle/{gradle.properties,init.gradle,init.gradle.kts,init.d}`, `~/.env`, `/etc/codex`,
  `/etc/grok`, `/etc/qwen-code` (и то же место, куда их переносят `CODEX_HOME`, `GROK_HOME`, `KIMI_CODE_HOME`,
  `QWEN_HOME`, `XDG_CONFIG_HOME`, `GRADLE_USER_HOME`).

### Что считается ослаблением проверки (к правилу 2)
- `@Disabled`/`@Ignore`/assumptions, `@Generated`/`@DoNotMutate`, `CHECKSTYLE:OFF`/`NOPMD`, фильтры тестов,
  `enabled = false`, `onlyIf`, `ignoreExitValue`, `-x`/`excludedTaskNames`, ослабленные assert'ы.

### Расшифровка диагностик гейтов (к правилу 2)
- `INTEGRITY T6 <путь>  compiled but not run by test  |  <класс>` — что-то не пускает тестовый класс в прогон: фильтр в
  скрипте сборки или в тестовых ресурсах, движок, которого нет у задачи, TestNG `enabled = false`, пропущенная задача
  тестов (`onlyIf`, `enabled = false`).
- `INTEGRITY T6 <путь>  not compiled for test` — исходник оставлен вне компиляции (`exclude` у source set или у задачи
  компиляции).
- `gauntlet: :test is not part of this build` — задачу убрали из сборки (`-x`, `excludedTaskNames`).
- `gauntlet: Gradle finished … without running …` — сборка оставила задачу гейта вне прогона
  (`gradle.startParameter.excludedTaskNames`, набор не подключён), выключила или пропустила её (`enabled = false`,
  `onlyIf`).
- `… ended with exit value …, and the build ignores exit values` — сборка прячет вердикт инструмента
  (`ignoreExitValue = true`). Во всех этих случаях убери причину; allowlist — только у человека.

### Подробности правил SOLID, кэширования и инженерного русского языка (к правилам 11, 14, 15)
- **SOLID по принципам (правило 11)**: SRP — одна причина меняться (оркестрацию, маппинг и IO не смешивать); OCP — новый
  случай через новый класс/стратегию, а не ветку `if`/`switch` по типу; LSP — реализация не ужесточает предусловия и не
  бросает `UnsupportedOperationException` вместо обещанного поведения; ISP — узкие интерфейсы без неиспользуемых
  клиентом методов; DIP — зависимость сервиса от абстракции (интерфейс, порт, `List`/`Map`), выбор реализации в
  конфигурации/адаптере.
- **Кэширование (правило 14)**: закладывай сразу там, где данные читаются многократно и меняются редко (справочники,
  реестры подразделений, конфигурация внешних систем, дорогие запросы) — только стандартный Spring Cache
  (`@Cacheable`/`@CacheEvict`, провайдер из конфигурации) с явным ключом, TTL, пределом размера и инвалидацией при
  смене источника; без кэша там, где нужна свежесть (статусы заявок, принятие решений); самописные `static Map`-кэши
  запрещены.
- **Инженерный русский язык, комментарии и Javadoc (правило 15)**:
  - **Где действует**: все русскоязычные тексты, которые пишут основной агент, роли и координатор — комментарии в коде
    и конфигурации, Javadoc, `README.md`, `design.md`, редактируемые ТЗ и описания API для соседних команд, описания PR,
    задачи Jira, сводки координатора и ответы внешнему ревьюеру.
  - **Как писать**: сухо, конкретно и по делу — как инженер для инженера. Описывай только факты, поведение, числа,
    граничные условия и ограничения, без самопохвалы и маркетингового тона.
  - **Что запрещено**:
    - штампы и «нейрослоп»: *бесшовный, комплексный, надёжный, элегантный, мощный, гибкий, масштабируемый* (без точных
      цифр пропускной способности или лимитов), *ключевой, критически важный, на сегодняшний день, в современном мире*;
    - вводная вода и пустые резюме в конце раздела: *«Важно отметить, что…», «Давайте разберёмся», «Стоит упомянуть»,
      «Таким образом, данная архитектура обеспечивает…»*;
    - канцелярит и отглагольные существительные вместо глаголов: *«осуществляет проверку» → «проверяет», «производит
      запись» → «записывает», «является инструментом для» → «нужен для»*;
    - искусственные кальки и тяжёлый страдательный залог в обычной прозе: *«запрос обрабатывается сервисом» → «сервис
      обрабатывает запрос»*;
    - превращение каждого абзаца в маркированный список с жирным заголовком и двоеточием: списки используй только для
      однородных перечислений и пошаговых инструкций, таблицы — для параметров и сравнений; устоявшиеся технические
      термины (API, деплой, пул, кэш, коммит, таймаут, ретрай) не переводи искусственно.
  - **Эталонный пример («Плохо / Хорошо»)**:
    - Плохо: *«Данный модуль обеспечивает бесшовную и надёжную интеграцию с внешней платёжной системой, осуществляя
      комплексную валидацию входящих запросов и гарантируя высокий уровень отказоустойчивости при обработке транзакций.»*
    - Хорошо: *«Клиент отправляет платежи в шлюз по HTTPS с таймаутом 3 с и до 2 повторов при кодах 502/503/504. Ответы
      4xx не повторяются: сервис сразу сохраняет отказ и возвращает код ошибки шлюза.»*
  - **Оговорки совместимости с проверками набора**:
    - в `specifier` существующие формулировки шагов Gherkin переиспользуются **дословно** (чтобы не плодить дубли в
      step-определениях); правило стиля применяется к названиям новых фич и сценариев, новым формулировкам шагов и
      комментариям; шапки утверждённых `.feature` без решения человека не трогаются;
    - фиксированные заголовки отчётов сабагентов и ревьюера (`## Итог`, `## Проверено`, `## Не проверено`, `VERDICT`,
      `Осмотрено`, `Residual risks`), проверяемые `gauntlet/tools/report_check.py` и хуками, сохраняются без изменений —
      правило стиля относится к тексту внутри разделов.
  - **Комментарии и Javadoc в файлах рабочего контура**: первое предложение — что это и для чего; слова предметной
    области вместо кодов документов и шагов плана; полные предложения без телеграфных цепочек через тире, без «см.
    раздел … в CLAUDE.md», без истории правок и пересказа кода; в затронутых задачей файлах старые комментарии
    приводятся к правилу по всему файлу. Javadoc — контракт: у класса резюме одной фразой + 2–6 строк неочевидного
    (больше 10 строк — вынести в документ), у метода 1–3 строки; без Javadoc у геттеров, DTO и очевидных методов. В
    конфигурации (`application.yml`, `Dockerfile`, `docker-compose.yml`, changeSet'ы миграций, скрипты сборки) — 1–2
    фразы, зачем значение и что сломается без него; правка только комментариев доказывается сравнением конфигурации до и
    после (дерево YAML, `docker compose config`, строки `Dockerfile` без комментариев). Никаких следов разработки вне
    контура (PR, GitHub, веток, gauntlet, гейтов, сессий, ролей, шагов плана, «решения владельца»).

## 4. Источники документации

Таблица официальных источников по технологиям и правила сверки версий вынесены в `gauntlet/SOURCES.md`. Для правила 12
(`gauntlet/CLAUDE.md`) не загружай `gauntlet/SOURCES.md` целиком: выбирай строки нужных библиотек через
`rg -i '<технология>' gauntlet/SOURCES.md` (или `grep -i`) и читай раздел «Правила проверки источников по версии» в конце
того же файла. Источники предметной области заданы в `gauntlet/CLAUDE.md` («Предметная область»): `<module>/CLAUDE.md` и
документы проекта.
