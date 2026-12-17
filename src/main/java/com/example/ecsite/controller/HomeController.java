package com.example.ecsite.controller;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.example.ecsite.security.CustomUserDetails;
import com.example.ecsite.service.AnnouncementService;
import com.example.ecsite.service.CategoryService;
import com.example.ecsite.service.ProductService;
import com.example.ecsite.service.ProductViewHistoryService;

@Controller
public class HomeController {

    private final AnnouncementService announcementService;
    private final ProductService productService;
    private final CategoryService categoryService;
    private final ProductViewHistoryService productViewHistoryService;

    public HomeController(
            AnnouncementService announcementService,
            ProductService productService,
            CategoryService categoryService,
            ProductViewHistoryService productViewHistoryService) {

        this.announcementService = announcementService;
        this.productService = productService;
        this.categoryService = categoryService;
        this.productViewHistoryService = productViewHistoryService;
    }

    @GetMapping("/")
    public String index(
            @AuthenticationPrincipal CustomUserDetails userDetails,
            Model model) {

        // Feature173-B: guests see the top page too (no name, no viewing history).
        model.addAttribute(
                "username",
                userDetails == null ? null : userDetails.getUsername());

        model.addAttribute(
                "announcements",
                announcementService.findLatestPublished(5));

        model.addAttribute(
                "latestProducts",
                productService.findLatestAvailableProducts(5));

        model.addAttribute(
                "popularProducts",
                productService.findPopularProducts(5));

        model.addAttribute(
                "recentlyViewedProducts",
                userDetails == null
                        ? List.of()
                        : productViewHistoryService.findRecentAvailableProducts(
                                userDetails.getId(),
                                5));

        model.addAttribute(
                "categories",
                categoryService.findHomeCategories());

        return "index";
    }
}
