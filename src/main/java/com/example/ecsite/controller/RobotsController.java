package com.example.ecsite.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Feature176: /robots.txt, the same in every environment. Member and admin pages are not crawled; the public pages
 * are, so that crawlers can see X-Robots-Tag: noindex where indexing is off (SearchEngineIndexingFilter).
 */
@RestController
public class RobotsController {
    static final String ROBOTS = """
            User-agent: *
            Disallow: /admin
            Disallow: /cart
            Disallow: /checkout
            Disallow: /orders
            Disallow: /mypage
            Disallow: /favorites
            """;

    @GetMapping(value = "/robots.txt", produces = MediaType.TEXT_PLAIN_VALUE)
    public String robots() {
        return ROBOTS;
    }
}
