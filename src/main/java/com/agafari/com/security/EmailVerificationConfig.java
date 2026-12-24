package com.agafari.com.security;

import com.agafari.com.email.EmailDeliveryExecutor;
import com.agafari.com.email.ResendEmailClient;
import com.agafari.com.email.ResendEmailVerificationMailer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/** AGF-S2-22 wiring: the default (disabled) mailer and the background thread for links sent after registration. */
@Configuration
public class EmailVerificationConfig {

    /** The Resend mailer when configured (AGF-S2-32), otherwise the disabled one. The local demo outbox (-Pdemo) or a test mailer replaces it. */
    @Bean
    @ConditionalOnMissingBean(EmailVerificationMailer.class)
    public EmailVerificationMailer emailVerificationMailer(ObjectProvider<ResendEmailClient> provider, @Value("${app.email-verification.token-ttl:24h}") Duration ttl) {
        ResendEmailClient client = provider.getIfAvailable(); // AGF-S2-32: present only when the provider is configured
        return client == null ? new DisabledEmailVerificationMailer() : new ResendEmailVerificationMailer(client, ttl);
    }

    @Bean(destroyMethod = "drain")
    public EmailDeliveryExecutor emailVerificationDeliveryExecutor() {
        return new EmailDeliveryExecutor("email-verification-delivery");
    }
}
