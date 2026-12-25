package com.enterprise.portal.controller.view;

import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.repository.mongo.OrderAuditLogRepository;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.ProductMapper;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Server-side Thymeleaf view controller for the Backoffice Admin Portal ({@code /admin/**}).
 */
@Controller
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminViewController {

    private static final Logger log = LoggerFactory.getLogger(AdminViewController.class);
    private static final int RECENT_PRODUCTS_LIMIT = 5;

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;
    private final OrderAuditLogRepository orderAuditLogRepository;
    private final ProductMapper productMapper;

    @GetMapping({"", "/"})
    public String index() {
        return "redirect:/admin/dashboard";
    }

    @GetMapping("/login")
    public String loginPage(Authentication authentication) {
        // Chỉ redirect sang dashboard khi đã có quyền Backoffice, tránh vòng lặp redirect cho ROLE_CUSTOMER
        if (hasBackofficeRole(authentication)) {
            return "redirect:/admin/dashboard";
        }
        return "admin/login";
    }

    @GetMapping("/dashboard")
    public String dashboardPage(@AuthenticationPrincipal PortalUserDetails principal, Model model) {
        populateCommonAttributes(principal, "dashboard", "Dashboard", model);
        // Dùng chung 1 Page query vừa lấy 5 sản phẩm mới nhất vừa tận dụng totalElements, tránh dư câu COUNT(*)
        Page<Product> recentPage = productRepository.findAll(
                PageRequest.of(0, RECENT_PRODUCTS_LIMIT, Sort.by(Sort.Direction.DESC, "id")));
        List<ProductResponse> recentProducts = recentPage.getContent().stream()
                .map(productMapper::toResponse)
                .toList();
        model.addAttribute("totalProducts", recentPage.getTotalElements());
        model.addAttribute("totalOrders", orderRepository.count());
        model.addAttribute("totalAuditLogs", countAuditLogsSafely());
        model.addAttribute("recentProducts", recentProducts);
        return "admin/dashboard";
    }

    @GetMapping("/products")
    public String productsPage(@AuthenticationPrincipal PortalUserDetails principal, Model model) {
        populateCommonAttributes(principal, "products", "Products", model);
        return "admin/products";
    }

    @GetMapping("/orders")
    public String ordersPage(@AuthenticationPrincipal PortalUserDetails principal, Model model) {
        populateCommonAttributes(principal, "orders", "Orders", model);
        return "admin/orders";
    }

    @GetMapping("/403")
    public String accessDeniedPage(
            @AuthenticationPrincipal PortalUserDetails principal,
            HttpServletResponse response,
            Model model) {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        model.addAttribute("currentUserDisplayName", resolveDisplayName(principal));
        return "admin/403";
    }

    private void populateCommonAttributes(
            PortalUserDetails principal,
            String activePage,
            String pageTitle,
            Model model) {
        model.addAttribute("activePage", activePage);
        model.addAttribute("pageTitle", pageTitle);
        model.addAttribute("currentUserDisplayName", resolveDisplayName(principal));
        model.addAttribute("isAdmin", principal != null && principal.getRoleCodes().contains(Role.ROLE_ADMIN));
    }

    private long countAuditLogsSafely() {
        try {
            return orderAuditLogRepository.count();
        } catch (DataAccessException ex) {
            // MongoDB không khả dụng vẫn giữ Dashboard hoạt động ở trạng thái degraded
            log.warn("Failed to count MongoDB audit logs for dashboard (degraded): traceId={}, reason={}",
                    MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
            return -1L;
        }
    }

    private static String resolveDisplayName(PortalUserDetails principal) {
        if (principal == null) {
            return "Guest";
        }
        String fullName = principal.getFullName();
        if (fullName != null && !fullName.isBlank()) {
            return fullName;
        }
        return principal.getUsername();
    }

    private static boolean hasBackofficeRole(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String role = authority.getAuthority();
            if (Role.ROLE_ADMIN.equals(role) || Role.ROLE_STAFF.equals(role)) {
                return true;
            }
        }
        return false;
    }
}
