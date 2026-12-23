package com.example.acs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.authsignal.AuthsignalClient;
import com.authsignal.model.TrackRequest;
import com.authsignal.model.TrackResponse;
import com.authsignal.model.UserActionState;
import com.authsignal.model.ValidateChallengeResponse;
import com.authsignal.model.VerificationMethodType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(
        controllers = {AcsController.class, MerchantController.class},
        properties = {"AUTHSIGNAL_SECRET=test-secret", "AUTHSIGNAL_TENANT_ID=test-tenant",
                "MERCHANT_BASE_URL=https://shop.example"})
@Import(AcsService.class)
class AcsFlowTest {

    static final Instant NOW = Instant.parse("2026-12-17T00:00:00Z");

    @Autowired MockMvc mvc;
    @MockBean AuthsignalClient authsignal;
    @MockBean Clock clock;

    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void stubAuthsignal() {
        TrackResponse track = new TrackResponse();
        track.state = UserActionState.CHALLENGE_REQUIRED;
        track.token = "action-token";
        when(authsignal.track(any())).thenReturn(CompletableFuture.completedFuture(track));
        when(clock.instant()).thenReturn(NOW);
    }

    Payment checkout() throws Exception {
        return (Payment) mvc.perform(post("/merchant/pay")
                        .param("email", "Jane@Example.com")
                        .param("amount", "149.00")
                        .param("currency", "USD")
                        .param("card", "Visa ••4242"))
                .andExpect(status().isOk())
                .andReturn().getModelAndView().getModel().get("payment");
    }

    String complete(Payment payment, String token) throws Exception {
        String body = mvc.perform(post("/acs/challenge/" + payment.id() + "/complete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("token", token))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("transStatus").asText();
    }

    void validateReturns(String idempotencyKey) {
        ValidateChallengeResponse validated = new ValidateChallengeResponse();
        validated.isValid = true;
        validated.state = UserActionState.CHALLENGE_SUCCEEDED;
        validated.idempotencyKey = idempotencyKey;
        when(authsignal.validateChallenge(any())).thenReturn(CompletableFuture.completedFuture(validated));
    }

    @Test
    void trackIsCalledWithPaymentCustomDataAndIdempotencyKey() throws Exception {
        Payment payment = checkout();

        ArgumentCaptor<TrackRequest> captor = ArgumentCaptor.forClass(TrackRequest.class);
        verify(authsignal).track(captor.capture());
        TrackRequest request = captor.getValue();

        assertThat(request.action).isEqualTo("acsChallenge");
        assertThat(request.userId).isEqualTo("jane@example.com");
        assertThat(request.attributes.custom).containsExactlyInAnyOrderEntriesOf(Map.of(
                "amount", "149.00",
                "currency", "USD",
                "payeeName", "Demo Store",
                "payeeOrigin", "https://shop.example",
                "instrumentDisplayName", "Visa ••4242"));

        String expectedKey = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                json.writeValueAsString(List.of(payment.id(), payment.nonce(), "149.00", "USD",
                        "Demo Store", "https://shop.example")).getBytes(StandardCharsets.UTF_8)));
        assertThat(request.attributes.idempotencyKey).isEqualTo(expectedKey);
    }

    @Test
    void validatedTokenForAnotherPaymentIsRejected() throws Exception {
        Payment approved = checkout();
        validateReturns(approved.idempotencyKey());
        assertThat(complete(approved, "result-token")).isEqualTo("Y");

        Payment other = checkout();
        validateReturns(approved.idempotencyKey());
        assertThat(complete(other, "result-token-for-first-payment")).isEqualTo("N");
    }

    void enrolledWithPasskey() {
        TrackResponse track = new TrackResponse();
        track.state = UserActionState.CHALLENGE_REQUIRED;
        track.token = "action-token";
        track.enrolledVerificationMethods = new VerificationMethodType[] {VerificationMethodType.PASSKEY};
        when(authsignal.track(any())).thenReturn(CompletableFuture.completedFuture(track));
    }

    @Test
    void handoffReferenceIsSingleUseAndExpires() throws Exception {
        enrolledWithPasskey();
        Payment payment = checkout();

        String ref = createHandoff(payment);
        redeem(ref).andExpect(status().isOk()).andExpect(jsonPath("$.token").value("action-token"));
        redeem(ref).andExpect(status().isGone());

        String late = createHandoff(payment);
        when(clock.instant()).thenReturn(NOW.plus(AcsService.HANDOFF_TTL).plusSeconds(1));
        redeem(late).andExpect(status().isGone()).andExpect(jsonPath("$.token").doesNotExist());
    }

    String createHandoff(Payment payment) throws Exception {
        String body = mvc.perform(post("/acs/challenge/" + payment.id() + "/handoff"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String url = json.readTree(body).get("url").asText();
        assertThat(url).doesNotContain("action-token");
        return url.substring(url.indexOf("#ref=") + "#ref=".length());
    }

    org.springframework.test.web.servlet.ResultActions redeem(String ref) throws Exception {
        return mvc.perform(post("/bank/handoff")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("ref", ref))));
    }

    @Test
    void challengePageSendsPermissionsPolicy() throws Exception {
        Payment payment = checkout();

        mvc.perform(get("/acs/challenge/" + payment.id()))
                .andExpect(status().isOk())
                .andExpect(header().string("Permissions-Policy", org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("payment=*"),
                        org.hamcrest.Matchers.containsString("publickey-credentials-get=*"),
                        org.hamcrest.Matchers.containsString("publickey-credentials-create=*"))));
    }

    @Test
    void handoffIsRefusedWithoutAPasskey() throws Exception {
        Payment payment = checkout();
        mvc.perform(post("/acs/challenge/" + payment.id() + "/handoff")).andExpect(status().isConflict());
    }

    @Test
    void redeemWithMissingRefIsGone() throws Exception {
        mvc.perform(post("/bank/handoff").contentType(MediaType.APPLICATION_JSON).content("{\"ref\":null}"))
                .andExpect(status().isGone());
    }

    @Test
    void malformedCresIsShownAsNotVerified() throws Exception {
        mvc.perform(post("/merchant/notify").param("cres", "undefined"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model()
                        .attribute("transStatus", "N"));
    }

    @Test
    void invalidAmountOrCurrencyIsRejectedBeforeTrack() throws Exception {
        mvc.perform(post("/merchant/pay").param("email", "a@example.com").param("amount", "1e9")
                        .param("currency", "USD").param("card", "Visa"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/merchant/pay").param("email", "a@example.com").param("amount", "10.00")
                        .param("currency", "usd<script>").param("card", "Visa"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(authsignal);
    }
}
