package com.apal.discoveryserver.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    // The registry credentials come from spring.security.user.name/password in
    // application.properties (overridable via the EUREKA_USERNAME / EUREKA_PASSWORD
    // environment variables), which Spring Boot turns into the default in-memory
    // user. Clients pass them inline in their serviceUrl:
    //     http://eureka:password@discovery-server:8761/eureka
    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        return http
                // Eureka clients are non-browser and cannot supply a CSRF token on
                // their registration POSTs to /eureka/**.
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        // left open so Prometheus can scrape the registry
                        .requestMatchers("/actuator/**").permitAll()
                        .anyRequest().authenticated())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}
