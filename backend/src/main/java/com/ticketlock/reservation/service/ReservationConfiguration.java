package com.ticketlock.reservation.service;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
class ReservationConfiguration {
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    Clock reservationClock() { return Clock.systemUTC(); }
}
