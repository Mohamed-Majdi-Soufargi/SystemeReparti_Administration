package org.example.coordinator.service;

import org.example.coordinator.db.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * deploy/init.sql seeds password_hash = 'CHANGE_ME'. On startup each such row becomes BCrypt(username),
 * so the dev accounts (admin, alice, bob, carol) log in with password = username.
 */
@Component
public class UserSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(UserSeeder.class);

    private final UserRepository users;
    private final PasswordEncoder encoder;

    public UserSeeder(UserRepository users, PasswordEncoder encoder) {
        this.users = users;
        this.encoder = encoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (String username : users.placeholderUsernames()) {
            // Two coordinators may start together; the WHERE clause makes only one UPDATE win.
            if (users.replacePlaceholderHash(username, encoder.encode(username)) > 0) {
                log.info("Dev password seeded for '{}' (password = username)", username);
            }
        }
    }
}
