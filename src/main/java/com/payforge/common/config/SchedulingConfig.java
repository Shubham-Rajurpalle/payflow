package com.payforge.common.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on @Scheduled methods. Without @EnableScheduling the annotation is silently
 * ignored. Disabled in tests so no background job runs by itself.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfig {

}
