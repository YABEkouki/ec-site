package com.example.ecsite.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * Feature173: every customer page carries the footer with the legal links, the order confirmations
 * show the purchase terms (特定商取引法の最終確認画面), and a server is given every seller fact.
 */
class LegalTemplatesTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");
    private static final List<String> LEGAL_NAMES = List.of(
            "LEGAL_SHOP_NAME", "LEGAL_SELLER_NAME", "LEGAL_REPRESENTATIVE", "LEGAL_ADDRESS",
            "LEGAL_PHONE", "LEGAL_BUSINESS_HOURS", "LEGAL_CONTACT_EMAIL", "LEGAL_ENACTED_DATE");

    private static List<Path> customerPages() throws IOException {
        try (Stream<Path> files = Files.walk(TEMPLATES)) {
            return files.filter(p -> p.toString().endsWith(".html"))
                    .filter(p -> {
                        String relative = TEMPLATES.relativize(p).toString().replace('\\', '/');
                        return !relative.startsWith("admin/") && !relative.startsWith("fragments/");
                    })
                    .sorted()
                    .toList();
        }
    }

    @Test
    void everyCustomerPageHasTheFooter() throws IOException {
        List<Path> pages = customerPages();
        assertThat(pages).hasSizeGreaterThanOrEqualTo(50);
        for (Path page : pages) {
            assertThat(Files.readString(page))
                    .as(page.toString())
                    .contains("fragments/footer :: footer");
        }
    }

    @Test
    void adminPagesHaveNoCustomerFooter() throws IOException {
        try (Stream<Path> files = Files.walk(TEMPLATES.resolve("admin"))) {
            for (Path page : files.filter(p -> p.toString().endsWith(".html")).toList()) {
                assertThat(Files.readString(page)).as(page.toString()).doesNotContain("fragments/footer");
            }
        }
    }

    @Test
    void orderConfirmationsShowThePurchaseTerms() throws IOException {
        String checkout = Files.readString(TEMPLATES.resolve("checkout/confirm.html"));
        assertThat(checkout)
                .contains("fragments/purchase-terms :: terms")
                .contains("fragments/purchase-terms :: consent");
        assertThat(checkout.indexOf("purchase-terms :: consent"))
                .isLessThan(checkout.indexOf("注文を確定する"));
        String edit = Files.readString(TEMPLATES.resolve("orders/edit-confirm.html"));
        assertThat(edit).contains("fragments/purchase-terms :: terms");
        assertThat(edit.indexOf("purchase-terms :: terms")).isLessThan(edit.indexOf("変更を確定する"));
    }

    @Test
    void aServerIsGivenEverySellerFact() throws IOException {
        // deploy/bin/fetch-env.sh and deploy/env/ecsite.env.example list the same names; the test copy
        // of the project has no deploy/ folder, so they are checked by hand (docs/feature173).
        String server = Files.readString(Path.of("src/main/resources/application-server.properties"));
        for (String name : LEGAL_NAMES) {
            assertThat(server).as("server profile").contains("${" + name + "}");
        }
    }
}
