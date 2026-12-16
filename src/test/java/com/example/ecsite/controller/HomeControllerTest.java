package com.example.ecsite.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ui.ConcurrentModel;
import org.springframework.ui.Model;

import com.example.ecsite.entity.Announcement;
import com.example.ecsite.entity.Category;
import com.example.ecsite.entity.Product;
import com.example.ecsite.security.CustomUserDetails;
import com.example.ecsite.service.AnnouncementService;
import com.example.ecsite.service.CategoryService;
import com.example.ecsite.service.ProductService;
import com.example.ecsite.service.ProductViewHistoryService;

@ExtendWith(MockitoExtension.class)
class HomeControllerTest {

    @Mock
    private AnnouncementService announcementService;

    @Mock
    private ProductService productService;

    @Mock
    private CategoryService categoryService;

    @Mock
    private ProductViewHistoryService productViewHistoryService;

    @Test
    void indexAddsLatestAnnouncementsForAuthenticatedUser() {

        Announcement announcement = new Announcement();
        List<Announcement> announcements = List.of(announcement);

        Product product = new Product();
        List<Product> latestProducts = List.of(product);

        Product popularProduct = new Product();
        List<Product> popularProducts = List.of(popularProduct);

        Product recentlyViewedProduct = new Product();
        List<Product> recentlyViewedProducts = List.of(recentlyViewedProduct);

        Category category = new Category("食品");
        List<Category> categories = List.of(category);

        when(announcementService.findLatestPublished(5))
                .thenReturn(announcements);

        when(productService.findLatestAvailableProducts(5))
                .thenReturn(latestProducts);

        when(productService.findPopularProducts(5))
                .thenReturn(popularProducts);

        when(productViewHistoryService
                .findRecentAvailableProducts(1L, 5))
                .thenReturn(recentlyViewedProducts);

        when(categoryService.findHomeCategories())
                .thenReturn(categories);

        HomeController controller = new HomeController(
                announcementService,
                productService,
                categoryService,
                productViewHistoryService);

        CustomUserDetails userDetails = new CustomUserDetails(
                1L,
                "user1",
                "password",
                true,
                Collections.emptyList());

        Model model = new ConcurrentModel();

        String view = controller.index(userDetails, model);

        assertEquals("index", view);

        assertEquals(
                "user1",
                model.getAttribute("username"));

        assertEquals(
                announcements,
                model.getAttribute("announcements"));

        assertEquals(
                latestProducts,
                model.getAttribute("latestProducts"));

        assertEquals(
                popularProducts,
                model.getAttribute("popularProducts"));

        assertEquals(
                categories,
                model.getAttribute("categories"));

        assertEquals(
                recentlyViewedProducts,
                model.getAttribute("recentlyViewedProducts"));

        verify(announcementService)
                .findLatestPublished(5);

        verify(productService)
                .findLatestAvailableProducts(5);

        verify(productService)
                .findPopularProducts(5);

        verify(categoryService)
                .findHomeCategories();

        verify(productViewHistoryService)
                .findRecentAvailableProducts(1L, 5);

    }


    @Test
    void guestsSeeTheTopPageWithoutNameOrHistory() {

        when(announcementService.findLatestPublished(5))
                .thenReturn(List.of());
        when(productService.findLatestAvailableProducts(5))
                .thenReturn(List.of());
        when(productService.findPopularProducts(5))
                .thenReturn(List.of());
        when(categoryService.findHomeCategories())
                .thenReturn(List.of());

        HomeController controller = new HomeController(
                announcementService,
                productService,
                categoryService,
                productViewHistoryService);

        Model model = new ConcurrentModel();

        assertEquals("index", controller.index(null, model));
        assertEquals(null, model.getAttribute("username"));
        assertEquals(List.of(), model.getAttribute("recentlyViewedProducts"));
        org.mockito.Mockito.verifyNoInteractions(productViewHistoryService);
    }
}
