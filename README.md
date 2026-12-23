# Review Parser V2 — управление производительностью приложений

Учебный проект на **Java 21, Spring Boot и Maven** по дисциплине «Управление производительностью приложений». В основу работы положен ранее реализованный многопоточный парсер отзывов с Apple App Store и сайта «Доступное право».

Источники регистрируются через REST API, отзывы собираются в фоновых потоках, сохраняются в H2 или JSON и периодически обновляются по расписанию. В рамках данной работы мною были добавлены средства мониторинга и диагностики, исследованы причины снижения производительности, выполнены оптимизации и настроена трассировка этапов сбора отзывов.

## Основной результат

В сценарии **Mixed 1** оптимизированная версия **B2** по сравнению с исходной версией **B1** показала:

- **+68,2%** к пропускной способности (463,043 → 778,665 запроса/с);
- **−89,2%** к среднему времени ответа (21,159 → 2,284 мс).

В итоговой версии **B3** с включённой трассировкой относительно B1 пропускная способность выше на **62,16%**, а среднее время ответа ниже на **80,41%**. При этом число завершённых фоновых сборов при включении трассировки сократилось с 866 до 458. Поэтому результаты HTTP-нагрузки и производительность фонового сбора рассматриваются отдельно.

## Материалы проекта

1. [Презентация с анализом производительности (PPTX)](docs/UPP-presentation.pptx) | [PDF](docs/UPP-presentation.pdf).
2. [Графики Grafana и таблицы JMeter (PDF)](docs/UPP-Grafana-JMeter.pdf).
3. [Выводы об улучшении производительности (PDF)](docs/UPP-Performance-Conclusions.pdf).
4. [Отчёт о настройке JVM, VisualVM, Micrometer и Prometheus (PDF)](docs/UPP-JVM-VisualVM-Micrometer-Prometheus.pdf).

Подробные технические отчёты по контрольным версиям находятся в каталоге `performance/` и доступны по ссылкам в разделе «Этапы работы».

**Навигация:** [этапы работы](#этапы-работы) · [быстрый старт](#быстрый-старт) · [архитектура](#архитектура) · [мониторинг](#actuator-prometheus-и-grafana) · [результаты](#результаты-производительности).

## Предыстория и выбор источников

Первоначально в отдельном проекте `review-parser` мною были реализованы сборщики для IRecommend, Apple App Store и сайта «Доступное право». Из-за ограничений доступа к IRecommend для `review-parser-v2` были выбраны две площадки, на которых удалось подтвердить сбор реальных отзывов. RSS-интерфейс Apple App Store также может возвращать ответ без ожидаемого массива отзывов `feed.entry`, поэтому второй независимый источник позволяет проверять приложение даже при сбоях одной из площадок.

Для исследования производительности важно отделить работу приложения от времени ожидания внешней сети. Поэтому наряду с обычным режимом сбора был добавлен профиль `benchmark`: сетевые загрузчики заменяются локальными тестовыми данными, а парсинг, HTTP API, многопоточная обработка и запись в H2 остаются реальными. Так можно повторять нагрузочные эксперименты при сопоставимом начальном состоянии.

## Этапы работы

Задание содержит пять последовательных шагов. Работа организована в четыре этапа: шаги 2 и 3 объединены в один этап диагностики, поскольку анализ памяти и GC выполнялся вместе с профилированием JVM, JMeter и JMH. При этом оба шага выполнены и рассмотрены отдельно в отчётах.

| Этап проекта | Шаг задания | Что выполнено | Контрольная версия |
|---|---|---|---|
| 1. Мониторинг | 1 | Actuator, Micrometer, собственные метрики, Prometheus и Grafana | `stage-1-metrics` |
| 2. Базовые измерения и диагностика | 2, 3 | JMeter, JMH, VisualVM, анализ CPU, потоков, heap и GC; фиксация базовых показателей | [`baseline-b1`](performance/baseline-b1.md) |
| 3. Оптимизация | 4 | SQL-запись, транзакции, индекс, синхронизация, отложенные задачи и структуры данных; повторные эксперименты | [`optimized-b2`](performance/optimized-b2.md) |
| 4. Архитектура и трассировка | 5 | Разделение ответственности, OpenTelemetry, Jaeger, сравнение режимов трассировки | [`tracing-b3`](performance/tracing-b3.md) |

Тег `baseline-b0` соответствует исходному приложению до работы по управлению производительностью. B1 — инструментированная базовая версия, B2 — версия после оптимизации, B3 — итоговая версия с архитектурными изменениями и трассировкой.

Измерительный коммит B3 — `586f494`; тег `tracing-b3` указывает на объединённую версию `728b72d`. Проверка `git diff --stat 586f494 tracing-b3` показала, что между ними добавлен только технический отчёт `performance/tracing-b3.md`, а исходный код остался без изменений.

## Структура репозитория

- `src/main/java/` — исходный код приложения.
- `src/main/resources/` — настройки профилей и схема H2.
- `src/test/java/` — модульные, интеграционные тесты и JMH.
- `monitoring/prometheus/` — конфигурация опроса метрик.
- `monitoring/grafana/` — дашборд Grafana.
- `performance/fixtures/` — локальные шаблоны отзывов для воспроизводимых экспериментов.
- `performance/jmeter/` — нагрузочные сценарии.
- `performance/` — технические отчёты B1, B2 и B3.
- `docs/` — итоговые документы и презентация.

## Реализованная функциональность

- Регистрация источников REST API, асинхронный сбор и повторное обновление по расписанию.
- Пул из 4 рабочих потоков с очередью на 8 задач; не более 12 принятых логических сборов. Повторный запрос по уже собираемому источнику не создаёт параллельный сбор. Отложенные продолжения не удерживают рабочий поток.
- Хранение H2 (Spring JDBC) или JSON; фильтрация по оценке и сортировка отзывов через `parallelStream()`.
- Actuator, Micrometer, Prometheus, Grafana; JMeter, JMH, VisualVM и анализ GC; OpenTelemetry и Jaeger.

## Основные технологии

Java 21, Spring Boot 4.1.2, Maven Wrapper, Spring MVC, WebClient, Jsoup, JDBC/H2, JUnit, Spring Boot Test.

## Быстрый старт

Для запуска необходимы **JDK 21** и свободные порты **8080 и 8081**. Для обычного сбора нужен доступ к поддерживаемым сайтам; Maven отдельно устанавливать не требуется. Команды выполняются в **Windows PowerShell** из корневой папки `review-parser-performance`, где находится `pom.xml`.

**1. Запуск приложения**

```powershell
.\mvnw.cmd spring-boot:run
```

По умолчанию используется файловая H2, плановый сбор каждые 60 секунд, трассировка отключена. Дождитесь сообщения `Started ReviewParserV2Application` и оставьте приложение работающим.

**2. Регистрация источника**

Во втором окне PowerShell выполните:

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/sources" -Method Post -ContentType "application/json" -Body '{"url":"https://dostupnoepravo.ru/review/companies/310-yuridicheskaya-kollegiya"}'
```

**3. Проверка состояния сбора**

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/sources"
```

**4. Получение отзывов**

```powershell
(Invoke-RestMethod -Uri "http://localhost:8080/answer").Count
```

HTTP 202 Accepted означает, что запрос принят. Дождитесь статуса COMPLETED в GET /sources, чтобы проверить результат. При FAILED после неудачного повторного сбора ранее сохранённые отзывы остаются доступны. При достижении лимита новых сборов возможен HTTP 503.

| Метод и маршрут | Назначение |
|---|---|
| POST /sources | Регистрация URL и запуск сбора |
| GET /sources | Источники и статусы QUEUED, RUNNING, COMPLETED, FAILED |
| GET /answer | Отзывы в JSON; необязательные параметры sourceId, minRating, sortBy=rating или publishedAt, direction=asc или desc |

## Подробная проверка работы

### Регистрация второго источника

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/sources" -Method Post -ContentType "application/json" -Body '{"url":"https://apps.apple.com/ru/app/telegram-messenger/id686449807"}'
```

### Просмотр источников и отзывов

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/sources" | Format-List
Invoke-RestMethod -Uri "http://localhost:8080/answer?sourceId=1"
```

Здесь `sourceId=1` приведён для примера; фактические идентификаторы возвращает `GET /sources`.

### Фильтрация и сортировка

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/answer?minRating=4&sortBy=rating&direction=desc"
```

Статусы хранятся в памяти; после перезапуска у восстановленного источника статус может быть пустым до нового сбора. Поля отзыва: externalId, sourceUrl, author, title, content, rating, publishedAt.

## Источники и тестовые данные

В обычном режиме поддерживаются страницы приложений Apple App Store и страницы компаний/юристов сайта «Доступное право». IRecommend исключён из V2 из-за ограничений доступа; универсальный парсинг сайтов не реализован.

| Источник | URL | Отзывов в benchmark |
|---|---|---:|
| Telegram | https://apps.apple.com/ru/app/telegram-messenger/id686449807 | 150 |
| Instagram | https://apps.apple.com/ru/app/instagram/id389801252 | 150 |
| WhatsApp | https://apps.apple.com/ru/app/whatsapp-messenger/id310633997 | 150 |
| Юридическая коллегия | https://dostupnoepravo.ru/review/companies/310-yuridicheskaya-kollegiya | 60 |
| Васев | https://dostupnoepravo.ru/review/lawyers/5010-vasev-oleg-vadimovich | 60 |
| Айвазян | https://dostupnoepravo.ru/review/lawyers/5636-ayvazyan-artem-timurovich | 60 |
| **Всего** | | **630** |

Историческая проверка V2 от 06.11.2026: 6 источников, 507 реальных отзывов, восстановление после перезапуска. В B1 повторная проверка от 16.12.2026 дала 508 отзывов. Эти значения не гарантированы при следующих обращениях. В профиле `benchmark` из локальных шаблонов формируются по три страницы на источник: по 50 отзывов для Apple App Store и по 20 для «Доступного права». Итого 630 отзывов по шести исходным источникам. Это синтетические данные для измерений, а не количество реальных отзывов на площадках.

## Архитектура

Единственное развёртываемое приложение с тремя логическими bounded contexts:

```mermaid
flowchart TD
    API[REST API] --> SM
    subgraph APP[Review Parser V2]
        SM[Source Management]
        RC[Review Collection]
        RQ[Review Query]
        ST[ReviewSnapshotStore]
        SM -->|CollectionTarget| RC
        SM -->|Query| RQ
        RC -->|ResultWriter| ST
        RQ -->|SnapshotReader| ST
    end
    ST --> DB[(H2 / JSON)]
    APP -. OpenTelemetry .-> J[Jaeger]
    APP -. Micrometer .-> P[Prometheus]
    P --> G[Grafana]
```

Контексты разделяют обязанности регистрации, асинхронного сбора и чтения. Они используют общую персистентность и процесс, а не независимо развёртываемые микросервисы. ReviewSnapshotStore публикует неизменяемые снимки после сохранения.

## Реализованные оптимизации

В ходе диагностики B1 были обнаружены конкуренция потоков за общий монитор `SourceService`, повторная запись полного набора отзывов при обновлении отдельного источника и затраты на обработку коллекций. Также проанализированы журналы GC, снимки кучи и результаты JMH.

| Проблема | Изменение |
|---|---|
| Повторная запись всех отзывов | Обновление записей только конкретного источника, пакетная запись (`batchUpdate`), транзакция с откатом при `IOException` |
| Сортировка данных H2 | Составной индекс `(source_id, review_position, external_id)`; в плане запроса используется порядок индекса |
| Широкая синхронизация | Разделение блокировок состояния и сохранения; чтение не удерживает блокировку записи |
| Блокирующие задержки сборщиков | Отложенные продолжения через планировщик вместо удержания рабочего потока во время ожидания |
| Линейный поиск источника по ID | Дополнительный индекс `HashMap`: средняя сложность поиска O(1) вместо O(n), ценой O(n) дополнительной памяти |
| Повторное построение списка всех отзывов | Публикация неизменяемого снимка после сохранения; получение готового снимка O(1), фильтрация, сортировка и сериализация выполняются отдельно |

Характерный N+1 в исследованных SQL-запросах не выявлен. Оптимизация SQL была направлена на реально обнаруженную повторную запись данных и порядок сортировки, а не на формальное устранение N+1. Единичное измерение `EXPLAIN ANALYZE` не является самостоятельным доказательством ускорения всего приложения.

Отдельными коммитами выделены исправления замечаний к предыдущей работе:

| Коммит | Исправление |
|---|---|
| `728ae7c` | Разделение обязанностей `SourceService` |
| `3b95b7e` | Настраиваемый интервал журнала состояния пула |
| `9af2082` | Диагностическое журналирование ошибок загрузки |
| `48387a1` | Сокращение области синхронизации |
| `3160af6` | Устранение блокирующих задержек в асинхронном сборе |

Полное описание изменений и результатов приведено в [отчёте B2](performance/optimized-b2.md).

## Хранение, профили и настройки

| Режим | Назначение |
|---|---|
| По умолчанию | Реальные источники, файловая H2, плановый сбор, без экспорта трасс |
| benchmark | Локальные fixtures, H2 in-memory, автоматический сбор отключён, HTTP 127.0.0.1:8080 |
| tracing | Экспорт OTLP HTTP в Jaeger, sampling 1.0 |
| benchmark,tracing | Контролируемый сбор с включённой трассировкой |

Настройки в `src/main/resources/application*.properties`. H2: `data/review-parser-v2-db`; для JSON: `review.storage.mode=json`, файлы `data/sources.json` и `data/reviews.json`. Режимы не переносят данные автоматически. Плановый интервал: `review.collection.schedule-interval-seconds` (0 — отключён). Интервал журналирования пула: `review.executor.status-log-interval-seconds` (по умолчанию 30). Схема БД: `src/main/resources/schema.sql`.

В чистом клоне ранее собранных отзывов нет. Для переключения на JSON-хранение остановите приложение и выполните:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--review.storage.mode=json"
```

Проверка восстановления H2 без повторного сбора:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--review.collection.schedule-interval-seconds=0"
```

## Actuator, Prometheus и Grafana

Management endpoint доступен локально на 127.0.0.1:8081.

| Маршрут | Назначение |
|---|---|
| /actuator/health | Состояние приложения |
| /actuator/info | Информация о приложении |
| /actuator/metrics | Имена метрик |
| /actuator/metrics/http.server.requests | Статистика HTTP-запросов |
| /actuator/threaddump | Состояния потоков, стеки и мониторы |
| /actuator/prometheus | Экспозиция Prometheus |

Пример: `Invoke-RestMethod http://127.0.0.1:8081/actuator/metrics/review.parser.duration`. ParserMetrics регистрирует timers `review.collection.duration`, `review.parser.duration` с гистограммами, counters `review.collection.success/failure`, `review.parser.success/failure`, `review.db.records.written` (committed rows в H2), gauges `review.executor.active/queued/pool.size`. Здесь запись через / означает отдельные имена с общим префиксом.

1. Запустить приложение.
2. Запустить установленный Prometheus с конфигурацией `monitoring/prometheus/prometheus.yml` (scrape interval 5 s; target 127.0.0.1:8081). Например, из корня проекта, если prometheus.exe доступен в PATH:

   ```powershell
   prometheus.exe --config.file="monitoring/prometheus/prometheus.yml" --web.listen-address="127.0.0.1:9090"
   ```

3. В http://127.0.0.1:9090/targets проверить target UP.
4. Запустить Grafana, открыть http://localhost:3000, создать datasource Prometheus с URL http://127.0.0.1:9090. Импортировать `monitoring/grafana/review-parser-dashboard.json` и выбрать этот datasource.
5. Дашборд из 10 панелей показывает длительности, ошибки и успехи, записи БД, executor, heap, GC и HTTP. Для сравнения зафиксировать временной диапазон; rate Grafana и throughput JMeter имеют разные окна.

В работе использовались Prometheus 3.17.0, Grafana 13.4.0, VisualVM 2.2.2. 

## Нагрузочное тестирование и диагностика

Запуск из корня проекта с изолированной H2 и JVM-параметрами основного эксперимента:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=benchmark" "-Dspring-boot.run.jvmArguments=-Xms256m -Xmx1024m -XX:+UseG1GC -XX:TieredStopAtLevel=1 -Xlog:gc*:file=target/benchmark-gc.log:time,uptime,level,tags"
```

Зарегистрировать шесть URL из таблицы, дождаться COMPLETED и 630 отзывов. Перед каждым сопоставимым прогоном нужна новая JVM/H2 и такое же начальное состояние.

JMeter 5.6.3, `performance/jmeter/review-api-load.jmx`: 20 пользователей, ramp-up 10 с, 100 циклов, 4 HTTP-запроса за цикл (8000 всего). Сценарий обращается к реальному HTTP-приложению; внешняя сеть при сборе заменена fixtures. Пример non-GUI команды (имена выходных файлов должны быть новыми):

```powershell
jmeter.bat -n -t performance/jmeter/review-api-load.jmx -l target/run.jtl -j target/run.log -e -o target/jmeter-report
```

Отдельный сценарий `performance/jmeter/executor-overload.jmx` проверяет ограничение принятых задач; намеренные 503 не являются ошибками основной нагрузки. Сохранять JTL, статистику JMeter, журнал GC и снимки счётчиков до/после прогона. Перенести первичные измерения из `target/` до выполнения `clean`.

Для Mixed 1 периодический опрос приложения в Prometheus отключается; для Mixed 2 — включается, результаты визуализируются в Grafana. Для B3 off/on опрос также отключается: разовые снимки счётчиков до/после не означают активный scrape. Диагностические сессии VisualVM выполняются отдельно. Для Read-only используется отдельная копия JMX без `POST /sources`: три GET-запроса за цикл (6 000 запросов). К моменту этого эксперимента после проверки перегрузки к исходным 630 отзывам были добавлены 720 отзывов от 12 дополнительных успешно обработанных источников; итоговый начальный набор Read-only — 1 350 отзывов. Если при воспроизведении число отзывов отличается, сравнивать результаты с исходным Read-only напрямую не следует.

### VisualVM и анализ GC

1. Запустить VisualVM и выбрать процесс `ReviewParserV2Application`, а не Maven Launcher.
2. В Monitor наблюдать CPU, heap и активность GC до нагрузки, во время неё и после завершения.
3. В отдельном диагностическом прогоне использовать CPU Sampler для поиска затратных методов и Memory Sampler для сравнения классов объектов.
4. Во вкладке Threads проверить состояния потоков; снять thread dump для анализа блокировок. Heap dump сохранить отдельно для изучения объектов в куче.
5. Сопоставить результаты с GC log и временными границами JTL; создание heap dump может инициировать Full GC, поэтому не включать его в измеряемое окно.

В контрольных дампах B1 и B2 число потоков в состоянии `BLOCKED` изменилось с 20 до 0. Это результаты двух отдельных снимков, а не доказательство полного отсутствия блокировок. Подробности и графики находятся в [отчёте о настройке JVM](docs/UPP-JVM-VisualVM-Micrometer-Prometheus.pdf).

### JMH

Классы `JsonParsingBenchmark` и `HtmlParsingBenchmark` в src/test/java. JMH 1.37: for, Stream, parallelStream, 100/1000/10000 элементов, average time ms/op, 3×1 с warmup, 5×1 с measurement, 2 forks, 1 JMH thread, GC profiler. Setup проверяет эквивалентность результатов. Пример построения test classpath и запуска из корня (команды для воспроизведения, не результаты нового запуска):

```powershell
.\mvnw.cmd test-compile dependency:build-classpath "-Dmdep.outputFile=target/jmh-classpath.txt" "-DincludeScope=test"
$cp = "target/test-classes;target/classes;" + (Get-Content target/jmh-classpath.txt -Raw).Trim()
java -cp $cp org.openjdk.jmh.Main ".*(JsonParsingBenchmark|HtmlParsingBenchmark).*" -t 1 -prof gc -rf json -rff target/jmh-results.json
```

## OpenTelemetry и Jaeger

Запустить Jaeger 2.23.0 с локальным OTLP HTTP receiver на 4318 и UI на 16686. Затем запустить приложение с профилями benchmark,tracing:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=benchmark,tracing"
```

Для сравнения JMeter использовать те же JVM flags, что без tracing, и новую H2. Профиль tracing включает экспорт на `http://127.0.0.1:4318/v1/traces`, sampling 100%; стандартный профиль экспорт отключает. OTLP metrics/logs отключены, метрики остаются в Prometheus, логи локальные. После GET /sources, GET /answer и POST /sources открыть http://127.0.0.1:16686 и выбрать сервис review-parser-v2. В timeline видны HTTP, register, collection, queue/deferred, load/parse/save; traceId/spanId коррелируют с журналом stage/outcome/durationMs. Для автоматического сбора нужен ненулевой интервал. HTTP 202 и результат фоновой задачи различаются.

## Результаты производительности

В сопоставимых основных JMeter прогонах (20 пользователей, 8000 запросов, 630 начальных отзывов, H2 in-memory):

| Показатель | B1 | B2 | B3 off | B3 on |
|---|---:|---:|---:|---:|
| Throughput, req/s | 463,043 | 778,665 | 769,231 | 750,892 |
| Mean elapsed, мс | 21,1585 | 2,284375 | 2,520625 | 4,145 |
| P95/P99 elapsed, мс | 69/114 | 4/5 | 5/6 | 10/15 |
| Mean latency, мс | 18,989625 | 1,5085 | 1,656375 | 2,98625 |
| HTTP errors, % | 0 | 0 | 0 | 0 |

B2 относительно B1: throughput +68,2%, mean elapsed −89,2%. B3 с tracing относительно B1: throughput +62,16%, mean elapsed −80,41%. Включение tracing относительно B3 off: throughput −2,4%, mean elapsed +64,4%, latency +80,3%. Latency измеряет время до первого байта, elapsed — полный ответ. B3 — два конкретных прогона на одной версии. Число успешных фоновых сборов составило 866 без tracing и 458 с tracing (−47,1%). При равном HTTP-объёме объём завершённой фоновой работы различается; улучшение HTTP throughput относительно B1 не означает такого же ускорения сбора отзывов.

Дополнительные прогоны B1 и B2 рассматриваются отдельно:

| Сценарий | Throughput B1 → B2, запросов/с | Среднее elapsed B1 → B2, мс |
|---|---:|---:|
| Mixed 2, с мониторингом | 455,192 → 779,499 | 21,797 → 2,193 |
| Read-only, 1 350 отзывов | 563,592 → 565,984 | 4,876 → 4,369 |

Ускорение смешанной нагрузки наиболее заметно, а в режиме только чтения прирост пропускной способности невелик. Это согласуется с тем, что значительная часть оптимизаций касается фонового сбора, записи в БД и синхронизации.

Подробные результаты и ограничения:
- [B1 — исходная производительность](performance/baseline-b1.md).
- [B2 — оптимизация](performance/optimized-b2.md).
- [B3 — трассировка и итоговое сравнение](performance/tracing-b3.md).
- [Выводы об улучшении производительности](docs/UPP-Performance-Conclusions.pdf).

## Тесты и ограничения

```powershell
.\mvnw.cmd clean test
```

**Контрольная проверка 24 декабря 2026 года на ветке `master`, коммит `728b72d`: 104 теста, 0 failures/errors/skips, `BUILD SUCCESS`.** Автоматические тесты используют контролируемые данные; сбор с реальных сайтов проверялся отдельно.

Обработка ограничена тремя страницами на источник. Реальная нагрузка зависит от доступности сайтов и формата их данных; JMeter и JMH выполнялись на контролируемых данных. Характерный N+1 не найден; оптимизированы повторные SQL-записи, транзакции и индекс. JMH не измеряет напрямую эффект всех production-оптимизаций. Использовать реальные Grafana/Jaeger и первичные файлы измерений для подтверждения результатов, не смешивать разные режимы.
