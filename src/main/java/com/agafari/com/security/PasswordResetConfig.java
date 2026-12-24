package com.agafari.com.security;

import com.agafari.com.email.EmailDeliveryExecutor;
import com.agafari.com.email.ResendEmailClient;
import com.agafari.com.email.ResendPasswordResetMailer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/** AGF-S2-13A wiring: the default (disabled) mailer and the background thread that delivers links. */
@Configuration
public class PasswordResetConfig {

    /** The Resend mailer when configured (AGF-S2-32), otherwise the disabled one. In -Pdemo builds the local demo outbox replaces it. */
    @Bean
    @ConditionalOnMissingBean(PasswordResetMailer.class)
    public PasswordResetMailer passwordResetMailer(ObjectProvider<ResendEmailClient> provider, @Value("${app.password-reset.token-ttl:30m}") Duration ttl) {
        ResendEmailClient client = provider.getIfAvailable(); // AGF-S2-32: present only when the provider is configured
        return client == null ? new DisabledPasswordResetMailer() : new ResendPasswordResetMailer(client, ttl);
    }

    /** Delivery runs in the background so a registered email is not slower to answer than an unknown one. */
    @Bean(destroyMethod = "drain")
    public EmailDeliveryExecutor passwordResetDeliveryExecutor() {
        return new EmailDeliveryExecutor("password-reset-delivery");
    }
}
