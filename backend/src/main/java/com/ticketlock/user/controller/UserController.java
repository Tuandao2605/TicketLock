package com.ticketlock.user.controller;

import com.ticketlock.user.dto.UserResponse;
import com.ticketlock.user.service.UserService;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/users")
@PreAuthorize("isAuthenticated()")
public class UserController {
    private final UserService users;

    public UserController(UserService users) {
        this.users = users;
    }

    @GetMapping("/me")
    public UserResponse me(Authentication authentication) {
        return users.currentProfile(owner(authentication));
    }

    @GetMapping("/{userId}")
    public UserResponse profile(@PathVariable("userId") UUID userId, Authentication authentication) {
        return users.profile(owner(authentication), userId);
    }

    private UUID owner(Authentication authentication) {
        try {
            return UUID.fromString(authentication.getName());
        } catch (IllegalArgumentException exception) {
            throw new AccessDeniedException("Invalid principal");
        }
    }
}
