package com.example.ecsite.config;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Feature176: keeps the site out of search engines unless {@code app.search-engines.allow-indexing} is true
 * (production only). Every response, including images, errors and redirects, gets
 * {@code X-Robots-Tag: noindex, nofollow}. /robots.txt still lets crawlers read the public pages, so they see it.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SearchEngineIndexingFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Robots-Tag";
    public static final String NOINDEX = "noindex, nofollow";

    private final boolean allowIndexing;

    public SearchEngineIndexingFilter(@Value("${app.search-engines.allow-indexing:false}") boolean allowIndexing) {
        this.allowIndexing = allowIndexing;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!allowIndexing) {
            response.setHeader(HEADER, NOINDEX);
        }
        chain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }
}
