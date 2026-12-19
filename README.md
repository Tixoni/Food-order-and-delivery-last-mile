# Распределённая система курьерской доставки «Последняя миля»

Учебная практика, РТУ МИРЭА (ИИТ, кафедра ИиППО), база практики — ООО «БФТ», тема № 37 «Курьерская доставка „последней мили“».

## Назначение и структура веток

Репозиторий содержит распределённую сервисную платформу курьерской доставки готовой еды, автономный планировщик пакетной доставки с временными окнами (PDPTW), обратно совместимую физическую модель данных PostgreSQL 16 / PostGIS 3.4 и две взаимозаменяемые реализации ключевых сервисов `delivery` и `payment`:

| Ветка | Назначение | Сервисы `delivery` и `payment` |
| --- | --- | --- |
| `main` | Базовая платформа целиком, миграции, генератор эталонного набора, документация | TypeScript / NestJS |
| `impl/python` | Процедурная реализация (0 классов, 4 522 SLOC, 72 модульных + 22 БД-теста, `ruff: 0`) | Python 3.12 (`psycopg`, WSGI Waitress, `heapq`) |
| `impl/java` | Объектно-ориентированная реализация (186 типов, 7 048 SLOC, 38 тестов JUnit 5) | Java 21 LTS (Maven, `Strategy`, `Decorator`, `sealed`) |

В ветках `impl/python` и `impl/java` подменяются только секции `build`/`image` сервисов `delivery` и `payment` в `infra/compose/docker-compose.yml`; остальные сервисы (`gateway`, `catalog`, `order`, `web`), схемы БД и внешний контракт остаются неизменными.

## Архитектура

Сервисная архитектура укрупнённой гранулярности (*service-based architecture*) с событийно-ориентированным ядром и принципом *Database per Service*:

| Компонент | Порт | Ответственность | База данных |
| --- | :-: | --- | --- |
| `proxy` (Nginx + React SPA/PWA) | `13080` | Единая точка входа, раздача клиентского SPA/PWA, балансировка реплик BFF и `catalog` | — |
| `gateway` (×2 реплики) | `3000` | GraphQL BFF, подписки WebSocket, `rate-limit`, проверка JWT (Keycloak) | — |
| `catalog` (×2 реплики) | `3001` | Рестораны, меню, модификаторы, стоп-листы, полигоны зон доставки | `catalog_db` (PostGIS) |
| `order` | `3002` | Корзина, заказ, конечный автомат статусов, оркестратор саги, персистентные таймеры | `order_db` (PostgreSQL) |
| `payment` | `3003` | 8 маршрутов (включая `/metrics`), холд/списание/отмена/возврат, `Idempotency-Key`, `PaymentReconciler` | `payment_db` (PostgreSQL) |
| `delivery` | `3004` | 15 маршрутов, смены, подбор курьеров (GiST + OSRM), офферы 90 с, трекинг, планировщик PDPTW | `delivery_db` (PostGIS + `007`) |

Инфраструктурный слой основных профилей (`core`, `auth`, `apps`, `geo`, итого **15 контейнеров**): PostgreSQL 16 + PostGIS 3.4, Apache Kafka (`order/payment/delivery/catalog.events`, `*.dlq`), Redis (кэш и Pub/Sub геопозиций), Keycloak (OIDC/JWT, 6 ролей), Mailpit (SMTP-перехватчик писем подтверждения в dev), OSRM (дорожный граф Москвы) и выделенный эмулятор платёжного провайдера (`infra/provider-emulator`). Дополнительно описан профиль наблюдаемости `observability` (4 контейнера: Loki, Alloy, Grafana, Jaeger).

## Планировщик пакетной доставки PDPTW и эталон Москвы

- Генератор эталонного набора района Китай-города: `data/make_sample.py` (`seed = 37`) → `data/moscow_sample.json` (145 узлов, 457 направленных рёбер, 25 односторонних улиц, 6 курьеров, 20 заказов).
- Четырёхэтапный детерминированный конвейер: кратчайшие пути по алгоритму Дейкстры (`O(P·(V+E) log V)`), распределение по правилу EDF, построение маршрута ближайшим соседом Соломона (`O(n²)`) и локальное улучшение `2-opt` с полной проверкой ограничений (`O(n³)` за проход).
- Идентичный результат в `impl/python` и `impl/java`: **18/20 заказов** без опозданий (17 в пакетных рейсах), сокращение пробега на **6,2 %** (`71,45 → 67,05 км`), точная диагностика граничных отказов (`Z19` — недостижим, `Z20` — перегруз); медианное время — **21,5 мс** (Python) и **6,6 мс** (прогретая JVM Java 21).

## Физическая модель данных (`007_last_mile.sql`)

Обратно совместимая повторяемая миграция `db/migrations/007_last_mile.sql` расширяет `delivery_db` таблицами `vehicle_types`, `zones` (`GEOGRAPHY(Polygon, 4326)`, индекс GiST), `courier_zones`, `routes` (частичный уникальный индекс одного `ACTIVE`-маршрута), `route_stops` (откладываемый триггер `DEFERRABLE INITIALLY IMMEDIATE` для порядка `PICKUP` раньше `DROPOFF`) и полями окна/размера заказа в `deliveries`. Повторяемость и 24 проверки ограничений (M1–M3, N1–N13, P1–P8) проверяются скриптом `db/check_migration.py` и тестами `apps/delivery/tests/test_migration.py`.

## Структура репозитория

```text
apps/         доменные сервисы (catalog, order, payment, delivery), gateway и веб-приложение web
packages/     общие контракты, утилиты и тестовые помощники (ветка main)
data/         генератор make_sample.py и эталонный граф Москвы moscow_sample.json
db/           миграция 007_last_mile.sql и скрипт проверки ограничений check_migration.py
infra/        Docker Compose (15 + 4 контейнера), миграции 001–006, provider-emulator, e2e-проверки
docs/         записи архитектурных решений (docs/adr/) и исходники диаграмм (docs/diagrams/)
```

## Быстрый запуск и проверка

```bash
# 1. Базовая инфраструктура, миграции и тестовые данные
npm run env:up
npm run db:migrate
npm run db:seed

# 2. Полный стенд основных профилей (15 контейнеров, http://localhost:13080)
docker compose -f infra/compose/docker-compose.yml --profile apps --profile geo up -d --build

# 3. Автотесты по веткам:
# main:        npm test
# impl/python: pytest (72 модульных + 22 БД-теста), ruff check .
# impl/java:   mvn -B test (38 тестов JUnit 5)
# Сквозная проверка стенда (17/17): node infra/verification/delivery-e2e.mjs
```
