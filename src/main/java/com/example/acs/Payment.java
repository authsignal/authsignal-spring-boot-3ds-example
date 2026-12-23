package com.example.acs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The transaction the cardholder is asked to approve. {@code id} doubles as the acsTransID. */
public record Payment(
        String id,
        String nonce,
        String userId,
        String email,
        String amount,
        String currency,
        String payeeName,
        String payeeOrigin,
        String instrumentDisplayName) {

    private static final SecureRandom RANDOM = new SecureRandom();

    public static Payment create(String userId, String email, String amount, String currency,
            String payeeName, String payeeOrigin, String instrumentDisplayName) {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        return new Payment(UUID.randomUUID().toString(), HexFormat.of().formatHex(nonce), userId, email,
                amount, currency, payeeName, payeeOrigin, instrumentDisplayName);
    }

    /**
     * PSD2 dynamic linking: a hash over the payment details. Authsignal stores it on the action and
     * returns it from validateChallenge, so the ACS can prove the approval was for this exact payment.
     * The nonce makes every payment unique, even two identical purchases.
     */
    public String idempotencyKey() {
        try {
            String json = new ObjectMapper().writeValueAsString(
                    Arrays.asList(id, nonce, amount, currency, payeeName, payeeOrigin));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Custom data on the action. Authsignal returns it from authentication-options to drive the SPC dialog. */
    public Map<String, Object> customData() {
        Map<String, Object> custom = new LinkedHashMap<>();
        custom.put("amount", amount);
        custom.put("currency", currency);
        custom.put("payeeName", payeeName);
        if (payeeOrigin != null) custom.put("payeeOrigin", payeeOrigin);
        custom.put("instrumentDisplayName", instrumentDisplayName);
        return custom;
    }
}
