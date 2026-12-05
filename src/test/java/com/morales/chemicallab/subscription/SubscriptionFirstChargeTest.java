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
}
