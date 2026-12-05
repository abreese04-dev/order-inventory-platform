package dev.orderplatform.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Creates the first admin account from configuration, if configured and not already present. */
@Component
class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final BootstrapAdminProperties properties;
    private final UserRepository users;
    private final AuthService authService;

    AdminBootstrap(BootstrapAdminProperties properties, UserRepository users, AuthService authService) {
        this.properties = properties;
        this.users = users;
        this.authService = authService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (isBlank(properties.email()) || isBlank(properties.password())) {
            return;
        }
        if (users.existsByEmail(AuthService.normalize(properties.email()))) {
            return;
        }
        authService.register(properties.email(), properties.password(), Role.ADMIN);
        log.info("Bootstrap admin account created");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    @ConfigurationProperties("app.bootstrap-admin")
    record BootstrapAdminProperties(String email, String password) {
    }
}
