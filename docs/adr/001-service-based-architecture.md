# ADR-001: Сервисная архитектура укрупнённой гранулярности и единые контракты

- **Статус:** Принято
- **Дата:** 2026-09-25

## Контекст

Платформа «Последняя миля» включает веб-приложение (React SPA/PWA), обратный прокси Nginx, API-шлюз BFF (GraphQL + WebSocket), провайдер входа Keycloak (OIDC/JWT, 6 ролей: клиент, менеджер, кухня, курьер, оператор, администратор) и четыре доменных сервиса: `catalog`, `order`, `payment`, `delivery`. По заданию учебной практики требовалось выполнить двукратную взаимозаменяемую реализацию ключевых сервисов `delivery` и `payment` на двух независимых стеках (Python 3.12 в ветке `impl/python` и Java 21 в ветке `impl/java`), не затрагивая остальные сервисы, веб-интерфейсы и инфраструктуру.

## Решение

1. Использовать стиль **сервисной архитектуры укрупнённой гранулярности** (*service-based architecture*) с изоляцией данных *Database per Service* (четыре логические БД `catalog_db`, `order_db`, `payment_db`, `delivery_db` в PostgreSQL 16 / PostGIS 3.4).
2. Зафиксировать неизменный внешний контракт для сервисов `delivery` и `payment`:
   - **`delivery` (порт 3004):** 15 HTTP-маршрутов (включая `/health`, `/ready`, `/metrics`), JSON camelCase, коды ошибок `409`/`422`, топик Kafka `delivery.events` (`CourierAssigned`, `CourierAccepted`, `CourierNotFound`, `OrderPickedUp`, `DeliveryCompleted`), кэш/PubSub Redis (`courier:loc:{id}`, канал `ws:order:{orderId}`), HTTP API маршрутизатора OSRM за размыкателем цепи.
   - **`payment` (порт 3003):** 8 HTTP-маршрутов (`authorize`, `capture`, `void`, `refund`, история по `orderId`, `/health`, `/ready`, `/metrics`), заголовок `Idempotency-Key`, топик Kafka `payment.events` (`PaymentAuthorized`, `PaymentCaptured`, `PaymentVoided`, `PaymentRefunded`, `PaymentFailed`), интеграция с выделенным контейнером `infra/provider-emulator`.
3. Подменять реализации в ветках `impl/python` и `impl/java` исключительно через секции `build`/`image` сервисов `delivery` и `payment` в `infra/compose/docker-compose.yml` при неизменных переменных окружения и сетевых портах.
4. Воспроизвести в обеих реализациях все восемь распределённых паттернов ядра: Orchestrated Saga (холд при оформлении → списание при подтверждении кухни → назначение курьера → вручение; компенсации `void`/`refund` и `/deliveries/release`), Transactional Outbox/Inbox, Idempotency-Key / Optimistic Lock, State Machine с персистентным таймером 90 с, `FOR UPDATE SKIP LOCKED`, Circuit Breaker + фолбэк по гаверсинусу, `PaymentReconciler` и Ports & Adapters.

## Последствия

- Замена реализации `delivery` и `payment` на другой язык выполняется без правок `gateway`, `catalog`, `order` и клиентского приложения `web`.
- Эмулятор платёжного провайдера вынесен из `apps/payment` в `infra/provider-emulator`, чтобы ветки реализации не дублировали имитатор внешнего банка.
- Проверка совместимости сводится к единому сквозному сценарию `infra/verification/delivery-e2e.mjs` (17/17 проверок, задержка координаты курьера ≤ 2 с по PERF-3).
