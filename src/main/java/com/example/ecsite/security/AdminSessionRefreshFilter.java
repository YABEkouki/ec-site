package com.example.ecsite.security;

import java.io.IOException;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

import com.example.ecsite.service.AdminUserDetailsService;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * Feature163: on every admin request, read the signed-in administrator's role and enabled flag again. A disabled
 * (or removed) account is signed out at once; a changed role replaces the authorities before authorization runs.
 * Only {@link AdminUserDetails} principals are refreshed.
 */
public class AdminSessionRefreshFilter extends OncePerRequestFilter {

    static final String DISABLED_REDIRECT = "/admin/login?disabled";

    private final AdminUserDetailsService adminUserDetailsService;
    private final SecurityContextHolderStrategy strategy = SecurityContextHolder.getContextHolderStrategy();
    private final SecurityContextRepository repository = new HttpSessionSecurityContextRepository();

    public AdminSessionRefreshFilter(AdminUserDetailsService adminUserDetailsService) {
        this.adminUserDetailsService = adminUserDetailsService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        Authentication authentication = strategy.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AdminUserDetails current)) {
            chain.doFilter(request, response);
            return;
        }

        AdminUserDetails now = adminUserDetailsService.reload(current);
        if (now == null) {
            strategy.clearContext();
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            response.sendRedirect(request.getContextPath() + DISABLED_REDIRECT);
            return;
        }
        if (now != current) {
            UsernamePasswordAuthenticationToken refreshed =
                    UsernamePasswordAuthenticationToken.authenticated(now, null, now.getAuthorities());
            refreshed.setDetails(authentication.getDetails());
            SecurityContext context = strategy.createEmptyContext();
            context.setAuthentication(refreshed);
            strategy.setContext(context);
            repository.saveContext(context, request, response);
        }
        chain.doFilter(request, response);
    }
}
