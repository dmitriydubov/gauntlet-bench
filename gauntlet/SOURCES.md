# Gauntlet: официальные источники документации по технологиям (к правилу 12)

Единственные допустимые технологические источники для правила 12 (`gauntlet/PROCESS.md`). Не читай этот файл целиком в
контекст сессии или карточки: выбирай только строки затронутых технологий поиском (`rg -i '<технология>' gauntlet/SOURCES.md`
или `grep -i`) и сверяйся с разделом «Правила проверки источников по версии» в конце файла. Источники предметной области
задаются в `gauntlet/PROCESS.md` («Предметная область»): `<module>/CLAUDE.md` и каталог документов проекта (PDF читаются
инструментом Read постранично).

Версии — те, что разрешает сборка модуля (`project.*` в `./gradlew gauntletInfo` и `./gradlew dependencies`; в эталоне —
Spring Boot 4.0.7, при установке таблица приводится к версиям своей сборки); при обновлении BOM сверяй по новой версии.
`<версия>` — версия артефакта из `./gradlew dependencies`. Адреса проверены запросом из облачной сессии эталона
2026-09-30, ревизия 2026-10-05 (при установке повторить проверку из своего окружения); пометка «закрыт» — домен не
пропускает сетевая политика окружения (прокси отвечает `CONNECT tunnel failed, response 403`), тогда сразу переходи на
запасной путь. Домены, которые стоит открыть в Network access окружения (решение владельца): `docs.liquibase.com`,
`prometheus.io`, `docs.docker.com`, `git-scm.com`, `docs.github.com`; по желанию — `search.maven.org`,
`central.sonatype.com` и `api.osv.dev`.

## Технологии (версия из сборки → источник той же версии)

| Что | Официальный источник | Если сайт недоступен |
|---|---|---|
| Java SE 21 | API: docs.oracle.com/en/java/javase/21/docs/api/; JLS и JVMS: docs.oracle.com/javase/specs/ (se21) | `javap -p -c` на классах JDK |
| Spring Boot 4.0.7 | docs.spring.io/spring-boot/4.0/; API: docs.spring.io/spring-boot/4.0/api/java/; свойства: docs.spring.io/spring-boot/4.0/appendix/application-properties/; плагин Gradle: docs.spring.io/spring-boot/4.0/gradle-plugin/; Actuator и метрики: docs.spring.io/spring-boot/4.0/reference/actuator/ (metrics.html, endpoints.html); кэш: docs.spring.io/spring-boot/4.0/reference/io/caching.html; Testcontainers: docs.spring.io/spring-boot/4.0/reference/testing/testcontainers.html; миграция: вики github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide (из сессии закрыта, raw-вики Boot отвечает 404 — открывает человек) | `META-INF/spring-configuration-metadata.json` в jar, `javap` |
| Spring Framework 7.0.8 | docs.spring.io/spring-framework/reference/7.0/ (в т. ч. core/resilience.html — `@Retryable`, `RetryTemplate`, `@ConcurrencyLimit`, включаются `@EnableResilientMethods`; core/null-safety.html — JSpecify; integration/cache.html — `@Cacheable`/`@CacheEvict`, менеджеры кэша); **адрес с `7.0/` перенаправляет на страницу без версии** — это текущая ветка 7.0.x (метатег `version` показывал 7.0.9 при сборке на 7.0.8: патч-расхождение, сверять по метатегу); Javadoc: docs.spring.io/spring-framework/docs/7.0.x/javadoc-api/; изменения: raw.githubusercontent.com/wiki/spring-projects/spring-framework/Spring-Framework-7.0-Release-Notes.md | javadoc-jar и sources-jar, `javap` |
| Spring AMQP 4.0.4 | docs.spring.io/spring-amqp/reference/4.0/; API: docs.spring.io/spring-amqp/docs/4.0.4/api/ | javadoc-jar, `javap` |
| Spring Data JPA 4.0.6 | docs.spring.io/spring-data/jpa/reference/4.0/; API: docs.spring.io/spring-data/jpa/reference/4.0/api/java/ | javadoc-jar, `javap` |
| Hibernate ORM 7.2.19 | docs.hibernate.org/orm/7.2/ (руководство: userguide/html_single/Hibernate_User_Guide.html) | javadoc-jar, `javap` |
| Hibernate Validator 9.0.1, Jakarta Validation 3.1 | docs.jboss.org/hibernate/validator/9.0/reference/en-US/html_single/; jakarta.ee/specifications/bean-validation/3.1/ | javadoc-jar |
| Jakarta Persistence 3.2 | jakarta.ee/specifications/persistence/3.2/ | javadoc-jar |
| Liquibase 5.0.3 | docs.liquibase.com — **закрыт** (с 2026-10-05; репозиторий исходников документации liquibase/liquibase-docs заархивирован в сентябре 2025 и ветки под 5.0 не имеет) | javadoc-jar: javadoc.io/doc/org.liquibase/liquibase-core/5.0.3; sources-jar `org.liquibase:liquibase-core`; исходники по тегу raw.githubusercontent.com/liquibase/liquibase/v5.0.3/ (README, `liquibase-standard/src/main/resources/` — схемы changelog); поведение проверять `./gradlew test` с Testcontainers |
| PostgreSQL 16 (образ `postgres:16.10-alpine`), JDBC 42.7.11 | www.postgresql.org/docs/16/; jdbc.postgresql.org/documentation/ | исходник документации: raw.githubusercontent.com/postgres/postgres/REL_16_STABLE/doc/src/sgml/ |
| RabbitMQ 4.1 (образ `rabbitmq:4.1.2-alpine` — патч-версия брокера рабочего контура): подтверждения, повторная доставка, DLX, аргументы очередей | www.rabbitmq.com/docs/4.1/<страница> (например, /docs/4.1/confirms) — **открыт с 2026-10-05**, брать адрес с версией: /docs/<страница> без версии показывает последнюю | исходники той же документации: raw.githubusercontent.com/rabbitmq/rabbitmq-website/main/versioned_docs/version-4.1/<страница>.md (например, confirms.md) |
| RabbitMQ Java-клиент 5.27.1 | www.rabbitmq.com/client-libraries/java-api-guide; Javadoc rabbitmq.github.io/rabbitmq-java-client/api/current/ — **открыты с 2026-10-05** (Javadoc — последней версии клиента, сверять с 5.27.1 по javadoc-jar) | javadoc-jar `com.rabbitmq:amqp-client:5.27.1`; raw.githubusercontent.com/rabbitmq/rabbitmq-java-client/v5.27.1/ |
| Jackson 3.1.4 (`tools.jackson`) | javadoc.io/doc/tools.jackson.core/jackson-databind/3.1.4; миграция: raw.githubusercontent.com/FasterXML/jackson/main/jackson3/MIGRATING_TO_JACKSON_3.md | javadoc-jar, `javap` |
| JSpecify 1.0 | jspecify.dev/docs/user-guide/ | javadoc-jar |
| Tomcat 11.0.22 (встроенный) | tomcat.apache.org/tomcat-11.0-doc/ | javadoc-jar |
| Kubernetes (пробы liveness/readiness, graceful shutdown — только при вопросах эксплуатации; манифестов в репозитории нет) | kubernetes.io/docs — **закрыт** | исходники документации: raw.githubusercontent.com/kubernetes/website/main/content/en/docs/<раздел>.md (например, concepts/workloads/pods/pod-lifecycle.md) |
| HikariCP 7.0.2 (пул соединений, версия из BOM Boot 4.0.7) | README по тегу: raw.githubusercontent.com/brettwooldridge/HikariCP/HikariCP-7.0.2/README.md (свойства пула, единицы и умолчания) | sources-jar и javadoc-jar `com.zaxxer:HikariCP:7.0.2` |
| SLF4J 2.0, Logback 1.5 | www.slf4j.org/manual.html, www.slf4j.org/api/; logback.qos.ch/manual/ | `javap` |
| Micrometer 1.16.6 (`micrometer-core`; для метрик Prometheus — `micrometer-registry-prometheus:1.16.6`) | docs.micrometer.io/micrometer/reference/1.16/ (реестр Prometheus: implementations/prometheus.html; имена и теги метрик, `MeterBinder`) ; Javadoc: javadoc.io/doc/io.micrometer/micrometer-registry-prometheus/1.16.6 | javadoc-jar, `javap` |
| Prometheus (формат выдачи `/actuator/prometheus`, типы метрик, правила именования) | prometheus.io/docs — **закрыт** | исходники документации: raw.githubusercontent.com/prometheus/docs/main/docs/instrumenting/exposition_formats.md, …/docs/practices/naming.md; клиент Java (его использует реестр Micrometer): raw.githubusercontent.com/prometheus/client_java/main/README.md |
| Caffeine 3.2.4 и Spring Cache (кэш справочников: `spring-boot-starter-cache`, `com.github.ben-manes.caffeine:caffeine:3.2.4`) | Caffeine: raw.githubusercontent.com/ben-manes/caffeine/v3.2.4/README.md и вики raw.githubusercontent.com/wiki/ben-manes/caffeine/<Страница>.md (Home, Population, Eviction, Statistics); Javadoc: javadoc.io/doc/com.github.ben-manes.caffeine/caffeine/3.2.4; Spring Cache — строки Spring Framework и Spring Boot выше (integration/cache.html, io/caching.html; свойства `spring.cache.caffeine.spec`) | javadoc-jar, `javap`; страницы вики github.com закрыты — только raw |
| JUnit 6.0.3 | docs.junit.org/6.0.3/ — **открыт с 2026-10-05** (руководство с версией в пути: docs.junit.org/6.0.3/user-guide/, Javadoc docs.junit.org/6.0.3/api/) | исходники руководства по тегу: raw.githubusercontent.com/junit-team/junit-framework/r6.0.3/documentation/modules/ROOT/pages/ (оглавление — …/modules/ROOT/nav.adoc); javadoc-jar |
| AssertJ 3.27.7 | assertj.github.io/doc/ | raw.githubusercontent.com/assertj/doc/main/src/docs/asciidoc/user-guide/ |
| Mockito 5.20.0 | Javadoc (он же руководство): javadoc.io/doc/org.mockito/mockito-core/5.20.0 (site.mockito.org открыт с 2026-10-05, но без версии — только как указатель) | javadoc-jar |
| Testcontainers 2.0.5 | java.testcontainers.org (модули: /modules/databases/postgres/, /modules/rabbitmq/) | raw.githubusercontent.com/testcontainers/testcontainers-java/2.0.5/docs/ |
| Awaitility 4.3 | руководство — вики: raw.githubusercontent.com/wiki/awaitility/awaitility/Usage.md | javadoc-jar |
| Cucumber-JVM 8.0.1 (приёмка); Cucumber Expressions 20.1.0; Gherkin 42.0.1 | cucumber.io/docs/ (Java: installation/java/; выражения шагов — docs/cucumber/cucumber-expressions/); Gherkin на русском — cucumber.io/docs/gherkin/languages/. Сайт без версии — сверять с исходниками по тегу | javadoc-jar, raw.githubusercontent.com/cucumber/cucumber-jvm/v8.0.1/; грамматика выражений шагов (альтернативы `a/b`, параметры) — raw.githubusercontent.com/cucumber/cucumber-expressions/v20.1.0/ARCHITECTURE.md (README тега документации не содержит); грамматика Gherkin — raw.githubusercontent.com/cucumber/gherkin/v42.0.1/gherkin.berp |
| Gradle 8.14.3 | docs.gradle.org/8.14.3/userguide/; DSL: docs.gradle.org/8.14.3/dsl/ | нет |
| Docker Compose v5.1.1 (CLI; сверять `docker compose version` в сессии) и спецификация compose-файла (`docker-compose.yml`) | docs.docker.com — **закрыт** | CLI — по тегу версии: raw.githubusercontent.com/docker/compose/v5.1.1/docs/reference/<команда>.md; файл — raw.githubusercontent.com/docker/docs/main/content/reference/compose-file/<раздел>.md и raw.githubusercontent.com/compose-spec/compose-spec/main/<NN>-<раздел>.md; поведение проверять `docker compose … config` |
| Dockerfile и BuildKit (`Dockerfile` модуля: `RUN --mount`, `FROM ${ARG}`) | docs.docker.com — **закрыт** | raw.githubusercontent.com/moby/buildkit/master/frontend/dockerfile/docs/reference.md; поведение проверять `docker build` локально |
| Гейты: PIT 1.22.1, gradle-pitest-plugin 1.19.0, ArchUnit 1.5.1, Checkstyle 12.3.1, PMD 7.27.0, JaCoCo 0.8.15 | pitest.org; gradle-pitest-plugin.solidsoft.info; www.archunit.org/userguide/; checkstyle.org; docs.pmd-code.org/pmd-doc-7.27.0/; www.jacoco.org/jacoco/trunk/doc/ | по тегу версии на raw.githubusercontent.com: hcoles/pitest/1.22.1/README.md; szpak/gradle-pitest-plugin/release/1.19.0/README.md; TNG/ArchUnit/v1.5.1/docs/userguide/; checkstyle/checkstyle/checkstyle-12.3.1/src/site/xdoc/checks/; pmd/pmd/pmd_releases/7.27.0/pmd-java/src/main/resources/category/java/; jacoco/jacoco/v0.8.15/org.jacoco.doc/docroot/doc/ |
| Git (`.gitattributes`, `.gitignore`; версия — `git --version` в сессии) | git-scm.com/docs — **закрыт** (и без версии) | по тегу версии: raw.githubusercontent.com/git/git/v<версия>/Documentation/<страница>.txt; поведение проверять `git ls-files --eol`, `git check-attr` |
| GitHub Actions (`.github/workflows/gauntlet.yml`) | docs.github.com — **закрыт** | raw.githubusercontent.com/github/docs/main/content/actions/reference/workflows-and-actions/workflow-syntax.md; поведение проверять прогоном CI на PR |
| Образы контейнеров: `postgres:16.10-alpine`, `rabbitmq:4.1.2-alpine`, `eclipse-temurin:21.0.12.1_1-jdk/-jre`, `testcontainers/ryuk` | hub.docker.com/v2/repositories/library/<образ>/tags?name=<тег>; mirror.gcr.io/v2/library/<образ>/tags/list; Temurin: raw.githubusercontent.com/adoptium/containers/main/README.md | `docker manifest inspect`, `docker run … --version` |
| Maven Central (версии артефактов, javadoc-jar и sources-jar) | repo.maven.apache.org/maven2/<group/path>/<artifact>/maven-metadata.xml и …/<version>/<artifact>-<version>-javadoc.jar; зеркало javadoc.io/doc/<group>/<artifact>/<version> | search.maven.org и central.sonatype.com — **закрыты**; плагины Gradle: plugins.gradle.org/plugin/<id> открыт; дистрибутивы services.gradle.org — **закрыты** |
| Хуки и сабагенты Claude Code (`.claude/settings.json`, `.claude/agents/`, `gauntlet/hooks/`) | code.claude.com/docs/en/hooks, code.claude.com/docs/en/sub-agents — сверять с `claude --version` | поведение проверять `python3 gauntlet/hooks/selftest.py` и журналом хука в `build/gauntlet/` |

## Правила проверки источников по версии

- Адрес без версии показывает последнюю ветку, а не нашу: у `docs.spring.io`, `docs.hibernate.org`, `docs.micrometer.io`
  версия `major.minor` стоит в пути (`/spring-boot/4.0/`, `/orm/7.2/`, `/reference/1.16/`); сверь по метатегу `version`.
  Сайты без версий (`docs.liquibase.com`, `java.testcontainers.org`, `assertj.github.io`, `cucumber.io`) допустимы,
  только если страница не расходится с исходниками по тегу нужной версии (в отчёт идёт ссылка на тег).
- Страница с `major.minor` может расходиться с кодом патч-версии (пример: `LiquibaseAutoConfiguration.getMigrationDataSource`
  в `spring-boot-liquibase 4.0.7` при заданном `spring.liquibase.url` не наследует `spring.datasource.*`): при
  расхождении прав код нужной версии (`sources-jar`, `javap`), в «Сверку по документации» идут оба источника.
- Универсальный офлайн-порядок: `META-INF/spring-configuration-metadata.json` внутри jar → `javadoc-jar` и `sources-jar`
  нужной версии на `repo.maven.apache.org` (`javadoc.io`) → исходники по тегу на `raw.githubusercontent.com` → `javap -p -c`
  по jar в `~/.gradle/caches/modules-2/files-2.1/`.
- Веб-страницы `github.com` чужих репозиториев из облачной сессии закрыты (`HTTP 403`) — бери `raw.githubusercontent.com/<owner>/<repo>/<тег>/…`
  и `raw.githubusercontent.com/wiki/<owner>/<repo>/<Страница>.md`; корпоративный реестр источником документации не является.
