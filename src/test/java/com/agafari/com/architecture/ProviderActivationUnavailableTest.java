package com.agafari.com.architecture;

import com.agafari.com.billing.Market;
import com.agafari.com.billing.PaymentOutcomeService;
import com.agafari.com.billing.ProviderActivationReadiness;
import com.agafari.com.billing.VerifiedPaymentRef;
import com.agafari.com.billing.port.BillingStrategy;
import com.agafari.com.billing.port.PaymentProviderClient;
import com.agafari.com.config.BillingFlags;
import com.agafari.com.config.BillingFlags.MarketFlags;
import com.agafari.com.config.FlagFacts;
import com.agafari.com.config.FlagMatrix;
import com.agafari.com.config.FlagMatrixValidator;
import com.agafari.com.jpa.entity.BusinessSubscription;
import com.agafari.com.subscription.SubscriptionLifecycle;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGF SUB-R4-02, rewritten by SUB-R4-10 (PO rulings R4-09 D1 and R3). SUB-R4-10 makes the paid commands reachable inside
 * the application, through one path only: the {@code inbox.process} handler → {@code PaymentOutcomeService}. Real PROVIDER
 * activation stays impossible because of an intentional restriction ({@link ProviderActivationReadiness}), not only
 * because provider secrets or adapter beans happen to be missing. The Spring-level half is
 * {@code ProviderActivationReachabilityTest}.
 */
class ProviderActivationUnavailableTest {

    private static final String OUTCOME_SERVICE = "billing/PaymentOutcomeService.java";
    private static final String HANDLER = "billing/InboxProcessHandler.java";
    private static final String EXCEPTIONS = "billing/ExceptionService.java";
    /** AGF SUB-R5-03: the renewal half of the same outcome path, reached only from {@code PaymentOutcomeService} (checked below). */
    private static final String RENEWALS = "billing/RenewalOutcomes.java";

    @Test
    void theEntitysFactoriesAreKnown() {
        List<String> factories = Arrays.stream(BusinessSubscription.class.getDeclaredMethods())
                .filter(m -> Modifier.isStatic(m.getModifiers()) && !m.isSynthetic() && m.getReturnType() == BusinessSubscription.class)
                .map(Method::getName).toList();
        assertThat(factories).containsExactlyInAnyOrder("manual", "owner", "trial", "provider");
    }

    @Test
    void theEntitysSourceCantBeSet() {
        assertThat(Arrays.stream(BusinessSubscription.class.getMethods()).map(Method::getName)).doesNotContain("setSource");
    }

    @Test
    void theLifecycleCommandsAreKnown() {
        List<String> commands = Arrays.stream(SubscriptionLifecycle.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && !m.isSynthetic()).map(Method::getName).distinct().toList();
        assertThat(commands).containsExactlyInAnyOrder("startOwnerFree", "recordManual", "requireAdminPeriodEditable", "applyAdminChange", "changeTransitionDate",
                "startTrial", "replace", "expireTrialIfDue", "endGrandfathered", "applyScheduledCancel", "applyScheduledDowngrade", "materialize",
                "activatePaid", "renew", "markPastDue", "replacePaid",
                "endForFailedPayment", "paidWithinGrace", "graceEnd"); // AGF SUB-R5-03
    }

    @Test
    void theEvidencePointerCantBeBuiltOutsideBilling() {
        for (Constructor<?> c : VerifiedPaymentRef.class.getDeclaredConstructors()) assertThat(Modifier.isPublic(c.getModifiers()) || Modifier.isProtected(c.getModifiers())).as(c.toString()).isFalse();
    }

    @Test
    void onlyThePaymentOutcomeServiceWritesTheLedger() throws IOException {
        assertThat(offenders(code -> {
            String lower = code.toLowerCase();
            return lower.contains("'provider'") || lower.contains("subscriptionsource.provider.name()") || lower.contains("insert into payment")
                    || lower.contains("insert into billing_invoice");
        }, OUTCOME_SERVICE, RENEWALS, "billing/RefundSettlementService.java",
                "billing/ProviderCancellationSyncHandler.java" /* AGF SUB-R5-04-A: reads PROVIDER rows only; its own write ban is asserted below */,
                "billing/DiscontinuedRenewalSweepHandler.java" /* AGF SUB-R5-04-B: reads PROVIDER rows only; same write ban */))
                .as("AGF SUB-R5-07 (S-D): settlement writes only the verified REFUND row").isEmpty();
        assertThat(offenders(code -> (code.toLowerCase().contains("cancellationsynchandler") || code.toLowerCase().contains("class discontinuedrenewalsweephandler")) && java.util.regex.Pattern.compile("(insert into|update|delete from) (payment|billing_invoice|business_subscription|refund_request|scheduled_change)\\b")
                .matcher(code.toLowerCase()).find())).as("AGF SUB-R5-04-A/B: the cancellation sync and the discontinued sweep never write the ledger, the row or the change").isEmpty();
        assertThat(offenders(code -> withoutComments(code).contains(".verifyRefund("), "billing/RefundSettlementService.java", "billing/port/GuardedProviderClient.java"))
                .as("SUB-R5-07: only settlement re-fetches refunds").isEmpty();
        assertThat(offenders(code -> code.toLowerCase().contains("insert into refund_request"), "billing/RefundService.java")).as("SUB-R4-13: one refund-request writer").isEmpty();
        assertThat(offenders(code -> withoutComments(code).contains(".submitRefund(") || withoutComments(code).contains(".findRefund("),
                "billing/RefundService.java", "billing/port/GuardedProviderClient.java")).as("SUB-R4-13: only RefundService calls the provider about refunds").isEmpty();
        assertThat(offenders(code -> code.toLowerCase().contains("insert into billing_exception"), EXCEPTIONS)).as("SUB-R4-11: one exception writer").isEmpty();
        assertThat(offenders(code -> code.toLowerCase().contains("insert into subscription_period"), "jpa/repository/BusinessSubscriptionRepository.java")).isEmpty();
    }

    @Test
    void onlyThePaymentOutcomeServiceBuildsEvidenceOrCallsAPaidCommand() throws IOException {
        assertThat(offenders(code -> code.contains("new VerifiedPaymentRef(") || code.contains(".activatePaid(") || code.contains(".renew(") || code.contains(".replacePaid("),
                OUTCOME_SERVICE, RENEWALS)).isEmpty();
        // AGF SUB-R5-03: the event-driven failure path (addendum §5) is the only production caller of markPastDue and endForFailedPayment
        assertThat(offenders(code -> code.contains(".markPastDue(") || code.contains(".endForFailedPayment("), "subscription/SubscriptionLifecycle.java", RENEWALS)).isEmpty();
        assertThat(offenders(code -> code.contains("BusinessSubscription.provider("), "subscription/SubscriptionLifecycle.java")).isEmpty();
    }

    @Test
    void onlyTheInboxHandlerAndAnExceptionReplayCallThePaymentOutcomeService() throws IOException {
        assertThat(offenders(code -> withoutComments(code).contains("PaymentOutcomeService"), OUTCOME_SERVICE, HANDLER, EXCEPTIONS, "billing/RefundService.java",
                "billing/ReconciliationService.java", "billing/RenewalSweep.java", RENEWALS,
                "billing/RefundSettlementService.java")).isEmpty(); // AGF SUB-R5-07: settlement only reads the billing gate, as RefundService does
        // AGF SUB-R5-03: the renewal path is entered only from PaymentOutcomeService, so inbox.process stays the one way in
        assertThat(offenders(code -> withoutComments(code).contains("RenewalOutcomes"), OUTCOME_SERVICE, RENEWALS)).as("only PaymentOutcomeService calls RenewalOutcomes").isEmpty();
        assertThat(offenders(code -> java.util.regex.Pattern.compile("outcomes\\.(process|replay)\\(").matcher(withoutComments(code)).find(), HANDLER, EXCEPTIONS))
                .as("SUB-R4-13: RefundService only reads the billing gate").isEmpty();
        assertThat(offenders(code -> java.util.regex.Pattern.compile("\\.replay\\([^)]").matcher(withoutComments(code)).find(), EXCEPTIONS, "controller/AdminBillingExceptionController.java")).as("SUB-R4-11: replay only from an exception").isEmpty();
    }

    /**
     * Realigned by AGF SUB-R5-01 (PO-authorized Stripe scaffolding): the only production adapter is the Stripe skeleton, and
     * its only wiring sits behind {@code app.billing.stripe.enabled=true} (off by default). Without that switch no provider
     * strategy exists (the Spring-level half, {@code ProviderActivationReachabilityTest}, is unchanged), and even with it
     * real activation stays refused by {@link ProviderActivationReadiness}.
     */
    @Test
    void noProductionProviderAdapterOrStrategyBeanExistsExceptTheSwitchedOffStripeScaffolding() throws IOException {
        assertThat(offenders(code -> code.contains("extends GuardedProviderClient") || code.contains("implements PaymentProviderClient"), "billing/port/GuardedProviderClient.java", STRIPE_ADAPTER)).isEmpty();
        for (Class<?> strategy : List.of(com.agafari.com.billing.EtBillingStrategy.class, com.agafari.com.billing.UsBillingStrategy.class)) {
            assertThat(strategy.isAnnotationPresent(Component.class) || strategy.isAnnotationPresent(Service.class)).as(strategy + " is not a bean").isFalse();
        }
        assertThat(offenders(code -> code.contains("@Bean") && (code.contains(BillingStrategy.class.getSimpleName()) || code.contains(PaymentProviderClient.class.getSimpleName())), STRIPE_CONFIGURATION)).isEmpty();
        String wiring = Files.readString(Path.of("src/main/java/com/agafari/com", STRIPE_CONFIGURATION));
        assertThat(wiring).as("SUB-R5-01: the Stripe wiring exists only behind its off-by-default switch")
                .contains("@ConditionalOnProperty(prefix = \"app.billing.stripe\", name = \"enabled\", havingValue = \"true\")").doesNotContain("matchIfMissing");
    }

    private static final String STRIPE_ADAPTER = "billing/stripe/StripeProviderClient.java";
    private static final String STRIPE_CONFIGURATION = "billing/stripe/StripeConfiguration.java";

    @Test
    void activationReadinessIsAnIntentionalRestrictionWithTheOpenGatesNamed() {
        assertThat(ProviderActivationReadiness.ready()).isFalse();
        assertThat(String.join("|", ProviderActivationReadiness.openGates())).contains("R7b").contains("SUB-R4-11").contains("SUB-R4-13")
                .contains("SUB-R4-14").contains("SUB-R4-16").contains("unattributable").contains("identity").contains("Full mutation")
                .as("AD-7 closed (register §88)").doesNotContain("AD-7");
    }

    @Test
    void billingStaysRefusedEvenWhenEveryOtherRequirementIncludingSecretsIsMet() {
        BillingFlags flags = new BillingFlags(true, true, true, new MarketFlags(true, true, false, false), new MarketFlags(true, true, false, false));
        FlagFacts everything = new FlagFacts(true, true, true, true, true, true, true);

        assertThat(FlagMatrix.violations(flags, true, everything)).as("the flag matrix alone would allow it").isEmpty();
        assertThat(FlagMatrixValidator.violations(flags, true, everything)).hasSize(2)
                .allMatch(v -> v.contains("billing-enabled") && v.contains("provider activation readiness") && v.contains("R7b") && !v.contains("AD-7"));
    }

    @Test
    void theOutcomeServiceIgnoresTheBillingFlagWhileActivationIsNotReady() {
        BillingFlags on = new BillingFlags(true, true, true, new MarketFlags(true, true, false, false), new MarketFlags(true, true, false, false));
        PaymentOutcomeService service = new PaymentOutcomeService(null, null, null, null, null, null, null, null, null, null, on, null, null);

        assertThat(service.billingActive(Market.US)).isFalse();
        assertThat(service.billingActive(Market.ET)).isFalse();
    }

    @Test
    void theTestOnlySwitchesAreNeverCalledFromProduction() throws IOException {
        assertThat(offenders(code -> code.lines().anyMatch(l -> l.contains("setBillingEnabled(") && !l.contains("public void setBillingEnabled(")))).isEmpty();
    }

    private static String withoutComments(String code) {
        return String.join("\n", code.lines().filter(l -> !l.strip().startsWith("*") && !l.strip().startsWith("/*") && !l.strip().startsWith("//")).toList());
    }

    private static List<Path> offenders(Predicate<String> matches, String... allowed) throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            return files.filter(p -> p.toString().endsWith(".java")).filter(p -> Arrays.stream(allowed).noneMatch(p::endsWith)).filter(p -> {
                try {
                    return matches.test(Files.readString(p));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
        }
    }
}
