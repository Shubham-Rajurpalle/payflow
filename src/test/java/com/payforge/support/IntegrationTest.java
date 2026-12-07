package com.payforge.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * One annotation for "start the whole application against real containers".
 * Spring reads annotations placed on an annotation ("meta-annotations"), so a
 * test class marked {@code @IntegrationTest} behaves as if it carried all four.
 *
 * Because every integration test uses exactly the same configuration, Spring's
 * test-context cache builds the application (and starts the containers) once
 * and reuses it for all of them.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ TestcontainersConfiguration.class, TestApi.class })
public @interface IntegrationTest {
}
