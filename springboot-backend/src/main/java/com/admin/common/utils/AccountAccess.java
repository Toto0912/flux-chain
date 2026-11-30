package com.admin.common.utils;

import com.admin.entity.User;
import com.admin.service.UserService;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public class AccountAccess {
    private final UserService users;

    public AccountAccess(UserService users) {
        this.users = users;
    }

    public User authenticate(String token) {
        return authenticate(token, false);
    }

    public User authenticate(String token, boolean allowInitialization) {
        if (!JwtUtil.validateToken(token)) return null;
        User user = users.getById(JwtUtil.getUserIdFromToken(token));
        return user != null && JwtUtil.currentCredential(token, user) && (allowInitialization || !Credentials.initializing(user)) && Objects.equals(user.getStatus(), 1) &&
                Objects.equals(user.getRoleId(), JwtUtil.getRoleIdFromToken(token)) ? user : null;
    }
}
