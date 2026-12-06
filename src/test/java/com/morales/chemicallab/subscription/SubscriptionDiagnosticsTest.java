package com.morales.chemicallab.subscription;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.morales.chemicallab.subscription.SubscriptionLedger.Contract;
import com.morales.chemicallab.subscription.SubscriptionLedger.Plan;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** El motivo de un fallo de verificación queda en el log (paso y condición) sin token, correo ni cuerpos. */
class SubscriptionDiagnosticsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "TEST-0000000000000000-secret-token-value";
    private static final String SECRET = "webhook-secret-0123456789";
    private static final String EMAIL = "comprador.prueba@example.com";
    private static final long SELLER = 3904722745L;
    private static final long APP = 3440944428713962L;
    private static final long BUYER = 3909895572L;
    private static final UUID REF = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final Plan PLAN = new Plan(1, "Plan", "PEN", new BigDecimal("99.00"), 200, 1L);

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger[] loggers = {
            (Logger) LoggerFactory.getLogger(MercadoPagoSubscriptions.class),
            (Logger) LoggerFactory.getLogger(SubscriptionWorkflow.class)};
    private HttpServer server;
    private int status = 200;
    private String responseBody = "{}";
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        logs.start();
        for (Logger logger : loggers) { logger.setLevel(Level.DEBUG); logger.addAppender(logs); }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        for (Logger logger : loggers) logger.detachAppender(logs);
    }

    private SubscriptionSettings settings() {
        var settings = new SubscriptionSettings();
        settings.setMode(SubscriptionSettings.Mode.LOCAL_TEST);
        settings.setLocalApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        settings.setToken(TOKEN);
        settings.setWebhookSecret(SECRET);
        settings.setSellerId(SELLER);
        settings.setApplicationId(APP);
        settings.setBuyerId(BUYER);
        settings.setReturnUrl(URI.create("https://chemicallab.example/suscripcion-institucional"));
        return settings;
    }

    /** Para el workflow el proveedor es un mock: se usa el modo de pruebas real para que el enlace de checkout sea el de Mercado Pago. */
    private SubscriptionSettings workflowSettings() {
        var settings = settings();
        settings.setMode(SubscriptionSettings.Mode.MERCADO_PAGO_TEST);
        return settings;
    }

    private String logText() {
        var text = new StringBuilder();
        for (ILoggingEvent event : logs.list) text.append(event.getFormattedMessage()).append('\n');
        return text.toString();
    }

    @Test
    void httpErrorLogsOnlyBoundedFieldsAndNeverSecrets() {
        status = 400;
        responseBody = "{\"error\":\"bad_request\",\"message\":\"payer_email " + EMAIL + " token " + TOKEN
                + " is invalid\",\"cause\":[{\"code\":\"invalid_payer\",\"description\":\"full body " + EMAIL
                + "\"}],\"payer_email\":\"" + EMAIL + "\"}";
        var provider = new MercadoPagoSubscriptions(settings(), JSON);

        var thrown = org.junit.jupiter.api.Assertions.assertThrows(MercadoPagoSubscriptions.Unverified.class,
                () -> provider.subscription("ABC123456"));

        assertThat(thrown.reason()).isEqualTo("http_status");
        String text = logText();
        assertThat(text).contains("method=GET", "path=/preapproval/{id}", "http=400", "error=bad_request",
                "message=payer_email [email] token [token] is invalid", "cause=[invalid_payer]");
        assertThat(text).doesNotContain(TOKEN).doesNotContain(EMAIL).doesNotContain(SECRET)
                .doesNotContain("ABC123456").doesNotContain("full body");
        assertThat(logs.list).allMatch(event -> event.getLevel() == Level.WARN);
    }

    @Test
    void longErrorFieldsAreTruncatedAndPathLosesQuery() {
        status = 500;
        responseBody = "{\"message\":\"" + "x".repeat(2000) + "\"}";
        var provider = new MercadoPagoSubscriptions(settings(), JSON);

        org.junit.jupiter.api.Assertions.assertThrows(MercadoPagoSubscriptions.Unverified.class,
                () -> provider.invoices("preapproval_id", "ABC123456", 0));

        String text = logText();
        assertThat(text).contains("path=/authorized_payments/search", "http=500").doesNotContain("preapproval_id")
                .doesNotContain("ABC123456");
        assertThat(text.length()).isLessThan(400);
    }

    @Test
    void unreachableProviderLogsTheExceptionClass() {
        server.stop(0);
        var provider = new MercadoPagoSubscriptions(settings(), JSON);

        var thrown = org.junit.jupiter.api.Assertions.assertThrows(MercadoPagoSubscriptions.Unverified.class, provider::me);

        assertThat(thrown.reason()).isEqualTo("io_error");
        assertThat(logText()).contains("method=GET", "path=/users/me", "http=-", "exception=ConnectException");
        assertThat(logText()).doesNotContain(TOKEN);
    }

    @Test
    void sellerConditionsStayStrict() throws Exception {
        var provider = new MercadoPagoSubscriptions(settings(), JSON);
        String ok = "{\"id\":" + SELLER + ",\"site_id\":\"MPE\",\"tags\":[\"test_user\"]}";
        assertThat(provider.sellerMatches(JSON.readTree(ok))).isTrue();
        assertThat(provider.sellerMatches(JSON.readTree(ok.replace("MPE", "MLA")))).isFalse();
        assertThat(provider.sellerMatches(JSON.readTree(ok.replace("test_user", "normal")))).isFalse();
        assertThat(provider.sellerMatches(JSON.readTree(ok.replace(String.valueOf(SELLER), "1")))).isFalse();
    }

    // ---- SubscriptionWorkflow: paso y condición ----

    private static ObjectNode remote(String id, Consumer<ObjectNode> change) {
        var node = JSON.createObjectNode();
        node.put("id", id).put("status", "pending").put("external_reference", REF.toString())
                .put("collector_id", SELLER).put("application_id", APP).put("payer_id", BUYER)
                .put("init_point", "https://www.mercadopago.com.pe/subscriptions/checkout")
                .put("last_modified", "2026-12-06T10:00:00.000-04:00");
        node.putObject("auto_recurring").put("frequency", 1).put("frequency_type", "months")
                .put("currency_id", "PEN").put("transaction_amount", 99.00);
        change.accept(node);
        return node;
    }

    private Contract contract() {
        return new Contract(REF, 7, 9, 1, "MERCADO_PAGO_TEST", null, "PENDING", null, null, null, 0, PLAN, null, null, null, false);
    }

    private String failedCondition(Consumer<ObjectNode> change) {
        var settings = workflowSettings();
        var ledger = mock(SubscriptionLedger.class);
        var provider = mock(MercadoPagoSubscriptions.class);
        when(ledger.payerEmail(anyLong())).thenReturn(EMAIL);
        when(ledger.reserve(anyLong(), anyLong())).thenReturn(contract());
        when(ledger.claimCreation(any())).thenReturn(true);
        when(provider.create(any(), anyLong(), any(), any(), any(), any())).thenReturn(remote("ABC123", n -> {}));
        when(provider.subscription("ABC123")).thenReturn(remote("ABC123", change));
        new SubscriptionWorkflow(settings, ledger, provider).checkout(7, 9);
        verify(ledger).audit(eq(7L), eq(9L), eq(REF), eq("CHECKOUT_UNCERTAIN"), any());
        return logText();
    }

    @Test
    void applicationMismatchIsNamedWithoutValuesOrEmail() {
        String text = failedCondition(n -> n.put("application_id", 7077736925868948L));
        assertThat(text).contains("step=observe", "condition=application_id", "ref=" + REF);
        assertThat(text).doesNotContain(EMAIL).doesNotContain(TOKEN).doesNotContain("7077736925868948")
                .doesNotContain(String.valueOf(APP));
    }

    @Test
    void eachConditionIsNamedWithoutRelaxingAny() {
        assertThat(failedCondition(n -> n.put("collector_id", 1))).contains("condition=collector_id");
        logs.list.clear();
        assertThat(failedCondition(n -> n.put("external_reference", "otra"))).contains("condition=external_reference");
        logs.list.clear();
        assertThat(failedCondition(n -> n.put("live_mode", true))).contains("condition=live_mode");
        logs.list.clear();
        assertThat(failedCondition(n -> n.put("payer_id", 5))).contains("condition=payer");
        logs.list.clear();
        assertThat(failedCondition(n -> ((ObjectNode) n.get("auto_recurring")).put("currency_id", "USD"))).contains("condition=currency");
        logs.list.clear();
        assertThat(failedCondition(n -> ((ObjectNode) n.get("auto_recurring")).put("transaction_amount", 1))).contains("condition=amount");
        logs.list.clear();
        assertThat(failedCondition(n -> ((ObjectNode) n.get("auto_recurring")).putObject("free_trial"))).contains("condition=free_trial");
        logs.list.clear();
        assertThat(failedCondition(n -> n.put("preapproval_plan_id", "plan1"))).contains("condition=preapproval_plan_id");
        logs.list.clear();
        assertThat(failedCondition(n -> n.remove("last_modified"))).contains("condition=last_modified");
        logs.list.clear();
        assertThat(failedCondition(n -> n.put("init_point", "https://evil.example/checkout"))).contains("condition=checkout_link");
    }

    @Test
    void sellerAndCreationStepsAreNamed() {
        var ledger = mock(SubscriptionLedger.class);
        var provider = mock(MercadoPagoSubscriptions.class);
        when(ledger.payerEmail(anyLong())).thenReturn(EMAIL);
        when(ledger.reserve(anyLong(), anyLong())).thenReturn(contract());
        doThrow(new MercadoPagoSubscriptions.Unverified("seller_id")).when(provider).verifySeller();
        new SubscriptionWorkflow(workflowSettings(), ledger, provider).checkout(7, 9);
        assertThat(logText()).contains("step=verify_seller", "condition=seller_id");
        verify(ledger, never()).claimCreation(any());

        logs.list.clear();
        var ledger2 = mock(SubscriptionLedger.class);
        var provider2 = mock(MercadoPagoSubscriptions.class);
        when(ledger2.payerEmail(anyLong())).thenReturn(EMAIL);
        when(ledger2.reserve(anyLong(), anyLong())).thenReturn(contract());
        when(ledger2.claimCreation(any())).thenReturn(true);
        when(provider2.create(any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(new MercadoPagoSubscriptions.Unverified("http_status"));
        new SubscriptionWorkflow(workflowSettings(), ledger2, provider2).checkout(7, 9);
        assertThat(logText()).contains("step=create", "condition=http_status").doesNotContain(EMAIL);
    }

    @Test
    void deferredFirstChargeAsFreeTrialPassesOnlyWithFirstChargeAt() {
        var first = OffsetDateTime.now().plusDays(30);
        Consumer<ObjectNode> sandbox = n -> {
            ((ObjectNode) n.get("auto_recurring")).put("start_date", MercadoPagoSubscriptions.startDate(first))
                    .putObject("free_trial").put("frequency", 31).put("frequency_type", "days");
        };
        for (boolean deferred : new boolean[] {true, false}) {
            logs.list.clear();
            var ledger = mock(SubscriptionLedger.class);
            var provider = mock(MercadoPagoSubscriptions.class);
            var contract = new Contract(REF, 7, 9, 1, "MERCADO_PAGO_TEST", null, "PENDING", null, null, null, 0, PLAN,
                    deferred ? first : null, null, null, false);
            when(ledger.payerEmail(anyLong())).thenReturn(EMAIL);
            when(ledger.reserve(anyLong(), anyLong())).thenReturn(contract);
            when(ledger.claimCreation(any())).thenReturn(true);
            when(provider.create(any(), anyLong(), any(), any(), any(), any())).thenReturn(remote("ABC123", n -> {}));
            when(provider.subscription("ABC123")).thenReturn(remote("ABC123", sandbox));
            new SubscriptionWorkflow(workflowSettings(), ledger, provider).checkout(7, 9);
            if (deferred) {
                verify(ledger, never()).audit(anyLong(), any(), any(), eq("CHECKOUT_UNCERTAIN"), any());
                assertThat(logText()).doesNotContain("not verified");
            } else {
                assertThat(logText()).contains("condition=free_trial");
            }
        }
    }
}
