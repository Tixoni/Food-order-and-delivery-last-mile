# Сервис платежей — ООП-реализация на Java 21 (ветка `impl/java`)

Объектно-ориентированная реализация платёжного сервиса `apps/payment` с полным соблюдением контракта `PAYMENT_API` и схемы БД `payment_db`.

## Ключевые ООП-элементы
- Инкапсулированный агрегат `Payment` и объект-значение `Money` (целые копейки).
- Замкнутая иерархия наследования `PaymentOperation` → `AuthorizeOperation` / `CaptureOperation` / `VoidOperation` / `RefundOperation` (полиморфное выполнение операций и правил сверки без ветвлений `if/switch`).
- Порты-интерфейсы `PaymentRepository`, `PaymentProvider`, `MessageBroker` и их реализации (`SqlPaymentRepository`, `YooKassaProvider`, `KafkaMessageBroker`).
- Иерархия исключений `AppException` → `ValidationException` / `UnauthorizedException` / `ConflictException` / `DomainRuleException` / `ExternalServiceException` / `TimeoutAppException` / `CircuitOpenException`.

## Сборка и тесты
```bash
mvn test package
```
