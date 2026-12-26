package com.agafari.com.exception;

import com.agafari.com.subscription.IllegalTransitionException;
import com.agafari.com.security.AppUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.UUID;

/**
 * Maps every exception to a consistent, sanitized {@link ApiError} (AGF-S1-10).
 * Client errors return safe, fixed messages; unexpected errors return only a traceId,
 * and the full stack trace is logged under that traceId.
 */
@RestControllerAdvice
@Slf4j
public class ApiExceptionHandler {

    // ---------- domain errors (messages are written by the application and safe to return) ----------

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ApiError> bad(BadRequestException e) {
        return domain(HttpStatus.BAD_REQUEST, e);
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<ApiError> forb(ForbiddenException e) {
        return domain(HttpStatus.FORBIDDEN, e);
    }

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ApiError> nf(NotFoundException e) {
        return domain(HttpStatus.NOT_FOUND, e);
    }

    @ExceptionHandler(AccountInactiveException.class)
    public ResponseEntity<ApiError> accountInactive(AccountInactiveException e) {
        log.info("event=api.account_inactive");
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiError.of(HttpStatus.FORBIDDEN, AccountInactiveException.CODE, e.getMessage()));
    }

    @ExceptionHandler(RateLimitedException.class)
    public ResponseEntity<ApiError> rateLimited(RateLimitedException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.getRetryAfterSeconds()))
                .body(ApiError.of(HttpStatus.TOO_MANY_REQUESTS, RateLimitedException.CODE, e.getMessage()));
    }

    // AGF-S2-69
    @ExceptionHandler(AdminTwoStepException.class)
    public ResponseEntity<ApiError> adminTwoStep(AdminTwoStepException e) {
        return ResponseEntity.status(e.getStatus()).body(ApiError.of(e.getStatus(), e.getCode(), e.getMessage()));
    }

    // AGF-S2-13A
    @ExceptionHandler(PasswordResetLinkException.class)
    public ResponseEntity<ApiError> resetLink(PasswordResetLinkException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiError.of(HttpStatus.BAD_REQUEST, PasswordResetLinkException.CODE, e.getMessage()));
    }

    @ExceptionHandler(PasswordResetUnavailableException.class)
    public ResponseEntity<ApiError> resetUnavailable(PasswordResetUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiError.of(HttpStatus.SERVICE_UNAVAILABLE, PasswordResetUnavailableException.CODE, e.getMessage()));
    }

    // AGF-S2-22
    @ExceptionHandler(EmailVerificationLinkException.class)
    public ResponseEntity<ApiError> verifyLink(EmailVerificationLinkException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiError.of(HttpStatus.BAD_REQUEST, EmailVerificationLinkException.CODE, e.getMessage()));
    }

    /** AGF BE-6 (register §56). */
    @ExceptionHandler(PublishDryRunRefusedException.class)
    public ResponseEntity<ApiError> publishDryRunRefused(PublishDryRunRefusedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, e.code(), e.getMessage()));
    }

    /** AGF BE-4 (register §52 B-8). */
    @ExceptionHandler(PlanRequiredToPublishException.class)
    public ResponseEntity<ApiError> planRequiredToPublish(PlanRequiredToPublishException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, PlanRequiredToPublishException.CODE, e.getMessage()));
    }

    @ExceptionHandler(EmailNotVerifiedException.class)
    public ResponseEntity<ApiError> emailNotVerified(EmailNotVerifiedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiError.of(HttpStatus.FORBIDDEN, EmailNotVerifiedException.CODE, e.getMessage()));
    }

    @ExceptionHandler(EmailDeliveryFailedException.class)
    public ResponseEntity<ApiError> emailDeliveryFailed(EmailDeliveryFailedException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiError.of(HttpStatus.SERVICE_UNAVAILABLE, EmailDeliveryFailedException.CODE, e.getMessage()));
    }

    @ExceptionHandler(StorageUnavailableException.class)
    public ResponseEntity<ApiError> storageUnavailable(StorageUnavailableException e) {
        log.warn("event=storage.unavailable errorClass={}", e.getCause().getClass().getSimpleName()); // never the key or address
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiError.of(HttpStatus.SERVICE_UNAVAILABLE, StorageUnavailableException.CODE, e.getMessage()));
    }

    @ExceptionHandler(EmailVerificationUnavailableException.class)
    public ResponseEntity<ApiError> emailVerificationUnavailable(EmailVerificationUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiError.of(HttpStatus.SERVICE_UNAVAILABLE, EmailVerificationUnavailableException.CODE, e.getMessage()));
    }

    // AGF E4-M2
    @ExceptionHandler(ConfigVersionConflictException.class)
    public ResponseEntity<ApiError> configVersionConflict(ConfigVersionConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, ConfigVersionConflictException.CODE, e.getMessage()));
    }

    // AGF-S2-41
    @ExceptionHandler(MenuPaletteVersionConflictException.class)
    public ResponseEntity<ApiError> menuPaletteVersionConflict(MenuPaletteVersionConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, MenuPaletteVersionConflictException.CODE, e.getMessage()));
    }

    // AGF-S2-62
    @ExceptionHandler(MenuColorsVersionConflictException.class)
    public ResponseEntity<ApiError> menuColorsVersionConflict(MenuColorsVersionConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, MenuColorsVersionConflictException.CODE, e.getMessage()));
    }

    // AGF E4-M3
    @ExceptionHandler(MonetizationNotConfiguredException.class)
    public ResponseEntity<ApiError> monetizationNotConfigured(MonetizationNotConfiguredException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiError.of(HttpStatus.BAD_REQUEST, MonetizationNotConfiguredException.CODE, e.getMessage()));
    }

    @ExceptionHandler(SubscriptionExistsException.class)
    public ResponseEntity<ApiError> subscriptionExists(SubscriptionExistsException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, SubscriptionExistsException.CODE, e.getMessage()));
    }

    @ExceptionHandler(SubscriptionVersionConflictException.class)
    public ResponseEntity<ApiError> subscriptionVersionConflict(SubscriptionVersionConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, SubscriptionVersionConflictException.CODE, e.getMessage()));
    }

    // AGF E4-M4
    @ExceptionHandler({PlanRequestExistsException.class, PlanRequestPendingException.class, PlanRequestVersionConflictException.class,
            PlanNotEnabledException.class})
    public ResponseEntity<ApiError> planRequestConflict(RuntimeException e) {
        String code = switch (e) {
            case PlanRequestExistsException x -> PlanRequestExistsException.CODE;
            case PlanRequestPendingException x -> PlanRequestPendingException.CODE;
            case PlanRequestVersionConflictException x -> PlanRequestVersionConflictException.CODE;
            default -> PlanNotEnabledException.CODE;
        };
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, code, e.getMessage()));
    }

    // AGF E4-M5
    @ExceptionHandler({TrialEndedException.class, TrialAlreadyUsedException.class})
    public ResponseEntity<ApiError> trialConflict(RuntimeException e) {
        String code = e instanceof TrialEndedException ? TrialEndedException.CODE : TrialAlreadyUsedException.CODE;
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, code, e.getMessage()));
    }

    // AGF SUB-R2-03 (R-4)
    @ExceptionHandler(ProviderPeriodManagedByBillingException.class)
    public ResponseEntity<ApiError> providerPeriod(ProviderPeriodManagedByBillingException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, ProviderPeriodManagedByBillingException.CODE, e.getMessage()));
    }

    // AGF SUB-R2-03: a change the transition table doesn't permit (the exception's own message stays in the logs)
    @ExceptionHandler(IllegalTransitionException.class)
    public ResponseEntity<ApiError> illegalTransition(IllegalTransitionException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of(HttpStatus.CONFLICT, IllegalTransitionException.CODE, "This subscription can't be changed this way."));
    }

    // AGF E4-M7
    @ExceptionHandler({AdVersionConflictException.class, AdArchivedException.class})
    public ResponseEntity<ApiError> adConflict(RuntimeException e) {
        String code = e instanceof AdArchivedException ? AdArchivedException.CODE : AdVersionConflictException.CODE;
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, code, e.getMessage()));
    }

    @ExceptionHandler({AdSuspendedException.class, RestaurantAdLimitException.class})
    public ResponseEntity<ApiError> restaurantAdConflict(RuntimeException e) {
        String code = e instanceof AdSuspendedException ? AdSuspendedException.CODE : RestaurantAdLimitException.CODE;
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, code, e.getMessage()));
    }

    @ExceptionHandler(RestaurantAdsNotEntitledException.class)
    public ResponseEntity<ApiError> restaurantAdsNotEntitled(RestaurantAdsNotEntitledException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiError.of(HttpStatus.FORBIDDEN, RestaurantAdsNotEntitledException.CODE, e.getMessage()));
    }

    // AGF Self-Service Phase A
    @ExceptionHandler(ScheduledChangeRefusedException.class)
    public ResponseEntity<ApiError> scheduledChangeRefused(ScheduledChangeRefusedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, ScheduledChangeRefusedException.CODE, e.getMessage()));
    }

    /** AGF BE-1: an owner's free-trial start refused. */
    @ExceptionHandler(OwnerTrialRefusedException.class)
    public ResponseEntity<ApiError> ownerTrialRefused(OwnerTrialRefusedException e) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.status(), e.code(), e.getMessage()));
    }

    @ExceptionHandler(SelfServiceRefusedException.class)
    public ResponseEntity<ApiError> selfServiceRefused(SelfServiceRefusedException e) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.status(), e.code(), e.getMessage()));
    }

    // AGF SUB-R4-11
    @ExceptionHandler(BillingExceptionRefusedException.class)
    public ResponseEntity<ApiError> billingExceptionRefused(BillingExceptionRefusedException e) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.status(), e.code(), e.getMessage()));
    }

    @ExceptionHandler(BillingPortalRefusedException.class)
    public ResponseEntity<ApiError> billingPortalRefused(BillingPortalRefusedException e) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.status(), e.code(), e.getMessage()));
    }

    @ExceptionHandler(CheckoutRefusedException.class)
    public ResponseEntity<ApiError> checkoutRefused(CheckoutRefusedException e) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.status(), e.code(), e.getMessage()));
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<ApiError> conf(ConflictException e) {
        return domain(HttpStatus.CONFLICT, e);
    }

    // ---------- request errors (framework messages are replaced with fixed, safe text) ----------

    // AGF-S2-12 CR1: service-level field rules
    @ExceptionHandler(FieldValidationException.class)
    public ResponseEntity<ApiError> fieldRules(FieldValidationException e) {
        List<ApiError.FieldErrorDetail> fields = e.fieldErrors().entrySet().stream()
                .map(f -> new ApiError.FieldErrorDetail(f.getKey(), f.getValue()))
                .toList();
        log.info("event=api.validation_failed fields={}", fields.stream().map(ApiError.FieldErrorDetail::field).toList());
        return ResponseEntity.badRequest().body(ApiError.validation(fields));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> validation(MethodArgumentNotValidException e) {
        List<ApiError.FieldErrorDetail> fields = e.getBindingResult().getFieldErrors().stream()
                .map(f -> new ApiError.FieldErrorDetail(f.getField(), f.getDefaultMessage()))
                .toList();
        log.info("event=api.validation_failed fields={}", fields.stream().map(ApiError.FieldErrorDetail::field).toList());
        return ResponseEntity.badRequest().body(ApiError.validation(fields));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> unreadable(HttpMessageNotReadableException e) {
        return client(HttpStatus.BAD_REQUEST, "Malformed JSON request");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> typeMismatch(MethodArgumentTypeMismatchException e) {
        return client(HttpStatus.BAD_REQUEST, "Invalid value for parameter '" + e.getName() + "'");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiError> missingParameter(MissingServletRequestParameterException e) {
        return client(HttpStatus.BAD_REQUEST, "Missing required parameter '" + e.getParameterName() + "'");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> methodNotSupported(HttpRequestMethodNotSupportedException e) {
        HttpHeaders headers = new HttpHeaders();
        if (e.getSupportedHttpMethods() != null) {
            headers.setAllow(e.getSupportedHttpMethods());
        }
        log.info("event=api.method_not_supported method={}", e.getMethod());
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).headers(headers)
                .body(ApiError.of(HttpStatus.METHOD_NOT_ALLOWED, "Request method '" + e.getMethod() + "' is not supported"));
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ApiError> notFound(Exception e) {
        return client(HttpStatus.NOT_FOUND, "Resource not found");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiError> handleDataIntegrity(DataIntegrityViolationException e) {
        // Constraint names and offending values stay in the logs only
        log.warn("event=api.data_integrity_violation error={}", e.getMostSpecificCause().getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(HttpStatus.CONFLICT, "Request conflicts with existing data"));
    }

    // ---------- everything else ----------

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unknown(Exception e, HttpServletRequest request) {
        // Other Spring web errors (e.g. 415 unsupported media type) keep their status with a generic message
        if (e instanceof ErrorResponse er && er.getStatusCode().is4xxClientError()) {
            HttpStatusCode status = er.getStatusCode();
            HttpStatus known = HttpStatus.resolve(status.value());
            return client(status, known != null ? known.getReasonPhrase() : "Request error");
        }
        String traceId = UUID.randomUUID().toString();
        // AGF-S1-16: traceId, endpoint and caller (ids only, never the email) for troubleshooting
        AppUserDetails caller = currentCaller();
        log.error("event=api.unexpected_error traceId={} method={} path={} userId={} businessId={}", traceId,
                request.getMethod(), request.getRequestURI(),
                caller != null ? caller.getId() : "-", caller != null ? caller.getBusinessId() : "-", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiError.unexpected(traceId));
    }

    private static AppUserDetails currentCaller() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return (auth != null && auth.getPrincipal() instanceof AppUserDetails user) ? user : null;
    }

    private ResponseEntity<ApiError> domain(HttpStatus status, RuntimeException e) {
        log.info("event=api.domain_error status={} message={}", status.value(), e.getMessage());
        return ResponseEntity.status(status).body(ApiError.of(status, e.getMessage()));
    }

    private ResponseEntity<ApiError> client(HttpStatusCode status, String message) {
        log.info("event=api.client_error status={} message={}", status.value(), message);
        return ResponseEntity.status(status).body(ApiError.of(status, message));
    }
}
