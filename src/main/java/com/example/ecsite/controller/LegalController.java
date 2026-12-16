package com.example.ecsite.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Feature173: legal pages, open to guests (SecurityConfig). Content: templates/legal, LegalInfo. */
@Controller
public class LegalController {

    @GetMapping("/legal/tokushoho")
    public String tokushoho() {
        return "legal/tokushoho";
    }

    @GetMapping("/legal/privacy")
    public String privacy() {
        return "legal/privacy";
    }

    @GetMapping("/legal/terms")
    public String terms() {
        return "legal/terms";
    }
}
