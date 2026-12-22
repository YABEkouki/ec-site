package com.example.ecsite.controller;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.example.ecsite.service.operations.OperationsStatusService;
import com.example.ecsite.service.operations.ReleaseInfoService;

/** Feature145-B: read only. Processes are enabled by environment variables and a restart, never from this screen. */
@Controller
public class AdminOperationsStatusController {
    private final OperationsStatusService status;
    private final ReleaseInfoService release;

    public AdminOperationsStatusController(OperationsStatusService status, ReleaseInfoService release) {
        this.status = status;
        this.release = release;
    }

    @GetMapping("/admin/operations")
    public String show(Model model) {
        model.addAttribute("status", status.read());
        model.addAttribute("release", release.read());   // Feature181
        return "admin/operations/status";
    }
}
