package com.example.acs;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;

/** Pages and endpoints served by the ACS: the challenge iframe and the simulated bank app. */
@Controller
public class AcsController {

    private final AcsService acs;
    private final String tenantId;
    private final String clientUrl;
    private final String acsBaseUrl;
    private final String merchantBaseUrl;

    public AcsController(AcsService acs,
            @Value("${authsignal.tenant-id}") String tenantId,
            @Value("${authsignal.client-url}") String clientUrl,
            @Value("${acs.base-url}") String acsBaseUrl,
            @Value("${merchant.base-url}") String merchantBaseUrl) {
        this.acs = acs;
        this.tenantId = tenantId;
        this.clientUrl = clientUrl;
        this.acsBaseUrl = acsBaseUrl;
        this.merchantBaseUrl = merchantBaseUrl;
    }

    /** The challenge window (CReq). A real ACS receives the CReq as a form POST; a GET keeps the demo simple. */
    @GetMapping("/acs/challenge/{transId}")
    public String challenge(@PathVariable String transId, Model model, HttpServletResponse response) {
        AcsService.Challenge challenge = acs.challenge(transId).orElseThrow(AcsController::notFound);
        // The page runs SPC and WebAuthn inside the merchant's iframe. The merchant's iframe must
        // also delegate these features with its allow attribute.
        response.setHeader("Permissions-Policy",
                "payment=*, publickey-credentials-get=*, publickey-credentials-create=*");
        model.addAttribute("transId", transId);
        model.addAttribute("payment", challenge.payment);
        model.addAttribute("token", challenge.token);
        model.addAttribute("hasPasskey", challenge.hasPasskey);
        model.addAttribute("tenantId", tenantId);
        model.addAttribute("clientUrl", clientUrl);
        model.addAttribute("notificationUrl", merchantBaseUrl + "/merchant/notify");
        return "challenge";
    }

    @PostMapping("/acs/challenge/{transId}/complete")
    @ResponseBody
    public Map<String, String> complete(@PathVariable String transId, @RequestBody Map<String, String> body) {
        return result(transId, acs.complete(transId, body.get("token")));
    }

    /** Polled by the challenge page while the cardholder approves on another device. */
    @GetMapping("/acs/challenge/{transId}/status")
    @ResponseBody
    public Map<String, String> status(@PathVariable String transId) {
        AcsService.Challenge challenge = acs.challenge(transId).orElseThrow(AcsController::notFound);
        return challenge.transStatus() == null ? Map.of("transStatus", "pending") : result(transId, challenge.transStatus());
    }

    @PostMapping("/acs/challenge/{transId}/handoff")
    @ResponseBody
    public Map<String, String> handoff(@PathVariable String transId) {
        AcsService.Challenge challenge = acs.challenge(transId).orElseThrow(AcsController::notFound);
        // The second device can only approve with a passkey, so don't hand off to a cardholder without one.
        if (!challenge.hasPasskey) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No passkey enrolled for this cardholder");
        }
        return Map.of("url", acsBaseUrl + "/bank/approve#ref=" + acs.createHandoff(transId));
    }

    /**
     * The "bank app (simulated)" page on the second device. The reference sits in the URL
     * fragment, so it isn't sent in this request or logged, and the page redeems it with a POST.
     * Link previews and prefetchers therefore can't use it up.
     */
    @GetMapping("/bank/approve")
    public String bankApp(Model model) {
        model.addAttribute("tenantId", tenantId);
        model.addAttribute("clientUrl", clientUrl);
        return "bank";
    }

    @PostMapping("/bank/handoff")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> redeem(@RequestBody Map<String, String> body) {
        return acs.redeemHandoff(Objects.requireNonNullElse(body.get("ref"), ""))
                .map(c -> {
                    Map<String, Object> json = new LinkedHashMap<>();
                    json.put("transId", c.payment.id());
                    json.put("token", c.token);
                    json.put("amount", c.payment.amount());
                    json.put("currency", c.payment.currency());
                    json.put("payeeName", c.payment.payeeName());
                    json.put("instrumentDisplayName", c.payment.instrumentDisplayName());
                    return ResponseEntity.ok(json);
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.GONE)
                        .body(Map.of("error", "This approval link has expired or was already used.")));
    }

    /** The CRes the challenge page posts to the merchant's notificationURL. */
    private static Map<String, String> result(String transId, String transStatus) {
        Map<String, String> cres = Map.of(
                "messageType", "CRes",
                "messageVersion", "2.2.0",
                "acsTransID", transId,
                "transStatus", transStatus);
        try {
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(new ObjectMapper().writeValueAsString(cres).getBytes(StandardCharsets.UTF_8));
            return Map.of("transStatus", transStatus, "cres", encoded);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown transaction");
    }
}
