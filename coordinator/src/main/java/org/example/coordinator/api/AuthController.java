package org.example.coordinator.api;

import org.example.common.dto.LoginRequest;
import org.example.common.dto.LoginResponse;
import org.example.coordinator.db.UserRepository;
import org.example.coordinator.db.UserRow;
import org.example.coordinator.security.JwtService;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** POST /api/auth/login (contracts section 6): username + password in, JWT out. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;

    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
    }

    @PostMapping("/login")
    public LoginResponse login(@RequestBody LoginRequest request) {
        if (request == null || isBlank(request.username()) || isBlank(request.password())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION", "username and password are required");
        }
        UserRow user = users.findByUsername(request.username()).orElse(null);
        if (user == null || !encoder.matches(request.password(), user.passwordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Bad username or password");
        }
        return new LoginResponse(jwt.issue(user), user.role(), user.departmentId());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
