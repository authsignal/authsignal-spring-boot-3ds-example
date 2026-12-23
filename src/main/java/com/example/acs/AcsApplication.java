package com.example.acs;

import com.authsignal.AuthsignalClient;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class AcsApplication {

    public static void main(String[] args) {
        SpringApplication.run(AcsApplication.class, args);
    }

    @Bean
    AuthsignalClient authsignalClient(
            @Value("${authsignal.secret}") String secret,
            @Value("${authsignal.api-url}") String apiUrl) {
        return new AuthsignalClient(secret, apiUrl);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
