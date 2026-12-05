package com.example.ecsite.service.orderchange;

/** What the card page of an order change needs: the public key, the flow's client secret and the return URL.
 * Feature154-C1: moved out of the removed legacy increase browser service; order edits and saved cards use it. */
public record OrderChangeCard(String publicKey,String clientSecret,String returnUrl){
    @Override public String toString(){return "OrderChangeCard[redacted]";}
}
