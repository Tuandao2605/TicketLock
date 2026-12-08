package com.ticketlock.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.session.data.redis.namespace=ticketlock:test:mockmvc")
@AutoConfigureMockMvc
@Transactional
class RoleAuthorizationTests {
    @Autowired MockMvc mvc;

    @Test
    void anonymousCannotAccessCustomerBookingApi() throws Exception {
        mvc.perform(get("/api/v1/bookings")).andExpect(status().isUnauthorized());
    }

    @Test
    void customerCanReadBookingsButCannotUseAdminEventApi() throws Exception {
        mvc.perform(get("/api/v1/bookings").with(user(UUID.randomUUID().toString()).roles("CUSTOMER")))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/events").with(user("customer").roles("CUSTOMER")).with(csrf())
                        .contentType("application/json").content("{\"name\":\"Role test\",\"description\":\"\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCanUseAdminEventApiButCannotUseCustomerBookingApi() throws Exception {
        mvc.perform(post("/api/v1/events").with(user("admin").roles("ADMIN")).with(csrf())
                        .contentType("application/json").content("{\"name\":\"Role test\",\"description\":\"\"}"))
                .andExpect(status().isCreated());
        mvc.perform(get("/api/v1/bookings").with(user("admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
    }
}
