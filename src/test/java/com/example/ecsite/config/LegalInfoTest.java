package com.example.ecsite.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Feature173: the seller facts are all required. */
class LegalInfoTest {

    private static MockEnvironment complete() {
        return new MockEnvironment()
                .withProperty("app.legal.shop-name", "ショップ")
                .withProperty("app.legal.seller-name", "販売者")
                .withProperty("app.legal.representative", "責任者")
                .withProperty("app.legal.address", "所在地")
                .withProperty("app.legal.phone", "00-0000-0000")
                .withProperty("app.legal.business-hours", "平日 10:00〜17:00")
                .withProperty("app.legal.contact-email", "contact@example.com")
                .withProperty("app.legal.enacted-date", "2026年12月16日")
                .withProperty("app.order.change-deadline-time", "14:00");
    }

    @Test
    void readsEveryValueAndTheOrderFacts() {
        LegalInfo info = new LegalInfo(complete());
        assertThat(info.getShopName()).isEqualTo("ショップ");
        assertThat(info.getSellerName()).isEqualTo("販売者");
        assertThat(info.getRepresentative()).isEqualTo("責任者");
        assertThat(info.getAddress()).isEqualTo("所在地");
        assertThat(info.getPhone()).isEqualTo("00-0000-0000");
        assertThat(info.getBusinessHours()).isEqualTo("平日 10:00〜17:00");
        assertThat(info.getContactEmail()).isEqualTo("contact@example.com");
        assertThat(info.getEnactedDate()).isEqualTo("2026年12月16日");
        assertThat(info.getChangeDeadline()).isEqualTo("14:00");
        assertThat(info.getShippingFee()).isEqualTo(550);
        assertThat(info.getFreeShippingThreshold()).isEqualTo(5000);
    }

    @Test
    void listsEveryEmptyValueAtOnce() {
        MockEnvironment environment = complete()
                .withProperty("app.legal.address", "")
                .withProperty("app.legal.phone", "  ");
        assertThatThrownBy(() -> new LegalInfo(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Missing or empty: app.legal.address, app.legal.phone");
    }

    @Test
    void refusesAnEnvironmentWithoutTheValues() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.order.change-deadline-time", "14:00");
        assertThatThrownBy(() -> new LegalInfo(environment))
                .isInstanceOf(IllegalStateException.class);
    }
}
