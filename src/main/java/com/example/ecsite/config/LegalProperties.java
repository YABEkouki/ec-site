package com.example.ecsite.config;

/**
 * Feature173: seller facts on the legal pages (特定商取引法に基づく表記, プライバシーポリシー, 利用規約)
 * and in the header and footer, bound from {@code app.legal.*} by {@link LegalInfo}. On a server they
 * come from LEGAL_* environment variables. Personal facts (address, phone) never live in the repository.
 */
public record LegalProperties(
        String shopName,
        String sellerName,
        String representative,
        String address,
        String phone,
        String businessHours,
        String contactEmail,
        String enactedDate) {
}
