# checkout

Учебный сервис оформления заказа: каталог товаров, корзина, заказы. Хранилище — в памяти процесса.

Стек: Java 21, Gradle 8.14 (`./gradlew`), Spring Boot 4.0.7, JUnit 6.

```bash
./gradlew test
./gradlew bootRun
```

## Устройство

Пакеты `com.example.checkout`:

| Пакет | Что | От кого зависит |
|---|---|---|
| `domain` | `Money`, `Product`, `Cart`, `CartLine`, `Order` | ни от кого |
| `application` | сервисы (`CatalogService`, `CartService`, `OrderService`), порты хранилищ, `CheckoutException` | `domain` |
| `adapter.web` | HTTP API, JSON-представления, обработка ошибок | `application`, `domain` |
| `adapter.memory` | хранилища в памяти | `application`, `domain` |
| `config` | сборка приложения: бины сервисов, хранилищ, `Clock` | все остальные |

## Соглашения

- Деньги — `Money`: рубли с копейками, всегда два знака, округление HALF_EVEN. В JSON сумма — строка `"1234.50"`.
- Время — только из бина `Clock` (UTC). Тесты подставляют свой `Clock`.
- Отказ — `CheckoutException`. Клиент получает `{"error": "<КОД>", "detail": "<подробность>"}`:
  400 — `VALIDATION` (`detail` — имя поля), 404 — `NOT_FOUND`, 409 — конфликт, 422 — бизнес-правило.

## API

| Метод и путь | Тело запроса | Ответ |
|---|---|---|
| `POST /api/products` | `{"sku", "name", "price", "promotional"}` | 201, товар; 409 `DUPLICATE_SKU` |
| `GET /api/products/{sku}` | — | 200, товар |
| `POST /api/carts` | — | 201, корзина |
| `POST /api/carts/{cartId}/items` | `{"sku", "quantity"}` | 200, корзина |
| `GET /api/carts/{cartId}` | — | 200, корзина |
| `POST /api/orders` | `{"cartId"}` | 201, заказ; 422 `EMPTY_CART` |
| `GET /api/orders/{orderId}` | — | 200, заказ |

Корзина: `{"id", "items": [{"sku", "name", "price", "quantity", "total", "promotional"}], "subtotal"}`.
Заказ: `{"id", "cartId", "items", "subtotal", "total", "createdAt"}`.

Акционный товар (`promotional: true`) уже продаётся по специальной цене.

Live check of the gauntlet kit 5.2.2: draft PRs 7 and 8 from live/kit-5.2.2, not for merge.
