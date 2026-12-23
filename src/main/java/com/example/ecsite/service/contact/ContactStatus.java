package com.example.ecsite.service.contact;

/** Feature184-A: handling state of an inquiry (contact_inquiries.status). */
public enum ContactStatus {
    NEW("未対応"),
    IN_PROGRESS("対応中"),
    DONE("完了");

    private final String displayName;

    ContactStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
