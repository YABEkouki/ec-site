package com.example.ecsite.form;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;

/** Feature180: each order line is still validated, and no HV000271 warning is logged for the line list. */
class OrderEditFormValidationTest {

    private static OrderEditForm.Line line(Long productId, Integer quantity) {
        var l = new OrderEditForm.Line();
        l.setProductId(productId);
        l.setQuantity(quantity);
        return l;
    }

    private static OrderEditForm form(OrderEditForm.Line... lines) {
        var f = new OrderEditForm();
        f.setRevision(0);
        f.setLines(new java.util.ArrayList<>(List.of(lines)));
        return f;
    }

    @Test
    void eachLineIsValidatedWithoutTheContainerWarning() {
        var logger = (Logger) LoggerFactory.getLogger("org.hibernate.validator");
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();

            assertThat(validator.validate(form(line(7L, 2)))).isEmpty();

            var bad = form(line(7L, 1), line(null, -1));
            assertThat(validator.validate(bad))
                    .extracting(v -> v.getPropertyPath().toString())
                    .containsExactlyInAnyOrder("lines[1].productId", "lines[1].quantity");

            var badExisting = form(line(7L, 1));
            badExisting.getLines().getFirst().setExistingItemId(0L);
            assertThat(validator.validate(badExisting))
                    .extracting(ConstraintViolation::getPropertyPath)
                    .map(Object::toString)
                    .containsExactly("lines[0].existingItemId");

            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(m -> m.contains("HV000271"));
        } finally {
            logger.detachAppender(appender);
        }
    }
}
