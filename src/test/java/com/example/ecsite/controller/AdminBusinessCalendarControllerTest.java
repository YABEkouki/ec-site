package com.example.ecsite.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.example.ecsite.config.SecurityConfig;
import com.example.ecsite.security.AdminAuthenticationSuccessHandler;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.security.CustomerAuthenticationSuccessHandler;
import com.example.ecsite.service.AdminUserDetailsService;
import com.example.ecsite.service.CustomUserDetailsService;
import com.example.ecsite.service.calendar.BusinessCalendarException;
import com.example.ecsite.service.calendar.BusinessCalendarService;

/** Feature150-A: the business calendar screen. */
@WebMvcTest(AdminBusinessCalendarController.class)
@Import(SecurityConfig.class)
class AdminBusinessCalendarControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private BusinessCalendarService calendar;
    @MockitoBean private AdminUserDetailsService adminUserDetailsService;

    /** Feature163: the mocked account store keeps the signed-in administrator as they are (AdminSessionRefreshFilter). */
    @org.junit.jupiter.api.BeforeEach void keepSignedInAdmin() {
        org.mockito.Mockito.when(adminUserDetailsService.reload(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }
    @MockitoBean private CustomUserDetailsService customUserDetailsService;
    @MockitoBean private AdminAuthenticationSuccessHandler adminAuthenticationSuccessHandler;
    @MockitoBean private CustomerAuthenticationSuccessHandler customerAuthenticationSuccessHandler;

    static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

    static RequestPostProcessor admin() {
        return user(new AdminUserDetails(7L, "calendar-admin", "unused", true, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    static BusinessCalendarService.View view(boolean editable, List<BusinessCalendarService.Closure> closures) {
        return new BusinessCalendarService.View(TODAY, EnumSet.of(DayOfWeek.SUNDAY),
                List.of(new BusinessCalendarService.Holiday(LocalDate.of(2027, 1, 1), "元日<script>")),
                closures,
                List.of(new BusinessCalendarService.Change(OffsetDateTime.of(2026, 11, 30, 10, 0, 0, 0, ZoneOffset.ofHours(9)),
                                "ADD_HOLIDAY", LocalDate.of(2027, 1, 1), null, "元日<script>", "calendar-admin"),
                        new BusinessCalendarService.Change(OffsetDateTime.of(2026, 11, 30, 9, 0, 0, 0, ZoneOffset.ofHours(9)),
                                "CLOSE_WEEKDAY", null, 7, null, "calendar-admin")),
                editable);
    }

    @Test void anAllowedAdministratorSeesTheCalendarAndTheForms() throws Exception {
        when(calendar.view(7L)).thenReturn(view(true, List.of(
                new BusinessCalendarService.Closure(LocalDate.of(2026, 12, 29), LocalDate.of(2027, 1, 3), 6))));
        mvc.perform(get("/admin/business-calendar").with(admin())).andExpect(status().isOk())
                .andExpect(content().string(containsString("休業日カレンダー")))
                .andExpect(content().string(containsString("2027/01/01")))
                .andExpect(content().string(containsString("元日&lt;script&gt;")))
                .andExpect(content().string(not(containsString("元日<script>"))))
                .andExpect(content().string(containsString("2026/12/29 〜 2027/01/03（6 日）")))
                .andExpect(content().string(containsString("休業日に登録する")))
                .andExpect(content().string(containsString("営業日にする")))
                .andExpect(content().string(containsString("日曜日")))
                .andExpect(content().string(not(containsString("id=\"business-calendar-read-only\""))));
    }

    @Test void anotherAdministratorOnlyReads() throws Exception {
        when(calendar.view(7L)).thenReturn(view(false, List.of()));
        mvc.perform(get("/admin/business-calendar").with(admin())).andExpect(status().isOk())
                .andExpect(content().string(containsString("出荷の緊急対応の権限を持つ管理者だけです")))
                .andExpect(content().string(not(containsString("休業日に登録する"))))
                .andExpect(content().string(not(containsString("営業日にする"))))
                .andExpect(content().string(not(containsString("id=\"business-calendar-warnings\""))));
    }

    @Test void changesNeedAnAdministratorAndCsrf() throws Exception {
        mvc.perform(get("/admin/business-calendar")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/admin/business-calendar").with(user("customer").roles("USER"))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/business-calendar/holidays").with(admin()).param("date", "2027-01-01").param("name", "元日"))
                .andExpect(status().isForbidden());
        verify(calendar, never()).addHoliday(anyLong(), anyString(), any(), any());
    }

    @Test void eachChangeCallsTheServiceAndReportsTheResult() throws Exception {
        mvc.perform(post("/admin/business-calendar/holidays").with(admin()).with(csrf()).param("date", "2027-01-01").param("name", " 元日 "))
                .andExpect(redirectedUrl("/admin/business-calendar")).andExpect(flash().attribute("successMessage", "2027-01-01 を休業日に登録しました。"));
        verify(calendar).addHoliday(7L, "calendar-admin", LocalDate.of(2027, 1, 1), " 元日 ");
        mvc.perform(post("/admin/business-calendar/holidays/remove").with(admin()).with(csrf()).param("date", "2027-01-01"))
                .andExpect(flash().attribute("successMessage", "2027-01-01 を休業日から外しました。"));
        verify(calendar).removeHoliday(7L, "calendar-admin", LocalDate.of(2027, 1, 1));
        mvc.perform(post("/admin/business-calendar/weekdays/close").with(admin()).with(csrf()).param("day", "SATURDAY"))
                .andExpect(flash().attribute("successMessage", "土曜日を休業日にしました。"));
        verify(calendar).closeWeekday(7L, "calendar-admin", DayOfWeek.SATURDAY);
        mvc.perform(post("/admin/business-calendar/weekdays/open").with(admin()).with(csrf()).param("day", "SUNDAY"))
                .andExpect(flash().attribute("successMessage", "日曜日を営業日にしました。"));
        verify(calendar).openWeekday(7L, "calendar-admin", DayOfWeek.SUNDAY);
    }

    @Test void aRefusedChangeShowsItsMessage() throws Exception {
        doThrow(new BusinessCalendarException("その日が変更期限の注文があるため、休業日にできません。先に注文を確認してください。"))
                .when(calendar).addHoliday(anyLong(), anyString(), any(), any());
        mvc.perform(post("/admin/business-calendar/holidays").with(admin()).with(csrf()).param("date", "2027-01-01").param("name", "元日"))
                .andExpect(redirectedUrl("/admin/business-calendar"))
                .andExpect(flash().attribute("errorMessage", "その日が変更期限の注文があるため、休業日にできません。先に注文を確認してください。"));
    }
}
