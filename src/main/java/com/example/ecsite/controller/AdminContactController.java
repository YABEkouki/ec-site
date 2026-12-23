package com.example.ecsite.controller;

import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.example.ecsite.exception.ContactInquiryNotFoundException;
import com.example.ecsite.form.AdminContactUpdateForm;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.contact.ContactInquiryService;
import com.example.ecsite.service.contact.ContactInquiryService.Filter;
import com.example.ecsite.service.contact.ContactStatus;

/** Feature184-A: inquiries for every admin role (運用担当者 and up). Replies are sent from the staff's own mail client. */
@Controller
@RequestMapping("/admin/contacts")
public class AdminContactController {

    private final ContactInquiryService inquiries;

    public AdminContactController(ContactInquiryService inquiries) {
        this.inquiries = inquiries;
    }

    @GetMapping
    public String list(@RequestParam(defaultValue = "OPEN") Filter filter, @RequestParam(defaultValue = "0") int page,
            Model model) {
        model.addAttribute("filters", Filter.values());
        model.addAttribute("filter", filter);
        model.addAttribute("inquiryPage", inquiries.list(filter, page));
        return "admin/contacts/list";
    }

    @GetMapping("/{id}")
    public String detail(@PathVariable long id, Model model) {
        var detail = inquiries.find(id).orElseThrow(() -> new ContactInquiryNotFoundException(id));
        if (!model.containsAttribute("updateForm")) {
            var form = new AdminContactUpdateForm();
            form.setStatus(detail.status());
            form.setAssigneeAdminAccountId(detail.assigneeAdminAccountId());
            form.setStaffMemo(detail.staffMemo());
            form.setVersion(detail.version());
            model.addAttribute("updateForm", form);
        }
        model.addAttribute("inquiry", detail);
        model.addAttribute("statuses", ContactStatus.values());
        model.addAttribute("admins", inquiries.assignableAdmins());
        return "admin/contacts/detail";
    }

    @PostMapping("/{id}")
    public String update(@PathVariable long id, @Valid @ModelAttribute("updateForm") AdminContactUpdateForm form,
            BindingResult binding, @AuthenticationPrincipal AdminUserDetails admin, Model model,
            RedirectAttributes redirect) {
        if (binding.hasErrors()) return detail(id, model);
        try {
            if (!inquiries.update(id, form, admin.getId())) throw new ContactInquiryNotFoundException(id);
            redirect.addFlashAttribute("successMessage", "対応状況を保存しました。");
        } catch (ContactInquiryService.StaleVersionException stale) {
            redirect.addFlashAttribute("errorMessage", "ほかの管理者が先に更新しました。最新の内容を確かめてから、もう一度保存してください。");
        } catch (ContactInquiryService.UnknownAssigneeException unknown) {
            redirect.addFlashAttribute("errorMessage", "選んだ担当者は、今は担当にできません。");
        }
        return "redirect:/admin/contacts/" + id;
    }
}
