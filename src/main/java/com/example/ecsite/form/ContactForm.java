package com.example.ecsite.form;

import com.example.ecsite.service.contact.ContactCategory;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Feature184-A: the contact form. {@code website} is a honeypot: hidden from people, filled in by some robots. */
public class ContactForm {

    @NotBlank(message = "お名前を入力してください")
    @Size(max = 100, message = "お名前は100文字以内で入力してください")
    private String name;

    @NotBlank(message = "メールアドレスを入力してください")
    @Email(message = "メールアドレスの形式で入力してください")
    @Size(max = 254, message = "メールアドレスは254文字以内で入力してください")
    private String email;

    @NotNull(message = "お問い合わせの種類を選んでください")
    private ContactCategory category;

    @Pattern(regexp = "^$|^[0-9]{1,18}$", message = "注文番号は数字で入力してください")
    private String orderNumber;

    @NotBlank(message = "お問い合わせの内容を入力してください")
    @Size(max = 2000, message = "お問い合わせの内容は2000文字以内で入力してください")
    private String body;

    private String website;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
    public ContactCategory getCategory() { return category; }
    public void setCategory(ContactCategory category) { this.category = category; }
    public String getOrderNumber() { return orderNumber; }
    public void setOrderNumber(String orderNumber) { this.orderNumber = orderNumber; }
    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }
    public String getWebsite() { return website; }
    public void setWebsite(String website) { this.website = website; }
}
