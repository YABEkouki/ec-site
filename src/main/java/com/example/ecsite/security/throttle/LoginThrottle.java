package com.example.ecsite.security.throttle;

import java.time.Clock;
import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.stereotype.Component;

import com.example.ecsite.security.throttle.AccountLoginFailures.Kind;

/**
 * Feature182: wraps the password check of one login form (docs/feature182/login-throttle.md).
 * <ul>
 * <li>A blocked IP is refused before the password is checked.</li>
 * <li>A wrong password counts against the IP and the account and gets the usual message, locked or not, so the
 * lock never tells a stranger that the account exists.</li>
 * <li>A right password on a locked account is refused with {@link LoginThrottledException}; only then is the
 * lock shown.</li>
 * </ul>
 * Locking a customer account or an IP logs WARN; locking an administrator account logs ERROR (the error alarm
 * mails the operators).
 */
@Component
public class LoginThrottle {
    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);

    /** Refused because of a lock; the login page shows the "try again later" message. */
    public static class LoginThrottledException extends LockedException {
        public LoginThrottledException() {
            super("Login temporarily locked");
        }
    }

    private final AccountLoginFailures accounts;
    private final IpLoginFailures ips;
    private final Clock clock;

    public LoginThrottle(AccountLoginFailures accounts, IpLoginFailures ips, Clock clock) {
        this.accounts = accounts;
        this.ips = ips;
        this.clock = clock;
    }

    public AuthenticationProvider wrap(AuthenticationProvider passwordCheck, Kind kind) {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication request) throws AuthenticationException {
                return LoginThrottle.this.authenticate(passwordCheck, kind, request);
            }

            @Override
            public boolean supports(Class<?> type) {
                return passwordCheck.supports(type);
            }
        };
    }

    Authentication authenticate(AuthenticationProvider passwordCheck, Kind kind, Authentication request) {
        String ip = request.getDetails() instanceof WebAuthenticationDetails d ? d.getRemoteAddress() : null;
        String username = request.getName();
        if (ip != null && ips.isBlocked(ip)) {
            throw new LoginThrottledException();
        }
        Authentication result;
        try {
            result = passwordCheck.authenticate(request);
        } catch (BadCredentialsException wrong) {
            failed(kind, username, ip, true);
            throw wrong;
        } catch (AuthenticationException other) {
            failed(kind, username, ip, false);
            throw other;
        }
        if (result == null) {
            return null;
        }
        if (accounts.isLocked(kind, username, now())) {
            throw new LoginThrottledException();
        }
        accounts.recordSuccess(kind, username);
        return result;
    }

    private void failed(Kind kind, String username, String ip, boolean wrongPassword) {
        if (ip != null) {
            var blockedUntil = ips.recordFailure(ip);
            if (blockedUntil != null) {
                log.warn("LOGIN_IP_LOCKED kind={} ip={} until={}", kind, ip, blockedUntil);
            }
        }
        if (!wrongPassword || username == null || username.isBlank()) {
            return;
        }
        var lock = accounts.recordFailure(kind, username, now());
        if (lock == null) {
            return;
        }
        if (kind == Kind.ADMIN) {
            log.error("LOGIN_ACCOUNT_LOCKED kind={} adminAccountId={} until={} ip={}", kind, lock.id(), lock.until(), ip);
        } else {
            log.warn("LOGIN_ACCOUNT_LOCKED kind={} userId={} until={} ip={}", kind, lock.id(), lock.until(), ip);
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }
}
