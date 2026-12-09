package com.example.ecsite.config;

import com.example.ecsite.security.AdminAuthenticationSuccessHandler;
import com.example.ecsite.security.CustomerAuthenticationSuccessHandler;
import com.example.ecsite.service.AdminUserDetailsService;
import com.example.ecsite.service.CustomUserDetailsService;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class SecurityConfig {

    @Bean
    @Order(1)
    SecurityFilterChain adminSecurityFilterChain(
            HttpSecurity http,
            AdminUserDetailsService adminUserDetailsService,
            AdminAuthenticationSuccessHandler adminAuthenticationSuccessHandler,
            PasswordEncoder passwordEncoder) throws Exception {

        http
                .securityMatcher("/admin/**")
                .authenticationManager(
                        authenticationManager(
                                adminUserDetailsService,
                                passwordEncoder))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/admin/login")
                        .permitAll()
                        .anyRequest()
                        .hasRole("ADMIN"))
                .formLogin(form -> form
                        .loginPage("/admin/login")
                        .loginProcessingUrl("/admin/login")
                        .successHandler(adminAuthenticationSuccessHandler)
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
            PasswordEncoder passwordEncoder) throws Exception {

        http
                .authenticationManager(
                        authenticationManager(
                                customUserDetailsService,
                                passwordEncoder))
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
                                "/webhooks/payjp")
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
                        .permitAll())
                .exceptionHandling(exception -> exception
                        .accessDeniedPage("/403"))
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/login?logout")
                        .permitAll());

        return http.build();
    }

    private AuthenticationManager authenticationManager(
            UserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder) {

        DaoAuthenticationProvider authenticationProvider = new DaoAuthenticationProvider(userDetailsService);

        authenticationProvider.setPasswordEncoder(passwordEncoder);

        return new ProviderManager(authenticationProvider);
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
