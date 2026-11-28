package com.example.ecsite.controller;

import java.time.DayOfWeek;
import java.time.LocalDate;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.calendar.BusinessCalendarException;
import com.example.ecsite.service.calendar.BusinessCalendarService;

/** Feature150-A: every administrator may look; only those allowed to ship urgently may change it (also checked by V116). */
@Controller
@RequestMapping("/admin/business-calendar")
public class AdminBusinessCalendarController {

    private final BusinessCalendarService calendar;

    public AdminBusinessCalendarController(BusinessCalendarService calendar) {
        this.calendar = calendar;
    }

    @GetMapping
    public String show(@AuthenticationPrincipal AdminUserDetails loginUser, Model model) {
        model.addAttribute("calendar", calendar.view(loginUser.getId()));
        model.addAttribute("weekdays", DayOfWeek.values());
        model.addAttribute("longClosureDays", BusinessCalendarService.LONG_CLOSURE_DAYS);
        return "admin/business-calendar/index";
    }

    @PostMapping("/holidays")
    public String addHoliday(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) String name, @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirect) {
        return run(redirect, () -> calendar.addHoliday(loginUser.getId(), loginUser.getUsername(), date, name),
                date + " を休業日に登録しました。");
    }

    @PostMapping("/holidays/remove")
    public String removeHoliday(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @AuthenticationPrincipal AdminUserDetails loginUser, RedirectAttributes redirect) {
        return run(redirect, () -> calendar.removeHoliday(loginUser.getId(), loginUser.getUsername(), date),
                date + " を休業日から外しました。");
    }

    @PostMapping("/weekdays/close")
    public String closeWeekday(@RequestParam(required = false) DayOfWeek day,
            @AuthenticationPrincipal AdminUserDetails loginUser, RedirectAttributes redirect) {
        return run(redirect, () -> calendar.closeWeekday(loginUser.getId(), loginUser.getUsername(), day),
                weekdayName(day) + "曜日を休業日にしました。");
    }

    @PostMapping("/weekdays/open")
    public String openWeekday(@RequestParam(required = false) DayOfWeek day,
            @AuthenticationPrincipal AdminUserDetails loginUser, RedirectAttributes redirect) {
        return run(redirect, () -> calendar.openWeekday(loginUser.getId(), loginUser.getUsername(), day),
                weekdayName(day) + "曜日を営業日にしました。");
    }

    /** Japanese one-letter weekday name, also used by the template. */
    public static String weekdayName(DayOfWeek day) {
        if (day == null) return "";
        return switch (day) {
            case MONDAY -> "月";
            case TUESDAY -> "火";
            case WEDNESDAY -> "水";
            case THURSDAY -> "木";
            case FRIDAY -> "金";
            case SATURDAY -> "土";
            case SUNDAY -> "日";
        };
    }

    private String run(RedirectAttributes redirect, Runnable change, String success) {
        try {
            change.run();
            redirect.addFlashAttribute("successMessage", success);
        } catch (BusinessCalendarException e) {
            redirect.addFlashAttribute("errorMessage", e.getMessage());
        }
        return "redirect:/admin/business-calendar";
    }
}
