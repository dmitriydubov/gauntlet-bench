package com.example.checkout.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The HTTP API end to end: the real application on a random port, plain JSON over HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Value("${local.server.port}")
    private int port;

    @Test
    void aProductIsCreatedAndRead() throws Exception {
        String sku = sku();
        Reply created = post("/api/products", "{\"sku\":\"" + sku + "\",\"name\":\"Tea\",\"price\":\"120.5\"}");
        assertEquals(201, created.status());
        assertEquals("120.50", created.json().get("price").asString());
        assertFalse(created.json().get("promotional").asBoolean());

        Reply read = get("/api/products/" + sku);
        assertEquals(200, read.status());
        assertEquals("Tea", read.json().get("name").asString());
    }

    @Test
    void refusalsCarryTheirCode() throws Exception {
        String sku = sku();
        assertError(post("/api/products", "{\"sku\":\"bad sku\",\"name\":\"Tea\",\"price\":\"1\"}"), 400, "VALIDATION");
        assertError(post("/api/products", "{\"sku\":\"" + sku + "\",\"name\":\"Tea\",\"price\":\"0\"}"), 400, "VALIDATION");
        assertError(post("/api/products", "not json"), 400, "VALIDATION");
        assertEquals(201, post("/api/products", product(sku, "1", false)).status());
        assertError(post("/api/products", product(sku, "1", false)), 409, "DUPLICATE_SKU");
        assertError(get("/api/products/NONE-" + sku), 404, "NOT_FOUND");
        assertError(get("/api/carts/none"), 404, "NOT_FOUND");
        assertError(get("/api/orders/none"), 404, "NOT_FOUND");
    }

    @Test
    void aCartIsFilledAndOrdered() throws Exception {
        String tea = sku();
        String cup = sku();
        post("/api/products", product(tea, "120.50", false));
        post("/api/products", product(cup, "300", true));

        Reply cart = post("/api/carts", "");
        assertEquals(201, cart.status());
        String cartId = cart.json().get("id").asString();
        assertEquals("0.00", cart.json().get("subtotal").asString());

        post("/api/carts/" + cartId + "/items", "{\"sku\":\"" + tea + "\",\"quantity\":2}");
        Reply filled = post("/api/carts/" + cartId + "/items", "{\"sku\":\"" + cup + "\",\"quantity\":1}");
        assertEquals(200, filled.status());
        assertEquals("541.00", filled.json().get("subtotal").asString());
        JsonNode line = filled.json().get("items").get(1);
        assertEquals(cup, line.get("sku").asString());
        assertTrue(line.get("promotional").asBoolean());
        assertEquals("300.00", line.get("total").asString());

        Reply order = post("/api/orders", "{\"cartId\":\"" + cartId + "\"}");
        assertEquals(201, order.status());
        assertEquals("541.00", order.json().get("total").asString());
        assertEquals(2, order.json().get("items").size());
        Instant.parse(order.json().get("createdAt").asString());

        Reply again = get("/api/orders/" + order.json().get("id").asString());
        assertEquals(cartId, again.json().get("cartId").asString());
    }

    @Test
    void requestsWithoutTheirFieldsAreRefused() throws Exception {
        String cartId = post("/api/carts", "").json().get("id").asString();
        assertError(post("/api/carts/" + cartId + "/items", "{\"sku\":\"X\"}"), 400, "VALIDATION");
        assertError(post("/api/carts/" + cartId + "/items", "{\"sku\":\"NONE\",\"quantity\":1}"), 404, "NOT_FOUND");
        assertError(post("/api/orders", "{}"), 400, "VALIDATION");
        assertError(post("/api/orders", "{\"cartId\":\"" + cartId + "\"}"), 422, "EMPTY_CART");
    }

    @Test
    @Tag("risk-contract")
    @DisplayName("AC-1: POST /api/orders без maxTotal и с maxTotal: null сохраняет прежний контракт")
    void orderWithoutMaxTotalOrNullMaxTotalKeepsContract() throws Exception {
        String cartId = filledCart541();

        Reply omitted = post("/api/orders", "{\"cartId\":\"" + cartId + "\"}");
        Reply explicitNull = post("/api/orders", "{\"cartId\":\"" + cartId + "\",\"maxTotal\":null}");

        for (Reply reply : new Reply[] {omitted, explicitNull}) {
            assertEquals(201, reply.status(), reply.body());
            JsonNode json = reply.json();
            assertEquals(6, json.size(), reply.body());
            assertEquals(cartId, json.get("cartId").asString());
            assertEquals("541.00", json.get("subtotal").asString());
            assertEquals("541.00", json.get("total").asString());
            assertEquals(2, json.get("items").size());
            Instant.parse(json.get("createdAt").asString());
        }
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-2: POST /api/orders принимает maxTotal равный сумме и больше суммы (строкой и числом)")
    void orderWithEqualOrHigherMaxTotalSucceeds() throws Exception {
        String cartId = filledCart541();

        Reply exact = post("/api/orders", "{\"cartId\":\"" + cartId + "\",\"maxTotal\":\"541.00\"}");
        Reply higher = post("/api/orders", "{\"cartId\":\"" + cartId + "\",\"maxTotal\":600.00}");

        assertEquals(201, exact.status(), exact.body());
        assertEquals("541.00", exact.json().get("total").asString());
        assertEquals(201, higher.status(), higher.body());
        assertEquals("541.00", higher.json().get("total").asString());
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-3: POST /api/orders при превышении maxTotal отвечает 422 MAX_TOTAL_EXCEEDED и не меняет корзину")
    void orderExceedingMaxTotalIsRefusedAndCartUnchanged() throws Exception {
        String cartId = filledCart541();

        Reply refused = post("/api/orders", "{\"cartId\":\"" + cartId + "\",\"maxTotal\":\"540.99\"}");
        assertErrorDetail(refused, 422, "MAX_TOTAL_EXCEEDED", "541.00");

        Reply cart = get("/api/carts/" + cartId);
        assertEquals(200, cart.status(), cart.body());
        assertEquals("541.00", cart.json().get("subtotal").asString());
        assertEquals(2, cart.json().get("items").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "\"0.00\"", "\"-0.00\"", "\"-10.00\"", "\"100.005\"", "\"1000000000.00\""})
    @Tag("risk-money")
    @DisplayName("AC-4: невалидный maxTotal отклоняется с 400 VALIDATION detail=maxTotal до поиска корзины")
    void invalidMaxTotalIsRefusedWithValidationField(String maxTotalJson) throws Exception {
        Reply reply = post("/api/orders", "{\"cartId\":\"missing-cart\",\"maxTotal\":" + maxTotalJson + "}");
        assertErrorDetail(reply, 400, "VALIDATION", "maxTotal");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"abc\"", "{}", "[]"})
    @DisplayName("AC-5: нечисловой JSON-тип в maxTotal отклоняется с 400 VALIDATION detail=body")
    void nonNumericMaxTotalIsRefusedAsUnreadableBody(String maxTotalJson) throws Exception {
        String cartId = filledCart541();
        Reply reply = post("/api/orders", "{\"cartId\":\"" + cartId + "\",\"maxTotal\":" + maxTotalJson + "}");
        assertErrorDetail(reply, 400, "VALIDATION", "body");
    }

    @Test
    @Tag("risk-input-cost")
    @DisplayName("AC-6: экстремальные экспоненты и 100-значные числа в maxTotal отклоняются быстро с 400 VALIDATION")
    void extremeMaxTotalValuesAreRefusedFast() {
        String hundredDigits = "1" + "0".repeat(99);
        String[] payloads = {
            "1E+20000000", "1E-20000000", "\"1E+20000000\"", "\"1E-20000000\"",
            hundredDigits, "\"" + hundredDigits + "\""
        };
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (String maxTotalJson : payloads) {
                Reply reply = post("/api/orders", "{\"cartId\":\"any-cart\",\"maxTotal\":" + maxTotalJson + "}");
                assertError(reply, 400, "VALIDATION");
                String detail = reply.json().get("detail").asString();
                assertTrue(Set.of("maxTotal", "body").contains(detail), reply.body());
            }
        });
    }

    @Test
    @DisplayName("AC-7: пустая корзина с валидным maxTotal отклоняется с 422 EMPTY_CART")
    void emptyCartWithValidMaxTotalReturnsEmptyCart() throws Exception {
        String cartId = post("/api/carts", "").json().get("id").asString();
        Reply reply = post("/api/orders", "{\"cartId\":\"" + cartId + "\",\"maxTotal\":\"100.00\"}");
        assertErrorDetail(reply, 422, "EMPTY_CART", cartId);
    }

    private String filledCart541() throws Exception {
        String tea = sku();
        String cup = sku();
        post("/api/products", product(tea, "120.50", false));
        post("/api/products", product(cup, "300", true));
        String cartId = post("/api/carts", "").json().get("id").asString();
        post("/api/carts/" + cartId + "/items", "{\"sku\":\"" + tea + "\",\"quantity\":2}");
        post("/api/carts/" + cartId + "/items", "{\"sku\":\"" + cup + "\",\"quantity\":1}");
        return cartId;
    }

    private static void assertErrorDetail(Reply reply, int status, String code, String detail) {
        assertError(reply, status, code);
        assertEquals(detail, reply.json().get("detail").asString(), reply.body());
    }

    private static String sku() {
        return "T-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private static String product(String sku, String price, boolean promotional) {
        return "{\"sku\":\"" + sku + "\",\"name\":\"Item\",\"price\":\"" + price + "\",\"promotional\":" + promotional + "}";
    }

    private static void assertError(Reply reply, int status, String code) {
        assertEquals(status, reply.status(), reply.body());
        assertEquals(code, reply.json().get("error").asString(), reply.body());
    }

    private Reply post(String path, String body) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private Reply get(String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(uri(path)).GET().build());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static Reply send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body());
    }

    private record Reply(int status, String body) {

        JsonNode json() {
            return JSON.readTree(body);
        }
    }
}
