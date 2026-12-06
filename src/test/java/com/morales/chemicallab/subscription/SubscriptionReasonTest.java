package com.morales.chemicallab.subscription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** El texto de la suscripción nunca supera los 60 caracteres que admite Mercado Pago, al crear y al buscar. */
class SubscriptionReasonTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID REF = UUID.fromString("11111111-2222-3333-4444-555555555555");

    private HttpServer server;
    private final List<String> created = new ArrayList<>();
    private String lastQuery;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(exchange.getRequestMethod()) && "/preapproval".equals(path)) {
                JsonNode command = JSON.readTree(exchange.getRequestBody().readAllBytes());
                String reason = command.path("reason").asText();
                if (reason.length() > 60) {
                    reply(exchange, 400, "{\"message\":\"reason has more than 60 characters\",\"error\":\"bad_request\",\"status\":400,\"cause\":[]}");
                    return;
                }
                created.add(reason);
                reply(exchange, 201, "{\"id\":\"pre1\",\"reason\":" + JSON.writeValueAsString(reason) + "}");
            } else if ("/preapproval/search".equals(path)) {
                lastQuery = URLDecoder.decode(exchange.getRequestURI().getRawQuery().replaceAll(".*q=", ""), StandardCharsets.UTF_8);
                String hit = created.contains(lastQuery) ? "{\"id\":\"pre1\",\"external_reference\":\"" + REF + "\"}" : "";
                reply(exchange, 200, "{\"results\":[" + hit + "]}");
            } else {
                reply(exchange, 404, "{}");
            }
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private static void reply(HttpExchange exchange, int status, String body) throws java.io.IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private MercadoPagoSubscriptions provider() {
        var settings = new SubscriptionSettings();
        settings.setMode(SubscriptionSettings.Mode.LOCAL_TEST);
        settings.setLocalApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        settings.setReturnUrl(URI.create("https://chemicallab.example/suscripcion-institucional"));
        return new MercadoPagoSubscriptions(settings, JSON);
    }

    @Test
    void reasonKeepsTheFullUuidAndNeverExceedsTheLimit() {
        for (int i = 0; i < 200; i++) {
            String reason = MercadoPagoSubscriptions.reason(UUID.randomUUID());
            assertThat(reason).hasSizeLessThanOrEqualTo(MercadoPagoSubscriptions.REASON_MAX).startsWith("ChemicalLab ");
        }
        assertThat(MercadoPagoSubscriptions.reason(REF)).isEqualTo("ChemicalLab " + REF).hasSize(48);
    }

    @Test
    void theSimulatorRejectsTheOldTextAndAcceptsTheNewOne() {
        // El texto anterior (nombre del plan + UUID) medía 62 caracteres: el simulador lo rechaza como lo hace Mercado Pago.
        String old = "ChemicalLab Institucional " + REF;
        assertThat(old).hasSize(62);
        var provider = provider();

        var created = provider.create(REF, 7, new BigDecimal("99.00"), "PEN", null, "comprador@example.com");
        assertThat(created.path("id").asText()).isEqualTo("pre1");
        assertThat(this.created).containsExactly(MercadoPagoSubscriptions.reason(REF));
    }

    @Test
    void searchUsesTheSameTextAsCreationAndFindsTheSubscription() {
        var provider = provider();
        assertThat(provider.find(REF)).isEmpty();
        provider.create(REF, 7, new BigDecimal("99.00"), "PEN", null, "comprador@example.com");
        assertThat(provider.find(REF)).containsExactly("pre1");
        assertThat(lastQuery).isEqualTo(MercadoPagoSubscriptions.reason(REF));
    }

    @Test
    void anOverlongReasonWouldBeRejectedByTheSimulator() throws Exception {
        // Comprobación del propio simulador: un texto de 62 caracteres devuelve 400 con el mensaje de Mercado Pago.
        var request = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/preapproval"))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"reason\":\"" + "x".repeat(62) + "\"}")).build();
        var response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("reason has more than 60 characters");
    }
}
