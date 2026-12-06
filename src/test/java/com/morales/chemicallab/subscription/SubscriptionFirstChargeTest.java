package com.morales.chemicallab.subscription;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Pago preparado en la prueba: nada se cobra antes del fin de la prueba (día calendario en Lima). */
class SubscriptionFirstChargeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-05T10:00:00-05:00");
    private static final OffsetDateTime TRIAL_END = OffsetDateTime.parse("2026-12-20T15:30:00-05:00");

    private static ObjectNode remote(String start) {
        var node = JSON.createObjectNode();
        var recurring = node.putObject("auto_recurring");
        if (start != null) recurring.put("start_date", start);
        return node;
    }

    @Test
    void withoutDeferredChargeEverythingIsAcceptedAsBefore() {
        assertThat(SubscriptionWorkflow.firstChargeRespected(null, "authorized", remote(null), NOW, NOW)).isTrue();
    }

    @Test
    void pendingAuthorizationMustEchoTheRequestedStartDate() {
        String start = MercadoPagoSubscriptions.startDate(TRIAL_END);
        assertThat(start).isEqualTo("2026-12-20T20:30:00.000Z");
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "pending", remote(start), null, NOW)).isTrue();
        // Mercado Pago normaliza la hora pero conserva el día en Lima: se acepta.
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "pending", remote("2026-12-20T05:00:00.000Z"), null, NOW))
                .isTrue();
        // Sin fecha de inicio devuelta o con otro día: se rechaza (no se expone el checkout).
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "pending", remote(null), null, NOW)).isFalse();
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "pending", remote("2026-12-05T15:00:00.000Z"), null, NOW))
                .isFalse();
    }

    @Test
    void anAuthorizedPreparationMustChargeExactlyOnTheTrialEnd() {
        var node = remote(MercadoPagoSubscriptions.startDate(TRIAL_END));
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", node, TRIAL_END, NOW)).isTrue();
        // Un cobro inmediato (antes del fin de la prueba) o desplazado se rechaza.
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", node, NOW.plusHours(1), NOW)).isFalse();
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", node, TRIAL_END.plusDays(3), NOW)).isFalse();
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", node, null, NOW)).isFalse();
        // Con una cuota ya cobrada, el próximo cobro avanza un mes y sigue siendo válido.
        var charged = remote(MercadoPagoSubscriptions.startDate(TRIAL_END));
        charged.putObject("summarized").put("charged_quantity", 1);
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", charged, TRIAL_END.plusMonths(1), NOW)).isTrue();
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", charged, NOW.plusHours(1), NOW)).isFalse();
        // Alcanzada la fecha, el próximo cobro avanza un mes y sigue siendo válido.
        assertThat(SubscriptionWorkflow.firstChargeRespected(TRIAL_END, "authorized", node, TRIAL_END.plusMonths(1),
                TRIAL_END.plusDays(1))).isTrue();
    }

    // ---- Respuestas reales del sandbox: el primer cobro diferido llega como free_trial de N días enteros ----

    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2026-12-06T02:44:22-05:00");

    private static ObjectNode sandbox(String start, String freeTrial) throws Exception {
        var node = (ObjectNode) JSON.readTree("{\"preapproval_plan_id\":null,\"auto_recurring\":{\"frequency\":1,"
                + "\"frequency_type\":\"months\",\"transaction_amount\":99.0,\"currency_id\":\"PEN\",\"start_date\":\"" + start
                + "\",\"has_billing_day\":false,\"free_trial\":" + freeTrial + "}}");
        return node;
    }

    @Test
    void collegeCaseIsAccepted() throws Exception {
        // Pedido 2027-01-06T02:44:08; el proveedor cobra 14 s después (creación + 31 días).
        var first = OffsetDateTime.parse("2027-01-06T02:44:08-05:00");
        var next = OffsetDateTime.parse("2027-01-06T02:44:22-05:00");
        var node = sandbox("2027-01-06T02:44:08-05:00", "{\"frequency\":31,\"frequency_type\":\"days\",\"first_invoice_offset\":31}");
        assertThat(SubscriptionWorkflow.freeTrialAcceptable(first, node.path("auto_recurring"))).isTrue();
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "pending", node, next, CREATED)).isTrue();
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, next, CREATED)).isTrue();
    }

    @Test
    void anotherCalendarDayInLimaIsAcceptedWhenWithinTwentyFourHours() throws Exception {
        // Pedido 2027-01-05T23:15:38; cobro 2 h 32 min después, ya en otro día calendario.
        var first = OffsetDateTime.parse("2027-01-05T23:15:38-05:00");
        var next = OffsetDateTime.parse("2027-01-06T01:47:27-05:00");
        var node = sandbox("2027-01-05T23:15:38-05:00", "{\"frequency\":31,\"frequency_type\":\"days\"}");
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, next, CREATED)).isTrue();
    }

    @Test
    void chargeBeforeTheRequestedInstantOrTooLateIsRejected() throws Exception {
        var first = OffsetDateTime.parse("2027-01-06T02:44:08-05:00");
        var node = sandbox("2027-01-06T02:44:08-05:00", "{\"frequency\":31,\"frequency_type\":\"days\"}");
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, first.minusSeconds(2), CREATED)).isFalse();
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, first.minusHours(2), CREATED)).isFalse();
        // Mercado Pago devuelve segundos enteros: hasta 1 s menos que un instante con fracciones sigue siendo ese mismo segundo.
        var fractional = first.plusNanos(260_000_000);
        assertThat(SubscriptionWorkflow.firstChargeRespected(fractional, "authorized", node, first, CREATED)).isTrue();
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, first.plusHours(24).plusMinutes(5), CREATED)).isTrue();
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, first.plusHours(24).plusMinutes(6), CREATED)).isFalse();
        assertThat(SubscriptionWorkflow.firstChargeRespected(first, "authorized", node, first.plusDays(2), CREATED)).isFalse();
    }

    @Test
    void freeTrialIsOnlyAcceptedAsTheDeferredFirstCharge() throws Exception {
        var first = OffsetDateTime.parse("2027-01-06T02:44:08-05:00");
        String ok = "{\"frequency\":31,\"frequency_type\":\"days\"}";
        assertThat(SubscriptionWorkflow.freeTrialAcceptable(first, sandbox("2027-01-06T02:44:08-05:00", ok).path("auto_recurring"))).isTrue();
        assertThat(SubscriptionWorkflow.freeTrialAcceptable(first, sandbox("2027-01-06T02:44:08-05:00",
                "{\"frequency\":1,\"frequency_type\":\"months\"}").path("auto_recurring"))).isTrue();
        // Sin firstChargeAt, cualquier free_trial sigue prohibido.
        assertThat(SubscriptionWorkflow.freeTrialAcceptable(null, sandbox("2027-01-06T02:44:08-05:00", ok).path("auto_recurring"))).isFalse();
        // Ausente o null: sin prueba gratuita, en ambos casos.
        assertThat(SubscriptionWorkflow.freeTrialAcceptable(null, sandbox("2027-01-06T02:44:08-05:00", "null").path("auto_recurring"))).isTrue();
        assertThat(SubscriptionWorkflow.freeTrialAcceptable(first, sandbox("2027-01-06T02:44:08-05:00", "null").path("auto_recurring"))).isTrue();
        for (String bad : new String[] {"{\"frequency\":0,\"frequency_type\":\"days\"}", "{\"frequency\":-1,\"frequency_type\":\"days\"}",
                "{\"frequency\":1.5,\"frequency_type\":\"days\"}", "{\"frequency\":\"31\",\"frequency_type\":\"days\"}",
                "{\"frequency\":31,\"frequency_type\":\"weeks\"}", "{\"frequency\":31}", "{}", "\"\"", "[]", "31"}) {
            assertThat(SubscriptionWorkflow.freeTrialAcceptable(first, sandbox("2027-01-06T02:44:08-05:00", bad).path("auto_recurring")))
                    .as(bad).isFalse();
        }
    }
}
