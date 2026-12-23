package com.example.ecsite.service.contact;

/** Feature184-A: what an inquiry is about (contact_inquiries.category). */
public enum ContactCategory {
    ORDER("ご注文について"),
    PRODUCT("商品について"),
    ACCOUNT("会員情報・退会について"),
    OTHER("その他");

    private final String displayName;

    ContactCategory(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
