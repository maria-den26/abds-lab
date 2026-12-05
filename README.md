# ЭнергоСбыт

[![Проверка лабораторных](https://github.com/maria-den26/abds-lab/actions/workflows/energosbyt.lab.yml/badge.svg)](https://github.com/maria-den26/abds-lab/actions/workflows/energosbyt.lab.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)
![Maven](https://img.shields.io/badge/Maven-3.9-C71A36?logo=apachemaven&logoColor=white)
![ClickHouse](https://img.shields.io/badge/ClickHouse-26.7-yellow)

Backend-сервис вымышленной ЖКХ-компании для практики по курсу «Архитектура систем обработки больших данных».

Сервис работает с кластером ClickHouse. Показания и платежи поступают через Kafka, справочники и счета загружаются из CSV.

## Содержание

- [Предметная область](#предметная-область)
- [Архитектура](#архитектура)
- [Модель данных](#модель-данных)
- [HTTP API](#http-api)
- [Запуск](#запуск)
- [Конфигурация](#конфигурация)
- [Структура проекта](#структура-проекта)
- [Тестирование](#тестирование)
- [Материалы курса](#материалы-курса)

## Предметная область

Компания поставляет электричество жилым домам и учитывает показания двухтарифных счётчиков. Объектом учёта выступает квартира или нежилое помещение. У объекта есть собственник, счётчик, тариф и история ежедневных показаний. На основании месячного потребления формируется счёт.

Проект демонстрирует Slowly Changing Dimensions: смену ФИО по SCD 1, историю тарифов по SCD 2 и хранение текущего и предыдущего телефонов по SCD 3. Движки ClickHouse также применяются для замены ошибочных показаний и отмены установок счётчиков.

## Архитектура

```text
Клиент → Spring Boot API → Distributed → 3 шарда × 2 реплики
Java-генератор → CSV → Distributed → справочники, привязки и счета
Java-продюсер → Kafka → представления на ch1/ch3/ch5 → локальные факты → вторые реплики
```

`ApiController` принимает HTTP-запросы, `Input` проверяет параметры и JSON, `EnergosbytService` реализует сценарии и правила SCD. `ClickHouse` передаёт параметризованные запросы по HTTP. `ApiErrors` возвращает ошибки в едином JSON-формате. Java-генератор потоково создаёт CSV; команды подготовки схемы и загрузки используют тот же исполняемый JAR, что и API.

Сервис учебный и работает без авторизации, cookie, сессий и Redis. Изменения данных сериализуются внутри одного экземпляра приложения. ClickHouse не обеспечивает внешние ключи, поэтому API проверяет существование связанных сущностей перед вставкой.

Стек: Java 21, Spring Boot 3.5, Maven, Docker Compose и ClickHouse 26.7.

## Модель данных

Факты ссылаются на измерения недвижимости, собственников, тарифов и счётчиков.
Показания `day_kw` и `night_kw` — накопительные значения счётчиков; в счёте указано потребление за месяц.

| Таблица | Назначение | Движок | Сортировочный ключ | Партиционирование |
| --- | --- | --- | --- | --- |
| `dim_realty` | Объекты недвижимости | `ReplicatedMergeTree` | `id` | Нет |
| `dim_gauges` | Счётчики | `ReplicatedMergeTree` | `id` | Нет |
| `dim_tariffs` | Тарифы, SCD 2 | `ReplicatedReplacingMergeTree(updated_at)` | `(id, valid_from)` | Нет |
| `dim_users` | Собственники, SCD 1 и SCD 3 | `ReplicatedReplacingMergeTree(updated_at)` | `id` | Нет |
| `fact_gauge_bindings` | Установки и отмены счётчиков | `ReplicatedVersionedCollapsingMergeTree(sign, version)` | `(realty_id, gauge_id)` | Нет |
| `fact_meter_readings` | Ежедневные показания | `ReplicatedReplacingMergeTree(created_at)` | `(realty_id, reading_date)` | По месяцу показания |
| `fact_invoice` | Счета | `ReplicatedMergeTree` | `(realty_id, created_at)` | По месяцу выставления |
| `fact_payments` | Платежи | `ReplicatedMergeTree` | `(realty_id, created_at)` | По месяцу срока оплаты |

### Обоснование ключей и партиционирования

- `dim_realty` и `dim_gauges`: ключ `id` соответствует поиску объекта и счётчика по идентификатору. Небольшие измерения хранятся в одной общей партиции, чтобы не создавать множество малых частей.
- `dim_users`: ключ `id` объединяет версии одного собственника. `updated_at` определяет актуальную строку, поэтому не входит в сортировочный ключ. Общая партиция сохраняет возможность слияния всех версий независимо от даты изменения.
- `dim_tariffs`: ключ `(id, valid_from)` сохраняет разные интервалы одного тарифа для SCD 2. При ключе только по `id` старые интервалы были бы потеряны при замещении. Исправления одного интервала выбираются по `updated_at`; все интервалы остаются в общей партиции небольшого измерения.
- `fact_gauge_bindings`: ключ `(realty_id, gauge_id)` группирует установки по объекту и прибору. Отмена повторяет ключ и версию исходной установки, а `sign` задаёт направление записи. Время установки не входит в ключ; партиционирования по времени нет, чтобы исходная строка и её поздняя отмена могли схлопнуться в одной партиции.
- `fact_meter_readings`: ключ `(realty_id, reading_date)` соответствует запросу показаний объекта за период и объединяет корректировки одной даты. Значения показаний и идентификатор счётчика не входят в ключ, поскольку могут корректироваться. `PARTITION BY toYYYYMM(reading_date)` ограничивает данные месяцем; неизменная дата гарантирует, что версии одного показания попадут в одну партицию.
- `fact_invoice`: ключ `(realty_id, created_at)` соответствует выборке счетов объекта с упорядочением по времени. Месячные партиции `toYYYYMM(created_at)` группируют счета по расчётным месяцам и позволяют обслуживать историю помесячно, не создавая отдельную партицию для каждого объекта или дня.

`ReplacingMergeTree` и `VersionedCollapsingMergeTree` выполняют слияния в фоне. В запросах, которым нужна актуальная версия, применяется `FINAL`; корректность API не зависит от предварительного `OPTIMIZE TABLE ... FINAL`. Для обычных таблиц `MergeTree` замещения строк нет.

Для всех фактов ключ Distributed равен `(realty_id - 1) % 3`. Счета, платежи и версии показаний объекта попадают на один шард. Для измерений применяется `(id - 1) % 3`, чтобы распределить объекты равномерно и хранить версии сущности вместе. У платежей сортировка по объекту и времени поддерживает выдачу последних платежей. Партиция по сроку оплаты объединяет платежи по месяцу счёта, включая позднюю оплату.

### Генерируемые данные

`make gen` записывает в `data/` CSV в UTF-8 без заголовков. Генератор детерминирован и создаёт строки потоково.

| Таблица | Содержимое |
| --- | --- |
| `dim_realty` | 1 000 квартир и нежилых помещений в десяти домах |
| `dim_gauges` | 1 100 счётчиков |
| `dim_users` | 1 000 собственников |
| `dim_tariffs` | Три версии тарифа: с 2023-11-01, 2024-11-01 и 2026-11-01; последняя действует до 2099-01-01 |
| `fact_gauge_bindings` | 1 200 исходных строк; после схлопывания остаётся 1 000 активных установок, 100 из них — версии 2 |
| `fact_invoice` | По 36 счетов на объект; срок оплаты — 10-е число следующего месяца |

Первые 100 объектов получают новый счётчик 2025-05-01. Его накопительные показания начинаются заново, но месячное потребление учитывает показания до и после замены. Цена счёта рассчитывается по тарифу на дату выставления.

## HTTP API

Тела запросов и ответов — JSON. Имена полей используют `snake_case`; даты имеют формат `YYYY-MM-DD`, дата и время — `YYYY-MM-DD HH:MM:SS` в UTC. Ошибки возвращаются как `{"message":"..."}`.

| Метод | Путь | Назначение |
| --- | --- | --- |
| `GET` | `/ping` | Проверка доступности; ответ `200` с пустым телом |
| `GET` | `/users/{id}` | Получить собственника |
| `PATCH` | `/users/{id}` | Изменить `fio` и/или `phone`; ответ `204` |
| `GET` | `/realty/{id}` | Получить объект недвижимости |
| `GET` | `/realty/{id}/payments?limit=10&offset=0` | Платежи от новых к старым, count по всем платежам объекта |
| `GET` | `/realty/{id}/readings?date_from=...&date_to=...` | Получить актуальные показания за включительный период |
| `GET` | `/realty/{id}/invoices?limit=10&offset=0` | Получить страницу счетов; сортировка по дате убыванию |
| `GET` | `/tariffs?date=2026-11-01` | Получить версию тарифа, действовавшую на дату |
| `POST` | `/realty/{id}/gauges` | Установить или заменить счётчик; ответ `201` |

Продюсер читает счета через `fact_invoice_dist`. Для каждого счётчика он накапливает дневной и ночной расход. Показания и платежи одного объекта отправляются в топики с одинаковым номером шарда.

В запросе изменения собственника поля `fio` и `phone` необязательны, но хотя бы одно нужно указать. При смене телефона прежний текущий телефон становится `phone_prev`. При замене счётчика активная установка аннулируется, затем добавляется новая с увеличенной версией.

Для отсутствующей сущности API возвращает `404` и `{"message":"Not found"}`; для неверного поля или параметра — `400`. Числа проверяются по диапазонам `UInt32` и `UInt64`.

### Пример запроса

```bash
curl -i http://localhost:8081/ping

curl 'http://localhost:8081/realty/1/payments?limit=2'

curl 'http://localhost:8081/realty/1/readings?date_from=2026-10-01&date_to=2026-10-31'
```

Postman-коллекция со всеми эндпоинтами находится в [`api/Energosbyt.postman_collection.json`](api/Energosbyt.postman_collection.json). Порядок импорта и примеры PowerShell описаны в [`api/README.md`](api/README.md).

### Примеры SQL для SCD

Ниже приведены действия через HTTP, соответствующие SQL-проверки и ожидаемые результаты.
Примеры используют тестовые данные, созданные генератором; PATCH и POST изменяют эти данные.
Идентификаторы и прежнее ФИО в примерах соответствуют состоянию после первой загрузки. SQL выполняется в базе `energosbyt`.

Команда для подключения к ClickHouse:

```bash
docker compose --env-file .env.local exec energosbyt_ch1 sh -c 'clickhouse-client --port "$CLICKHOUSE_PORT" --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" --database "$CLICKHOUSE_DATABASE"'
```

**SCD 1 — ФИО.** При передаче `PATCH /users/1` с `{"fio":"Петрова Анна Сергеевна"}` сервис синхронно меняет ФИО во всех доступных версиях собственника и добавляет актуальное состояние новой строкой. Последующий `GET /users/1` возвращает новое ФИО. Версионная колонка `updated_at` не меняется мутацией: для неё вычисляется новая версия при вставке.

SQL изменения ФИО, используемый сервисом, с подставленными значениями:

```sql
ALTER TABLE dim_users ON CLUSTER energosbyt UPDATE fio='Петрова Анна Сергеевна'
WHERE id=1 SETTINGS mutations_sync=2;
```

После завершения HTTP-запроса новая версия содержит новое ФИО; проверка без `FINAL` подтверждает, что прежнее ФИО отсутствует во всех доступных строках собственника:

```sql
SELECT id, fio FROM dim_users_dist WHERE id=1;
SELECT count() FROM dim_users_dist WHERE id=1 AND fio='Собственник 1'; -- 0
```

**SCD 3 — телефон.** Рассмотрим два последовательных запроса `PATCH /users/1`: сначала с `{"phone":"+79111111111"}`, затем с `{"phone":"+79222222222"}`. При каждом изменении сервис читает актуальную строку через `FINAL`, переносит её `phone` в `phone_prev` и вставляет новую строку с более поздним `updated_at`, сохраняя исходный `created_at`. При повторной передаче того же телефона `phone_prev` не меняется.

```sql
SELECT id, phone, phone_prev FROM dim_users_dist FINAL WHERE id=1;
-- phone = +79222222222, phone_prev = +79111111111
```

**SCD 2 — тариф.** Границы интервалов полуоткрытые: `valid_from <= date < valid_to`.

Запросы `GET /tariffs?date=2026-10-31` и `GET /tariffs?date=2026-11-01` возвращают разные версии: дневная цена меняется с 620 на 700 копеек, ночная — с 310 на 350. Версии уже включены в генератор. SQL ниже показывает сохранённые интервалы одного тарифа, включая закрытые; открытый интервал заканчивается `2099-01-01 00:00:00`.

```sql
SELECT id, price_day_kwph, price_night_kwph, valid_from, valid_to
FROM dim_tariffs_dist FINAL WHERE id=1 ORDER BY valid_from;
```

Сумма исторического счёта проверяется по тарифу, действовавшему в дату выставления:

```sql
SELECT i.created_at, i.price,
       i.day_kw*t.price_day_kwph + i.night_kw*t.price_night_kwph AS recalculated
FROM fact_invoice_dist i
GLOBAL INNER JOIN (SELECT * FROM dim_tariffs_dist FINAL) t ON i.tariff_id=t.id
WHERE i.realty_id=1 AND i.created_at>=t.valid_from AND i.created_at<t.valid_to
ORDER BY i.created_at;
```

Для сгенерированных счетов `recalculated` совпадает с сохранённым `price`. JOIN выбирает тариф по дате исходного счёта, поэтому новый тариф не меняет цену старого месяца. Это проверочный пересчёт: запрос не обновляет строки `fact_invoice`.

**Корректировка показаний.** Запрос с `FINAL` возвращает последнюю версию за дату:

Повторное сообщение в топике того же шарда содержит тот же объект и дату, исправленное значение и более поздний `created_at`. GET за эту дату и запрос с `FINAL` выбирают исправленное значение.

```sql
SELECT * FROM fact_meter_readings_dist FINAL
WHERE realty_id=1 AND reading_date='2026-10-01';
```

**Замена счётчика.** После установки нового счётчика активной остаётся одна запись:

При передаче `POST /realty/1/gauges` с `{"gauge_id":1100}` сервис одним INSERT добавляет отмену прежней установки со `sign=-1`, исходными ключом, `created_at` и `version`, затем новую установку со `sign=1` и увеличенной версией. При отсутствии активной установки первая версия равна 1.

```sql
SELECT * FROM fact_gauge_bindings_dist FINAL WHERE realty_id=1;
```

В результате остаётся строка `gauge_id=1100`, `sign=1`. Для объекта №1 после первой загрузки данных новая версия равна 3: замена версии 2 уже сгенерирована. После повторных установок версия будет выше. Исходная установка и её отмена схлопываются; отдельной строки `sign=-1` после `FINAL` не требуется.

**Удаление ошибочной строки.** Пример использует отдельную тестовую запись и синхронную мутацию.

В примере используется `id=90000`, отсутствующий в данных генератора. Если такая запись уже существует, для примера потребуется другой свободный идентификатор. Сначала добавим запись с лишним нулём в площади и прочитаем её, затем удалим строку:

```sql
INSERT INTO dim_realty_dist VALUES (90000,'Ошибочная запись',5000,'nrcp','',0,1,1,now());
SELECT id, square FROM dim_realty_dist WHERE id=90000; -- square = 5000
ALTER TABLE dim_realty ON CLUSTER energosbyt DELETE WHERE id=90000 SETTINGS mutations_sync=2;
SELECT count() FROM dim_realty_dist WHERE id=90000; -- 0
```

`mutations_sync=2` ожидает завершения мутации, поэтому нулевое количество строк можно проверять сразу после DELETE.

## Запуск

Необходимы Docker Engine или Docker Desktop с Docker Compose 2.20 или новее и GNU Make. Java и Maven на хосте устанавливать не нужно: приложение и команды работы с данными запускаются в контейнерах. В Windows команды Makefile выполняются из WSL с доступом к Docker Desktop. Для проекта на диске Windows Make использует `docker.exe`, чтобы напрямую монтировать `volume/`. При очистке на NTFS брокер останавливается, после чего удаляется его журнал вместе со смещениями. Эта процедура рассчитана на выделенный брокер проекта.

`docker-compose.yml` подключает определения сервисов из `compose.services.yml` через `include` и загружает `.env.local` для подстановки переменных. Поэтому команды `docker compose logs` и `docker compose down` работают без дополнительного `--env-file`; настройки по-прежнему хранятся только в `.env.local`.

Запускайте команды в корне проекта:

```bash
make run
make setup
make streamer-start
curl -i http://localhost:8081/ping
make services
```

| Команда | Назначение |
| --- | --- |
| `make run` | Собрать приложение и запустить ClickHouse и API, дождаться готовности |
| `make stop` | Остановить контейнеры; локальное хранилище `volume/` сохраняется |
| `make gen` | Создать CSV в `data/` |
| `make load` | Загрузить CSV в пустые таблицы |
| `make setup` | Создать схему ClickHouse, топики Kafka и таблицы с материализованными представлениями для чтения из Kafka, затем сгенерировать и загрузить CSV |
| `make teardown` | Остановить продюсер, удалить учебную базу кластера, группы потребителей и топики |
| `make schema` / `make kafka-schema` | Создать реплицируемые таблицы и обёртки / подключить Kafka на первых репликах |
| `make streamer-start` / `make streamer-stop` | Запустить фоновую публикацию / остановить её |
| `make test` | Собрать Java-образ и выполнить модульные тесты Maven |

`make teardown` удаляет учебные таблицы ClickHouse, но сохраняет файлы CSV и папку хранилища. После очистки повторите `make setup`. Загрузчик заранее проверяет CSV и состояние таблиц; если таблицы непустые, загрузка прекращается до первого `INSERT`, чтобы предотвратить дубли.

Загрузка выполняется через HTTP с `INSERT INTO <таблица> FORMAT CSV`: Java-клиент передаёт файл потоком без загрузки целого датасета в память. Для CSV и изменений через Java API подтверждение INSERT ожидает обе реплики соответствующего шарда. Следующее чтение может попасть на любую из них. Представления Kafka используют обычную асинхронную репликацию, поэтому поток продолжает поступать при остановке второй реплики. После частично выполненной загрузки сначала требуется `make teardown`, затем `make setup`. Повторный `load` не продолжает частичную загрузку автоматически; иначе в таблице установок могли бы повториться отменяющие строки.

### Поток, репликация и мониторинг

При повторном запуске после `make teardown` команда `make setup` завершилась за 46,7 с и загрузила 36 000 счетов. Полная публикация заняла 31,1 с. После `make streamer-stop` команда `docker compose exec energosbyt_kafka kafka-consumer-groups --bootstrap-server localhost:9092 --all-groups --describe` показала нулевое отставание всех шести групп потребителей Kafka. Продюсер начинает с ноября 2023 года и заканчивает октябрём 2026 года. Для повторной полной публикации выполняется цикл `make teardown` → `make setup`: повторное воспроизведение потока в заполненную базу повторит платежи. Kafka UI доступен на порту 8080, Prometheus на 9090, дашборд «ЭнергоСбыт» в Grafana на 3000. Доступы и внешние порты заданы в `.env.local`.

Следующие запросы выполняются в базе `energosbyt`. После полного прогона первое чтение вернуло по 366 064 строки на ch1 и ch2 (334 объекта), по 364 968 строк на остальных четырёх узлах (по 333 объекта на шард). Второй запрос вернул 8 008 934 000 оплаченных копеек при начислении 8 898 400 000. Для графика используется месяц выставления счёта: платежи привязываются по сроку оплаты, который приходится на следующий месяц.

```sql
SELECT hostName(), count(), uniqExact(realty_id)
FROM clusterAllReplicas('energosbyt', energosbyt.fact_meter_readings) FINAL
GROUP BY hostName() ORDER BY hostName();

SELECT sum(price) AS paid, (SELECT sum(price) FROM fact_invoice_dist) AS charged
FROM fact_payments_dist;

SELECT realty_id, invoice_deadline, count() AS parts
FROM fact_payments_dist GROUP BY realty_id, invoice_deadline HAVING parts > 1 LIMIT 5;
```

Для проверки отказа второй реплики после полного прогона использовалось показание объекта 1 за 31 октября. При остановленной ch2 исправление было доступно в GET с `day_kw=6317`. После запуска ch2 и отправки следующей версии обе реплики вернули `day_kw=6318` и `created_at=2026-10-31 22:00:00`. На шардах 2 и 3 строк для этого объекта нет.

```bash
docker compose stop energosbyt_ch2
publish() {
  docker compose exec -T energosbyt_kafka kafka-console-producer --bootstrap-server localhost:9092 --topic gauges_shard1
}
echo '{"realty_id":1,"user_id":1,"tariff_id":1,"gauge_id":1001,"reading_date":"2026-10-31","day_kw":6317,"night_kw":2745,"created_at":"2026-10-31 21:00:00"}' | publish
curl 'http://localhost:8081/realty/1/readings?date_from=2026-10-31&date_to=2026-10-31'
docker compose up -d --wait energosbyt_ch2
echo '{"realty_id":1,"user_id":1,"tariff_id":1,"gauge_id":1001,"reading_date":"2026-10-31","day_kw":6318,"night_kw":2745,"created_at":"2026-10-31 22:00:00"}' | publish
```

После вычитки второго сообщения результат проверяется по всем репликам.

```sql
SELECT hostName(), day_kw, created_at
FROM clusterAllReplicas('energosbyt', energosbyt.fact_meter_readings) FINAL
WHERE realty_id=1 AND reading_date='2026-10-31' ORDER BY hostName();
```

Prometheus собирает метрики шести узлов ClickHouse, трёх Keeper и экспортера Kafka. Grafana читает бизнес-метрики через Distributed. Для месячного расхода из последних накопительных показаний каждого прибора вычитается последнее значение предыдущего месяца. При замене счётчика отсчёт нового прибора начинается с нуля. На полном наборе панель потребления вернула 36 месяцев, в ноябре 2023 года — 495 000 кВт·ч.

## Конфигурация

`.env.local` — единственный файл настроек проекта. Он хранится в репозитории и содержит учебные значения, не предназначенные для использования с реальными секретами.

| Переменная | Назначение | Значение по умолчанию |
| --- | --- | --- |
| `APP_PORT` | Порт HTTP API | `8081` |
| `CLICKHOUSE_HOST` | Хост ClickHouse для обращений с компьютера | `localhost` |
| `CLICKHOUSE_PORT` | Нативный порт ClickHouse | `9000` |
| `CLICKHOUSE_HTTP_PORT` | HTTP-порт ClickHouse | `8123` |
| `CLICKHOUSE_USER` | Пользователь ClickHouse | `default` |
| `CLICKHOUSE_PASSWORD` | Пароль пользователя ClickHouse | см. `.env.local` |
| `CLICKHOUSE_DATABASE` | База данных | `energosbyt` |
| `CLICKHOUSE_IMAGE` | Образ ClickHouse | `clickhouse/clickhouse-server:26.7` |
| `MAVEN_IMAGE` | Образ для сборки и тестов | `maven:3.9.11-eclipse-temurin-21` |
| `JAVA_IMAGE` | Образ Java runtime | `eclipse-temurin:21-jre` |
| `TZ` | Часовой пояс контейнеров | `UTC` |

Из контейнера приложения ClickHouse доступен по сетевому имени `ch1`. Данные ClickHouse хранятся в `volume/`; CSV-датасеты — в `data/`. Эти каталоги исключены из Git.

## Структура проекта

```text
api/
  Energosbyt.postman_collection.json  # Запросы API и примеры ответов
  README.md                          # Инструкция по работе с коллекцией
infra/
  grafana/                           # Источники данных и дашборд ЭнергоСбыта
  prometheus.yml                     # Цели сбора метрик
  keeper.xml                         # Кворум Keeper
  remote-servers.xml                 # Топология и макросы узлов
  ports.xml                          # Порты и часовой пояс ClickHouse
src/main/java/ru/energosbyt/
  Application.java                   # Точка входа приложения и CLI-команд
  ApiController.java                 # HTTP-эндпоинты
  ApiErrors.java                     # Обработка ошибок и JSON-ответы
  ApiException.java                  # Ожидаемые ошибки API
  ClickHouse.java                    # HTTP-клиент базы данных
  DataGenerator.java                 # Генерация тестовых данных в CSV
  Streamer.java                      # Публикация двух потоков в Kafka
  DataTools.java                     # Создание схемы, загрузка и очистка данных
  EnergosbytService.java             # Сценарии работы с данными и SCD
  Input.java                         # Проверка входных данных
src/main/resources/
  kafka.sql                          # Локальные Kafka-таблицы и представления
  schema.sql                         # Определения базы и таблиц
src/test/java/ru/energosbyt/
  DataGeneratorTest.java             # Тесты генератора и расчёта счетов
  InputTest.java                     # Тесты валидации
  LiveScdTest.java                   # Интеграционные тесты API и SCD
  TariffTest.java                    # Ошибки дат и отсутствие версии тарифа
Dockerfile                           # Сборка Java-приложения в образ
docker-compose.yml                   # Подключение сервисов и файла настроек
compose.services.yml                 # Приложение и ClickHouse
Makefile                             # Команды управления проектом
pom.xml                              # Зависимости и настройки сборки Maven
```

Java-классы и методы документируются русскоязычными комментариями Javadoc. Названия полей API, переменных окружения, таблиц и колонок сохраняются в написании, заданном контрактом.

## Тестирование

Модульные тесты запускаются при сборке приложения (`make run` или `make test`). `InputTest` проверяет валидацию чисел, идентификаторов, дат и пагинации. `DataGeneratorTest` проверяет воспроизводимость CSV, сроки оплаты счетов и замену счётчика.

`LiveScdTest` проверяет интеграцию с настоящим ClickHouse и API: объёмы загруженных данных, расчёты счетов, работу SCD и ответы на корректные и ошибочные запросы. Для его запуска API и ClickHouse должны быть запущены, а продюсер должен завершить полный период и Kafka-группы вычитать сообщения. Тест включает собственный набор записей с идентификаторами `90001` и `90002` и удаляет его после проверки.

```bash
docker build --target build \
  --build-arg MAVEN_IMAGE=maven:3.9.11-eclipse-temurin-21 \
  --build-arg JAVA_IMAGE=eclipse-temurin:21-jre \
  -t abds-lab-checks:local .

docker run --rm --network abds-lab_default --env-file .env.local \
  -e CLICKHOUSE_HOST=ch1 \
  -e LAB_INTEGRATION_TEST=true \
  -e APP_BASE_URL=http://app:8081 \
  abds-lab-checks:local mvn -B -ntp -Dtest=LiveScdTest test
```

Если в `.env.local` изменён `APP_PORT`, укажите соответствующий порт в `APP_BASE_URL`. Для ручной проверки API также можно импортировать коллекцию Postman.

## Материалы курса

- [Условие лабораторной работы №2](https://github.com/sitnikovik/abds/blob/master/lab/02/README.md)
- [Условие лабораторной работы №1](https://github.com/sitnikovik/abds/blob/master/lab/01/README.md)
- [Шаблон репозитория и правила контрибьюции](https://github.com/sitnikovik/abds-template)
- [Документация курса ABDS](https://github.com/sitnikovik/abds)
