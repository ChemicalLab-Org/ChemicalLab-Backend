package com.morales.chemicallab.subscription;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** El motivo de rechazo se guarda como una categoría simple, nunca como el texto técnico del emisor. */
class SubscriptionRejectionCategoryTest {
    @Test
    void mapsDocumentedStatusDetailsToSimpleCategories() {
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_insufficient_amount")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_bad_filled_security_code")).isEqualTo("CARD_DATA");
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_bad_filled_date")).isEqualTo("CARD_DATA");
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_call_for_authorize")).isEqualTo("ISSUER_DECLINED");
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_card_disabled")).isEqualTo("ISSUER_DECLINED");
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_high_risk")).isEqualTo("SECURITY");
        assertThat(SubscriptionWorkflow.rejectionCategory("cc_rejected_other_reason")).isEqualTo("OTHER");
        assertThat(SubscriptionWorkflow.rejectionCategory("")).isEqualTo("OTHER");
    }
}
