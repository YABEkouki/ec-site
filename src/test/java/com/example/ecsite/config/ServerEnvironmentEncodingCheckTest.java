package com.example.ecsite.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ServerEnvironmentEncodingCheckTest {
    @Test void utf8PassesWhenRequired() {
        for (String encoding : new String[] {"UTF-8", "utf-8"})
            assertThatCode(() -> ServerEnvironmentEncodingCheck.check(true, encoding)).doesNotThrowAnyException();
    }

    @Test void otherEncodingsAreRefusedWhenRequired() {
        for (String encoding : new String[] {"ANSI_X3.4-1968", "ISO-8859-1", "EUC-JP", null})
            assertThatThrownBy(() -> ServerEnvironmentEncodingCheck.check(true, encoding))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("LANG=C.UTF-8")
                    .hasMessageContaining(String.valueOf(encoding));
    }

    @Test void anyEncodingPassesWhenNotRequired() {
        assertThatCode(() -> ServerEnvironmentEncodingCheck.check(false, "ANSI_X3.4-1968")).doesNotThrowAnyException();
    }
}
