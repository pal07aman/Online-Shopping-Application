package com.apal.orderservice.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class WebClientConfig {

    // Client side load balancing to manage the multiple instances of the inventory service and call the
    //
    // The ObservationRegistry has to be wired in by hand: declaring our own
    // WebClient.Builder bean replaces Spring Boot's auto-configured one, and with
    // it the customizer that normally adds instrumentation. Without this, calls to
    // inventory-service produce no client span and the trace stops at this service.
    @Bean
    @LoadBalanced
    public WebClient.Builder webClientBuilder(ObservationRegistry observationRegistry) {
        return WebClient.builder()
                .observationRegistry(observationRegistry);
    }
}
