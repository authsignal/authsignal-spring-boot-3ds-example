package com.example.acs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * A mock merchant checkout. In real 3DS the merchant's 3DS Server sends the AReq to the ACS
 * through the card scheme's Directory Server; here it calls the ACS service directly.
 */
@Controller
public class MerchantController {

    private static final Pattern AMOUNT = Pattern.compile("\\d{1,9}\\.\\d{2}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private final AcsService acs;
    private final String acsBaseUrl;
    private final String merchantBaseUrl;

    public MerchantController(AcsService acs,
            @Value("${acs.base-url}") String acsBaseUrl,
            @Value("${merchant.base-url}") String merchantBaseUrl) {
        this.acs = acs;
        this.acsBaseUrl = acsBaseUrl;
        this.merchantBaseUrl = merchantBaseUrl;
    }

    @GetMapping("/")
    public String checkout() {
        return "checkout";
    }

    @PostMapping("/merchant/pay")
    public String pay(@RequestParam String email, @RequestParam String amount, @RequestParam String currency,
            @RequestParam String card, Model model) throws Exception {
        // The browser checks these too, but the ACS sends them to Authsignal and the SPC dialog.
        if (!AMOUNT.matcher(amount).matches() || !CURRENCY.matcher(currency).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid amount or currency");
        }
        // An ACS identifies the cardholder from the card number. The demo uses the email as the user ID.
        // SPC rejects a payeeOrigin that isn't HTTPS. It's optional, so a local http run leaves it out.
        String payeeOrigin = merchantBaseUrl.startsWith("https://") ? merchantBaseUrl : null;
        Payment payment = Payment.create(email.trim().toLowerCase(), email.trim(), amount, currency,
                "Demo Store", payeeOrigin, card);
        String transStatus = acs.authenticate(payment);

        model.addAttribute("payment", payment);
        model.addAttribute("transStatus", transStatus);
        if ("C".equals(transStatus)) {
            model.addAttribute("challengeUrl", acsBaseUrl + "/acs/challenge/" + payment.id());
        }
        return "checkout";
    }

    /**
     * notificationURL: the challenge iframe posts the CRes here when it finishes. The browser could
     * alter the CRes, so the result shown comes from the ACS (in production: the RReq via the DS).
     */
    @PostMapping("/merchant/notify")
    public String notify(@RequestParam String cres, Model model) {
        String transId;
        try {
            JsonNode json = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(cres));
            transId = json.path("acsTransID").asText();
        } catch (Exception e) {
            transId = "";
        }
        String transStatus = acs.challenge(transId).map(AcsService.Challenge::transStatus).orElse("N");
        model.addAttribute("transStatus", transStatus == null ? "N" : transStatus);
        return "notify";
    }
}
