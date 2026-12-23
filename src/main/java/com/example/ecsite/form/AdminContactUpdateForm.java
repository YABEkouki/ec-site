package com.example.ecsite.form;

import com.example.ecsite.service.contact.ContactStatus;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Feature184-A: handling state, assignee and internal memo of an inquiry; {@code version} guards lost updates. */
public class AdminContactUpdateForm {

    @NotNull(message = "対応状況を選んでください")
    private ContactStatus status;

    private Long assigneeAdminAccountId;

    @Size(max = 2000, message = "メモは2000文字以内で入力してください")
    private String staffMemo;

    @NotNull
    private Integer version;

    public ContactStatus getStatus() { return status; }
    public void setStatus(ContactStatus status) { this.status = status; }
    public Long getAssigneeAdminAccountId() { return assigneeAdminAccountId; }
    public void setAssigneeAdminAccountId(Long assigneeAdminAccountId) { this.assigneeAdminAccountId = assigneeAdminAccountId; }
    public String getStaffMemo() { return staffMemo; }
    public void setStaffMemo(String staffMemo) { this.staffMemo = staffMemo; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
}
