package com.example.checkout.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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
