package com.example.ecsite.config;

import com.example.ecsite.security.AdminAuthenticationSuccessHandler;
import com.example.ecsite.security.AdminSessionRefreshFilter;
import com.example.ecsite.security.CustomerAuthenticationSuccessHandler;
import com.example.ecsite.service.AdminUserDetailsService;
import com.example.ecsite.service.CustomUserDetailsService;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.web.authentication.ExceptionMappingAuthenticationFailureHandler;
import org.springframework.beans.factory.ObjectProvider;
import com.example.ecsite.security.throttle.AccountLoginFailures;
import com.example.ecsite.security.throttle.LoginThrottle;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

@Configuration
public class SecurityConfig {

    /** Feature163: screens for 業務管理者 and システム管理者 only (every method). */
    static final String[] BUSINESS_ADMIN_PATHS = {
            "/admin/payment-discrepancies", "/admin/payment-discrepancies/**",
            "/admin/payment-discrepancy-audits", "/admin/payment-discrepancy-audits/**",
            "/admin/payment-audit-notifications", "/admin/payment-audit-notifications/**",
            "/admin/operations", "/admin/operations/**",
            "/admin/business-calendar", "/admin/business-calendar/**",
            "/admin/sales", "/admin/sales/**",
            "/admin/warehouse-shipments", "/admin/warehouse-shipments/**",
            "/admin/customers/*/enabled",
    };

    /** Feature163: payment-moving and shipping-control actions on orders (業務管理者 and システム管理者 only). */
    static final String[] BUSINESS_ADMIN_POSTS = {
            "/admin/orders/*/capture-and-ship",
            "/admin/orders/*/cancel",
            "/admin/orders/*/cancel-expired-authorization",
            "/admin/orders/*/close-unpaid",
            "/admin/orders/*/close-unfinished-change",
            "/admin/orders/*/close-expired-change",
            "/admin/orders/*/confirm-abort-cancel",
            "/admin/orders/*/capture/requery",
            "/admin/orders/*/start-shipping-preparation",
            "/admin/orders/*/stop-shipment",
            "/admin/orders/*/stop-shipment/**",
    };

    @Bean
    @Order(1)
    SecurityFilterChain adminSecurityFilterChain(
            HttpSecurity http,
            AdminUserDetailsService adminUserDetailsService,
            AdminAuthenticationSuccessHandler adminAuthenticationSuccessHandler,
            PasswordEncoder passwordEncoder,
            ObjectProvider<LoginThrottle> loginThrottle) throws Exception {

        http
                .securityMatcher("/admin/**")
                .authenticationManager(
                        authenticationManager(
                                adminUserDetailsService,
                                passwordEncoder,
                                loginThrottle.getIfAvailable(),
                                AccountLoginFailures.Kind.ADMIN))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/admin/login")
                        .permitAll()
                        // Feature163 (docs/feature163/admin-roles.md ch.5.3)
                        .requestMatchers("/admin/accounts", "/admin/accounts/**")
                        .hasRole("SYSTEM_ADMIN")
                        .requestMatchers(BUSINESS_ADMIN_PATHS)
                        .hasAnyRole("ADMIN", "SYSTEM_ADMIN")
                        .requestMatchers(HttpMethod.POST, BUSINESS_ADMIN_POSTS)
                        .hasAnyRole("ADMIN", "SYSTEM_ADMIN")
                        .anyRequest()
                        .hasAnyRole("OPERATOR", "ADMIN", "SYSTEM_ADMIN"))
                .addFilterBefore(
                        new AdminSessionRefreshFilter(adminUserDetailsService),
                        AuthorizationFilter.class)
                .formLogin(form -> form
                        .loginPage("/admin/login")
                        .loginProcessingUrl("/admin/login")
                        .successHandler(adminAuthenticationSuccessHandler)
                        .failureHandler(failureHandler("/admin/login"))
                        .permitAll())
                .exceptionHandling(exception -> exception
                        .accessDeniedPage("/403"))
                .logout(logout -> logout
                        .logoutUrl("/admin/logout")
                        .logoutSuccessUrl("/admin/login?logout")
                        .permitAll());

        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain customerSecurityFilterChain(
            HttpSecurity http,
            CustomUserDetailsService customUserDetailsService,
            CustomerAuthenticationSuccessHandler customerAuthenticationSuccessHandler,
            PasswordEncoder passwordEncoder,
            ObjectProvider<LoginThrottle> loginThrottle) throws Exception {

        http
                .authenticationManager(
                        authenticationManager(
                                customUserDetailsService,
                                passwordEncoder,
                                loginThrottle.getIfAvailable(),
                                AccountLoginFailures.Kind.CUSTOMER))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/login",
                                "/signup",
                                "/email/verify",
                                "/password/forgot",
                                "/password/reset",
                                "/403",
                                "/css/**",
                                "/js/admin-menu.js",
                                "/favicon.ico",
                                "/product-images/**",
                                "/webhooks/payjp",
                                // Feature168: outside health check (HealthController)
                                "/health",
                                // Feature173: legal pages (LegalController)
                                "/legal/**",
                                // Feature176: RobotsController
                                "/robots.txt",
                                // Feature184-A: contact form for guests and members (ContactController)
                                "/contact",
                                "/contact/done")
                        .permitAll()
                        // Feature173-B: guests browse the top page, the catalog and the announcements (GET only).
                        // Cart, favorites, reviews and everything else stay members-only.
                        .requestMatchers(
                                HttpMethod.GET,
                                "/",
                                "/products",
                                "/products/{id}",
                                "/announcements",
                                "/announcements/{id}")
                        .permitAll()
                        .requestMatchers(
                                "/products",
                                "/products/**")
                        .hasRole("USER")
                        .anyRequest()
                        .hasRole("USER"))
                .csrf(csrf -> csrf
                        .ignoringRequestMatchers(
                                "/webhooks/payjp"))
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/login")
                        .successHandler(customerAuthenticationSuccessHandler)
                        .failureHandler(failureHandler("/login"))
                        .permitAll())
                .exceptionHandling(exception -> exception
                        .accessDeniedPage("/403"))
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/login?logout")
                        .permitAll());

        return http.build();
    }

    /**
     * Feature182: the password check is wrapped by {@link LoginThrottle}. Web slice tests import this class without
     * the throttle beans; they get the plain password check.
     */
    private AuthenticationManager authenticationManager(
            UserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder,
            LoginThrottle loginThrottle,
            AccountLoginFailures.Kind kind) {

        DaoAuthenticationProvider authenticationProvider = new DaoAuthenticationProvider(userDetailsService);

        authenticationProvider.setPasswordEncoder(passwordEncoder);

        return new ProviderManager(loginThrottle == null
                ? authenticationProvider
                : loginThrottle.wrap(authenticationProvider, kind));
    }

    /** Feature182: a lock shows "?locked"; every other failure keeps the usual "?error". */
    private static ExceptionMappingAuthenticationFailureHandler failureHandler(String loginPage) {
        var handler = new ExceptionMappingAuthenticationFailureHandler();
        handler.setDefaultFailureUrl(loginPage + "?error");
        handler.setExceptionMappings(Map.of(
                LoginThrottle.LoginThrottledException.class.getName(), loginPage + "?locked"));
        return handler;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
