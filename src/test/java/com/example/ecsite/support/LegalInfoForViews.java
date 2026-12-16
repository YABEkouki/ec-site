package com.example.ecsite.support;

import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;

import com.example.ecsite.config.LegalInfo;

/**
 * Feature173: the customer header and footer read {@code ${@legalInfo...}}. View tests built with
 * {@code MockMvcBuilders.standaloneSetup} have no application beans, so they add it after build().
 */
public final class LegalInfoForViews {

    private LegalInfoForViews() {
    }

    public static LegalInfo legalInfo() {
        return new LegalInfo(new MockEnvironment()
                .withProperty("app.legal.shop-name", "ECサイト")
                .withProperty("app.legal.seller-name", "販売者")
                .withProperty("app.legal.representative", "責任者")
                .withProperty("app.legal.address", "所在地")
                .withProperty("app.legal.phone", "電話番号")
                .withProperty("app.legal.business-hours", "受付時間")
                .withProperty("app.legal.contact-email", "contact@example.com")
                .withProperty("app.legal.enacted-date", "制定日")
                .withProperty("app.order.change-deadline-time", "14:00"));
    }

    /** Call after MockMvcBuilders...build(), which gives the resolver its stub context. */
    public static void addTo(ThymeleafViewResolver views) {
        ((StaticListableBeanFactory) views.getApplicationContext().getAutowireCapableBeanFactory())
                .addBean("legalInfo", legalInfo());
    }
}
