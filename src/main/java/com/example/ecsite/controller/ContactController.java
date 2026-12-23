package com.example.ecsite.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.example.ecsite.form.ContactForm;
import com.example.ecsite.security.CustomUserDetails;
import com.example.ecsite.service.contact.ContactCategory;
import com.example.ecsite.service.contact.ContactInquiryService;
import com.example.ecsite.service.contact.ContactRateLimit;

/** Feature184-A: the contact form, open to guests and members (a member's inquiry records their user id). */
@Controller
@RequestMapping("/contact")
public class ContactController {
    private static final Logger log = LoggerFactory.getLogger(ContactController.class);

    private final ContactInquiryService inquiries;
    private final ContactRateLimit rateLimit;

    public ContactController(ContactInquiryService inquiries, ContactRateLimit rateLimit) {
        this.inquiries = inquiries;
        this.rateLimit = rateLimit;
    }

    @ModelAttribute("categories")
    ContactCategory[] categories() {
        return ContactCategory.values();
    }

    @GetMapping
    public String form(@AuthenticationPrincipal CustomUserDetails user, Model model) {
        var form = new ContactForm();
        if (user != null) {
            var prefill = inquiries.prefill(user.getId());
            form.setName(prefill.name());
            form.setEmail(prefill.email());
        }
        model.addAttribute("contactForm", form);
        return "contact/form";
    }

    @PostMapping
    public String send(@Valid @ModelAttribute("contactForm") ContactForm form, BindingResult binding,
            @AuthenticationPrincipal CustomUserDetails user, HttpServletRequest request, Model model,
            RedirectAttributes redirect) {
        String ip = request.getRemoteAddr();
        if (form.getWebsite() != null && !form.getWebsite().isBlank()) {
            // Looks like it went through, so a robot learns nothing; nothing is stored or sent.
            log.info("CONTACT_HONEYPOT ip={}", ip);
            return "redirect:/contact/done";
        }
        if (binding.hasErrors()) return "contact/form";
        if (!rateLimit.tryAcquire(ip)) {
            log.warn("CONTACT_RATE_LIMITED ip={}", ip);
            model.addAttribute("errorMessage", "短い時間に続けて送られたため、受け付けられませんでした。しばらくたってから送ってください。");
            return "contact/form";
        }
        long id = inquiries.receive(form, user == null ? null : user.getId());
        redirect.addFlashAttribute("receiptNumber", id);
        return "redirect:/contact/done";
    }

    @GetMapping("/done")
    public String done() {
        return "contact/done";
    }
}
