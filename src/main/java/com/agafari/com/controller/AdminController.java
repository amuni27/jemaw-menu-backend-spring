package com.agafari.com.controller;

import com.agafari.com.dto.response.AdminAuditPage;
import com.agafari.com.dto.response.AdminSummary;
import com.agafari.com.exception.BadRequestException;
import com.agafari.com.exception.NotFoundException;
import com.agafari.com.dto.response.OwnerActivityPage;
import com.agafari.com.jpa.repository.AdminAuditEventRepository;
import com.agafari.com.jpa.repository.OwnerActivityEventRepository;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.security.AdminAuthService;
import com.agafari.com.security.CurrentUser;
import com.agafari.com.service.OwnerActivityService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AGF E4-M1: Super Admin APIs. {@code SecurityConfig} requires the database-backed ADMIN role for {@code /api/admin/**};
 * nothing here changes or deletes audit events.
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private static final int MAX_PAGE_SIZE = 100;

    private final CurrentUser currentUser;
    private final UserRepository users;
    private final AdminAuditEventRepository auditEvents;
    private final OwnerActivityEventRepository ownerActivity;

    @GetMapping("/me")
    public ResponseEntity<AdminSummary> me() {
        return ResponseEntity.ok(AdminAuthService.summary(
                users.findById(currentUser.userId()).orElseThrow(() -> new NotFoundException("User not found"))));
    }

    @GetMapping("/audit-events")
    public ResponseEntity<AdminAuditPage> auditEvents(@RequestParam(defaultValue = "0") int page,
                                                      @RequestParam(defaultValue = "50") int size) {
        requirePage(page, size);
        var result = auditEvents.findAllByOrderByOccurredAtDesc(PageRequest.of(page, size));
        var items = result.getContent().stream().map(e -> new AdminAuditPage.Item(e.getId(), e.getOccurredAt(), e.getActorLabel(),
                e.getAction(), e.getTargetType(), e.getTargetId(), e.getOutcome(), e.getDetail())).toList();
        return ResponseEntity.ok(new AdminAuditPage(items, page, size, result.getTotalElements()));
    }

    /** AGF-S2-67: what one restaurant's owner changed, newest first (entries of the last 12 months). AGF-S2-68: optionally one group of actions. */
    @GetMapping("/businesses/{businessId}/activity")
    public ResponseEntity<OwnerActivityPage> ownerActivity(@PathVariable String businessId, @RequestParam(required = false) String group,
                                                           @RequestParam(defaultValue = "0") int page,
                                                           @RequestParam(defaultValue = "50") int size) {
        requirePage(page, size);
        if (group != null && !OwnerActivityService.GROUPS.containsKey(group)) {
            throw new BadRequestException("group must be account, prices, publishing or deletes");
        }
        var pages = PageRequest.of(page, size);
        var result = group == null ? ownerActivity.findByBusinessIdOrderByOccurredAtDescIdDesc(businessId, pages)
                : ownerActivity.findByBusinessIdAndActionInOrderByOccurredAtDescIdDesc(businessId, OwnerActivityService.GROUPS.get(group), pages);
        var items = result.getContent().stream().map(e -> new OwnerActivityPage.Item(e.getId(), e.getOccurredAt(), e.getActorLabel(), e.getAction(),
                e.getTargetType(), e.getTargetId(), e.getTargetName(), e.getOldValue(), e.getNewValue())).toList();
        return ResponseEntity.ok(new OwnerActivityPage(items, page, size, result.getTotalElements()));
    }

    private static void requirePage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new BadRequestException("page must be 0 or more and size between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
