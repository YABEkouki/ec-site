package com.example.ecsite.config;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.ControllerAdvice;

import com.example.ecsite.service.pricing.ShippingChargeCalculator;

/**
 * Feature173: what the legal pages, the header, the footer and the purchase terms show. Templates
 * read it as {@code ${@legalInfo...}}, so it also works on pages without a controller model (error
 * pages).
 *
 * <p>Declared as a {@code @ControllerAdvice} (it adds nothing to the model) so that MVC slice tests
 * ({@code @WebMvcTest}), which render the customer templates, load it too. For the same reason it
 * binds its values from the {@link Environment} itself. An empty value stops the start.
 *
 * <p>Shipping fee and change deadline come from the same values the order processing uses.
 */
@ControllerAdvice("legalInfo")
public class LegalInfo {

    private final LegalProperties properties;
    private final String changeDeadline;

    public LegalInfo(Environment environment) {
        this.properties = Binder.get(environment)
                .bind("app.legal", LegalProperties.class)
                .orElseThrow(() -> new IllegalStateException("app.legal.* is not set"));
        requireAll(properties);
        this.changeDeadline = LocalTime.parse(environment.getRequiredProperty("app.order.change-deadline-time"))
                .format(DateTimeFormatter.ofPattern("H:mm"));
    }

    private static void requireAll(LegalProperties p) {
        Map<String, String> values = Map.of(
                "shop-name", nullToEmpty(p.shopName()),
                "seller-name", nullToEmpty(p.sellerName()),
                "representative", nullToEmpty(p.representative()),
                "address", nullToEmpty(p.address()),
                "phone", nullToEmpty(p.phone()),
                "business-hours", nullToEmpty(p.businessHours()),
                "contact-email", nullToEmpty(p.contactEmail()),
                "enacted-date", nullToEmpty(p.enactedDate()));
        List<String> missing = new ArrayList<>();
        values.forEach((name, value) -> {
            if (value.isBlank()) {
                missing.add("app.legal." + name);
            }
        });
        if (!missing.isEmpty()) {
            missing.sort(null);
            throw new IllegalStateException("Missing or empty: " + String.join(", ", missing));
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    public String getShopName() {
        return properties.shopName();
    }

    public String getSellerName() {
        return properties.sellerName();
    }

    public String getRepresentative() {
        return properties.representative();
    }

    public String getAddress() {
        return properties.address();
    }

    public String getPhone() {
        return properties.phone();
    }

    public String getBusinessHours() {
        return properties.businessHours();
    }

    public String getContactEmail() {
        return properties.contactEmail();
    }

    public String getEnactedDate() {
        return properties.enactedDate();
    }

    public int getShippingFee() {
        return ShippingChargeCalculator.SHIPPING_FEE;
    }

    public int getFreeShippingThreshold() {
        return ShippingChargeCalculator.FREE_SHIPPING_THRESHOLD;
    }

    /** The daily order change deadline, for example "14:00". */
    public String getChangeDeadline() {
        return changeDeadline;
    }
}
