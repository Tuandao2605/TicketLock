package com.ticketlock.user.service;

import com.ticketlock.user.dto.UserResponse;
import com.ticketlock.user.mapper.UserMapper;
import com.ticketlock.user.repository.UserRepository;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class UserService {
    private final UserRepository users;
    private final UserMapper mapper;

    public UserService(UserRepository users, UserMapper mapper) {
        this.users = users;
        this.mapper = mapper;
    }

    public UserResponse currentProfile(UUID userId) {
        requireOwner(userId, userId);
        return users.findById(userId)
                .filter(user -> user.isEnabled())
                .map(mapper::toResponse)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    public UserResponse profile(UUID ownerId, UUID userId) {
        requireOwner(ownerId, userId);
        return users.findById(userId).filter(user -> user.isEnabled()).map(mapper::toResponse)
                .orElseThrow(() -> new AccessDeniedException("Profile ownership required"));
    }

    private void requireOwner(UUID ownerId, UUID userId) {
        if (ownerId == null || userId == null) throw new IllegalArgumentException("User IDs are required");
        if (!ownerId.equals(userId)) throw new AccessDeniedException("Profile ownership required");
    }
}
