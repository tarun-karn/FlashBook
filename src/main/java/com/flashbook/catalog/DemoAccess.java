package com.flashbook.catalog;

import com.flashbook.booking.BookingController;
import com.flashbook.shared.ApiException;
import org.springframework.beans.factory.ObjectProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.net.InetAddress;

// Local-only substitute until Spring Security and JWT authentication are implemented.
@Configuration
@Profile("demo")
class DemoAccess implements WebMvcConfigurer, HandlerInterceptor {
    private final String admin;
    private final String customer;
    private final JdbcClient db;
    private final CustomerLookup customers;

    // Integration tests can supply isolated test principals without a client-controlled user ID.
    public interface CustomerLookup {
        Long resolve(String authorization);
    }

    DemoAccess(@Value("${DEMO_ADMIN_TOKEN}") String admin,
               @Value("${DEMO_CUSTOMER_TOKEN}") String customer, JdbcClient db,
               ObjectProvider<CustomerLookup> customerLookup) {
        if (admin.isBlank() || customer.isBlank() || admin.equals(customer)) {
            throw new IllegalArgumentException("Set distinct demo tokens.");
        }
        this.admin = "Bearer " + admin;
        this.customer = "Bearer " + customer;
        this.db = db;
        this.customers = customerLookup.getIfAvailable(() -> token -> {
            if (!this.customer.equals(token)) return null;
            return db.sql("SELECT id FROM users WHERE email='customer@flashbook.invalid' AND role='CUSTOMER'")
                    .query(Long.class).optional().orElse(null);
        });
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!(handler instanceof HandlerMethod endpoint)) return true;
        boolean restricted = endpoint.getBeanType() == AdminCatalogController.class;
        boolean booking = endpoint.getBeanType() == BookingController.class;
        if (!restricted && !booking && endpoint.getBeanType() != EventController.class) return true;
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            throw new ApiException(403, "ROLE_FORBIDDEN", "Demo access is local only.");
        }
        String token = request.getHeader("Authorization");
        Long owner = customers.resolve(token);
        if (!admin.equals(token) && owner == null) {
            throw new ApiException(401, "AUTH_REQUIRED", "A local demo token is required.");
        }
        if (booking) {
            if (owner == null) throw new ApiException(403, "ROLE_FORBIDDEN", "Customer access required.");
            request.setAttribute("customerId", owner);
        }
        if (restricted) {
            if (!admin.equals(token)) {
                throw new ApiException(403, "ROLE_FORBIDDEN", "Administrator access required.");
            }
            long id = db.sql("""
                    SELECT id FROM users WHERE email='admin@flashbook.invalid'
                    AND role='ADMIN' AND blocked_at IS NULL
                    """).query(Long.class).optional().orElseThrow(() ->
                    new ApiException(403, "ROLE_FORBIDDEN", "Demo administrator unavailable."));
            request.setAttribute("adminId", id);
        }
        return true;
    }
}
