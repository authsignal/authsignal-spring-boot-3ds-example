package com.example.acs;

import com.authsignal.AuthsignalClient;
import com.authsignal.model.TrackAttributes;
import com.authsignal.model.TrackRequest;
import com.authsignal.model.TrackResponse;
import com.authsignal.model.UserActionState;
import com.authsignal.model.ValidateChallengeRequest;
import com.authsignal.model.ValidateChallengeResponse;
import com.authsignal.model.VerificationMethodType;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The ACS side of the flow. State lives in memory to keep the example small; a real ACS keeps it
 * in its transaction store.
 */
@Service
public class AcsService {

    public static final String ACTION = "acsChallenge";
    static final Duration HANDOFF_TTL = Duration.ofMinutes(2);

    private static final Logger log = LoggerFactory.getLogger(AcsService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** One 3DS challenge. {@code transStatus} is null until the challenge finishes. */
    public static final class Challenge {
        public final Payment payment;
        public final String token;
        public final boolean hasPasskey;
        private volatile String transStatus;

        Challenge(Payment payment, String token, boolean hasPasskey) {
            this.payment = payment;
            this.token = token;
            this.hasPasskey = hasPasskey;
        }

        public String transStatus() {
            return transStatus;
        }
    }

    private record Handoff(String transId, Instant expiresAt) {}

    private final AuthsignalClient authsignal;
    private final Clock clock;
    private final Map<String, Challenge> challenges = new ConcurrentHashMap<>();
    private final Map<String, Handoff> handoffs = new ConcurrentHashMap<>();

    public AcsService(AuthsignalClient authsignal, Clock clock) {
        this.authsignal = authsignal;
        this.clock = clock;
    }

    /**
     * AReq → ARes. Tracks the action with the payment as custom data and the dynamic-linking key.
     * Returns the 3DS transStatus: C (challenge), Y (frictionless) or N.
     */
    public String authenticate(Payment payment) throws Exception {
        TrackAttributes attributes = new TrackAttributes();
        attributes.email = payment.email();
        attributes.idempotencyKey = payment.idempotencyKey();
        attributes.custom = payment.customData();

        TrackRequest request = new TrackRequest();
        request.userId = payment.userId();
        request.action = ACTION;
        request.attributes = attributes;

        TrackResponse response = authsignal.track(request).get();
        if (response.state == UserActionState.ALLOW) return "Y";
        if (response.state != UserActionState.CHALLENGE_REQUIRED) return "N";

        boolean hasPasskey = response.enrolledVerificationMethods != null
                && Arrays.asList(response.enrolledVerificationMethods).contains(VerificationMethodType.PASSKEY);
        challenges.put(payment.id(), new Challenge(payment, response.token, hasPasskey));
        return "C";
    }

    public Optional<Challenge> challenge(String transId) {
        return Optional.ofNullable(challenges.get(transId));
    }

    /**
     * Validates the token returned by the browser SDK after a passkey, SPC or OTP challenge.
     * Y only if Authsignal says the challenge succeeded AND it was for this exact payment.
     * The first result wins: a challenge can't be completed twice.
     */
    public String complete(String transId, String resultToken) {
        Challenge challenge = challenges.get(transId);
        if (challenge == null) return "N";
        synchronized (challenge) {
            if (challenge.transStatus == null) {
                challenge.transStatus = validate(challenge.payment, resultToken) ? "Y" : "N";
            }
            return challenge.transStatus;
        }
    }

    private boolean validate(Payment payment, String resultToken) {
        ValidateChallengeRequest request = new ValidateChallengeRequest();
        request.token = resultToken;
        request.userId = payment.userId();
        request.action = ACTION;
        try {
            ValidateChallengeResponse response = authsignal.validateChallenge(request).get();
            if (response.state != UserActionState.CHALLENGE_SUCCEEDED) return false;
            if (!payment.idempotencyKey().equals(response.idempotencyKey)) {
                log.warn("Token for transaction {} was issued for a different payment", payment.id());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("validateChallenge failed for transaction {}: {}", payment.id(), e.getMessage());
            return false;
        }
    }

    /** A random, short-lived reference for the QR code. The Authsignal token itself never leaves the server here. */
    public String createHandoff(String transId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String ref = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        handoffs.put(ref, new Handoff(transId, clock.instant().plus(HANDOFF_TTL)));
        return ref;
    }

    /** Single use: the reference is removed on first redemption, whether or not it has expired. */
    public Optional<Challenge> redeemHandoff(String ref) {
        Handoff handoff = handoffs.remove(ref);
        if (handoff == null || clock.instant().isAfter(handoff.expiresAt())) return Optional.empty();
        return challenge(handoff.transId()).filter(c -> c.transStatus() == null);
    }
}
