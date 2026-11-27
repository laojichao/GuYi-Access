package com.guyi.access.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guyi.access.util.ClientIpUtil;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class RateLimitFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);


    /**
     * Upper bound on tracked client addresses. The map is keyed by client IP, so without a cap an
     * attacker rotating source addresses (or a large IPv6 range) could grow it without limit: the
     * periodic cleanup only runs every 5 minutes and keeps every entry created in the current minute.
     * When the cap is hit the whole map is dropped, which can only make limiting stricter.
     */
    private static final int MAX_TRACKED_CLIENTS = 100_000;

    @Value("${app.rate-limit.max-requests:60}")
    private int maxRequests;

    @Value("${app.rate-limit.login-max-requests:5}")
    private int loginMaxRequests;

    @Value("${app.trust-proxy:false}")
    private boolean trustProxy;

    private final Map<String, RateEntry> rateMap = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("HHmm");
    private final AtomicLong lastCleanup = new AtomicLong(System.currentTimeMillis());

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {

        HttpServletRequest httpReq = (HttpServletRequest) request;
        HttpServletResponse httpRes = (HttpServletResponse) response;
        // Normalize matrix parameters and trailing slashes: Spring MVC maps "/api/verify;x" to
        // "/api/verify", but the raw request URI would not equal the literal below and the limiter
        // would be skipped.
        String path = httpReq.getRequestURI();
        int semicolon = path.indexOf(';');
        if (semicolon >= 0) {
            path = path.substring(0, semicolon);
        }
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }

        boolean isLogin = "/api/auth/login".equals(path);
        boolean isVerify = "/api/verify".equals(path);
        // The install endpoint stays open until the first administrator exists, so it gets the
        // strict limit as well - it was previously unlimited.
        boolean isInstall = "/api/admin/install".equals(path);
        // Changing the password verifies the old password with BCrypt; without a limit a stolen
        // token could brute-force it to persist access.
        boolean isPasswordChange = "/api/admin/password".equals(path);
        if (isLogin || isVerify || isInstall || isPasswordChange) {
            String clientIp = getClientIp(httpReq);
            String currentMinute = MINUTE_FMT.format(LocalDateTime.now());
            int limit = (isLogin || isInstall || isPasswordChange) ? loginMaxRequests : maxRequests;

            // Bounded memory: a flood of distinct source addresses must not grow the map forever.
            // Dropping everything is safe - it only resets counters, so nobody is let past the limit.
            if (rateMap.size() >= MAX_TRACKED_CLIENTS) {
                log.warn("Rate-limit table reached {} entries; resetting counters", rateMap.size());
                rateMap.clear();
            }

            RateEntry entry = rateMap.compute(clientIp, (key, existing) -> {
                if (existing == null || !existing.minute.equals(currentMinute)) {
                    return new RateEntry(currentMinute, new AtomicInteger(1));
                }
                existing.count.incrementAndGet();
                return existing;
            });

            if (entry.count.get() > limit) {
                httpRes.setStatus(429);
                httpRes.setContentType("application/json;charset=UTF-8");
                httpRes.getWriter().write(objectMapper.writeValueAsString(
                        Map.of("code", 429, "msg", "Too Many Requests - 请稍后重试")));
                return;
            }

            // Periodic cleanup: evict stale entries every 5 minutes
            long now = System.currentTimeMillis();
            long last = lastCleanup.get();
            if (now - last > 300_000 && lastCleanup.compareAndSet(last, now)) {
                cleanupStaleEntries(currentMinute);
            }
        }

        chain.doFilter(request, response);
    }

    private void cleanupStaleEntries(String currentMinute) {
        Iterator<Map.Entry<String, RateEntry>> it = rateMap.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RateEntry> e = it.next();
            if (!e.getValue().minute.equals(currentMinute)) {
                it.remove();
            }
        }
    }

    private String getClientIp(HttpServletRequest request) {
        return ClientIpUtil.resolve(request, trustProxy);
    }

    private static class RateEntry {
        String minute;
        AtomicInteger count;

        RateEntry(String minute, AtomicInteger count) {
            this.minute = minute;
            this.count = count;
        }
    }
}
