package com.agafari.com.email;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** AGF-S2-32 wiring: the startup check, and the provider client, which exists only when the provider is configured. */
@Configuration
public class EmailConfig {

    /** Runs before any ordinary bean is created, so a refused start never opens or migrates the database (PO E4). */
    @Bean
    static BeanFactoryPostProcessor emailSettingsStartupCheck(Environment env) {
        return beanFactory -> EmailSettings.from(env);
    }

    @Bean
    @ConditionalOnMissingBean(ResendEmailClient.class)
    @ConditionalOnProperty(name = "app.email.provider", havingValue = EmailSettings.PROVIDER)
    ResendEmailClient resendEmailClient(Environment env) {
        EmailSettings settings = EmailSettings.from(env);
        return new ResendEmailClient(ResendEmailClient.ENDPOINT, settings.apiKey(), settings.sender(), settings.replyTo());
    }
}
