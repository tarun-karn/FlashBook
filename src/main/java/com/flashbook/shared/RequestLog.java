package com.flashbook.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@Order(-110) // Before Spring Security so rejected requests also get a trace ID.
public class RequestLog extends OncePerRequestFilter {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(RequestLog.class);
    public static final String HEADER = "X-Trace-Id";

    public static String traceId() {
        return MDC.get("traceId");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = UUID.randomUUID().toString();
        response.setHeader(HEADER, id);
        long start = System.nanoTime();
        try (var ignored = MDC.putCloseable("traceId", id)) {
            boolean completed = false;
            try {
                chain.doFilter(request, response);
                completed = true;
            } finally {
                int status = completed ? response.getStatus() : 500;
                // Never log raw URLs, query strings, credentials, headers or payloads.
                if (status >= 400 || !request.getRequestURI().startsWith("/actuator/health")) {
                    Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                    String route = pattern == null ? "unmapped" : pattern.toString();
                    long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    var event = status >= 500 ? log.atError() : log.atInfo();
                    event.addKeyValue("method", request.getMethod())
                            .addKeyValue("route", route)
                            .addKeyValue("status", status)
                            .addKeyValue("durationMs", ms)
                            .log("http_request");
                }
            }
        }
    }
}
