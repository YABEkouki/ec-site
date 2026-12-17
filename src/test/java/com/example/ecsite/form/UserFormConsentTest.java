package com.example.ecsite.form;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

/** Feature173: signing up needs the consent to the terms and the privacy policy. */
class UserFormConsentTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static UserForm filled(boolean agreed) {
        UserForm form = new UserForm();
        form.setUsername("user1");
        form.setEmail("user1@example.com");
        form.setPassword("password123");
        form.setConfirmPassword("password123");
        form.setAgreed(agreed);
        return form;
    }

    @Test
    void withoutConsentTheFormIsRefused() {
        Set<ConstraintViolation<UserForm>> violations = validator.validate(filled(false));
        assertThat(violations).singleElement().satisfies(v -> {
            assertThat(v.getPropertyPath().toString()).isEqualTo("agreed");
            assertThat(v.getMessage()).isEqualTo("利用規約とプライバシーポリシーへの同意が必要です。");
        });
    }

    @Test
    void withConsentTheFormIsAccepted() {
        assertThat(validator.validate(filled(true))).isEmpty();
    }
}
