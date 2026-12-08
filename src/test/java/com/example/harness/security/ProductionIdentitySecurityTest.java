package com.example.harness.security;

import com.example.harness.HarnessApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionIdentitySecurityTest {

    @Test
    void developmentProfileRegistersDevelopmentResolverAndPreservesLocalIdentity() {
        try (ConfigurableApplicationContext context = start(
                new Class<?>[0], "development")) {
            PrincipalResolver resolver = context.getBean(PrincipalResolver.class);

            assertInstanceOf(DevelopmentPrincipalResolver.class, resolver);
            Principal principal = resolver.resolvePrincipal();
            assertEquals("development-local", principal.id());
            assertEquals(Principal.IdentitySource.DEVELOPMENT, principal.identitySource());
            assertFalse(context.containsBean("productionPrincipalResolver"));
        }
    }

    @Test
    void productionProfileWithoutTrustedSourceFailsStartup() {
        RuntimeException error = assertThrows(
                RuntimeException.class,
                () -> start(new Class<?>[0], "production"));

        assertTrue(messageChain(error).contains(
                ProductionPrincipalResolver.MISSING_SOURCE_MESSAGE));
    }

    @Test
    void productionProfileUsesTrustedSourceAndDoesNotRegisterDevelopmentResolver() {
        try (ConfigurableApplicationContext context = start(
                new Class<?>[]{TrustedIdentityConfiguration.class}, "production")) {
            PrincipalResolver resolver = context.getBean(PrincipalResolver.class);

            assertInstanceOf(ProductionPrincipalResolver.class, resolver);
            Principal principal = resolver.resolvePrincipal();
            assertEquals("authenticated-user", principal.id());
            assertEquals(Principal.IdentitySource.TRUSTED_AUTHENTICATION,
                    principal.identitySource());
            assertFalse(context.containsBean("developmentPrincipalResolver"));
        }
    }

    @Test
    void productionAndDevelopmentProfilesCannotBeEnabledTogether() {
        RuntimeException error = assertThrows(
                RuntimeException.class,
                () -> start(
                        new Class<?>[]{TrustedIdentityConfiguration.class},
                        "production", "development"));

        assertTrue(messageChain(error).contains(
                ProductionPrincipalResolver.PROFILE_CONFLICT_MESSAGE));
    }

    @Test
    void productionRejectsAnAdditionalPrincipalResolver() {
        RuntimeException error = assertThrows(
                RuntimeException.class,
                () -> start(
                        new Class<?>[]{
                                TrustedIdentityConfiguration.class,
                                AdditionalResolverConfiguration.class
                        },
                        "production"));

        assertTrue(messageChain(error).contains(
                ProductionPrincipalResolver.RESOLVER_CONFLICT_MESSAGE));
    }

    @Test
    void productionRejectsBlankOrFailedIdentityWithoutDevelopmentFallback() {
        try (ConfigurableApplicationContext blankContext = start(
                new Class<?>[]{BlankIdentityConfiguration.class}, "production")) {
            SecurityAccessException blank = assertThrows(
                    SecurityAccessException.class,
                    () -> blankContext.getBean(PrincipalResolver.class).resolvePrincipal());
            assertEquals(SecurityErrorCode.PRINCIPAL_UNKNOWN, blank.error());
        }

        try (ConfigurableApplicationContext failedContext = start(
                new Class<?>[]{FailedIdentityConfiguration.class}, "production")) {
            SecurityAccessException failed = assertThrows(
                    SecurityAccessException.class,
                    () -> failedContext.getBean(PrincipalResolver.class).resolvePrincipal());
            assertEquals(SecurityErrorCode.PRINCIPAL_UNKNOWN, failed.error());
        }
    }

    @Test
    void concurrentProductionResolutionDoesNotReuseAnotherRequestsPrincipal() throws Exception {
        try (ConfigurableApplicationContext context = start(
                new Class<?>[]{ThreadLocalIdentityConfiguration.class}, "production")) {
            PrincipalResolver resolver = context.getBean(PrincipalResolver.class);
            ThreadLocalTrustedPrincipalSource source =
                    context.getBean(ThreadLocalTrustedPrincipalSource.class);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                Callable<List<String>> alice = resolveRepeatedly(
                        resolver, source, ready, start, "alice");
                Callable<List<String>> bob = resolveRepeatedly(
                        resolver, source, ready, start, "bob");
                Future<List<String>> aliceResult = workers.submit(alice);
                Future<List<String>> bobResult = workers.submit(bob);

                ready.await();
                start.countDown();

                assertEquals(100, aliceResult.get().stream()
                        .filter("alice"::equals).count());
                assertEquals(100, bobResult.get().stream()
                        .filter("bob"::equals).count());
            } finally {
                workers.shutdownNow();
            }
        }
    }

    private Callable<List<String>> resolveRepeatedly(
            PrincipalResolver resolver,
            ThreadLocalTrustedPrincipalSource source,
            CountDownLatch ready,
            CountDownLatch start,
            String principalId) {
        return () -> {
            source.set(principalId);
            ready.countDown();
            start.await();
            try {
                List<String> identities = new ArrayList<>();
                for (int i = 0; i < 100; i++) {
                    identities.add(resolver.resolvePrincipal().id());
                }
                return identities;
            } finally {
                source.clear();
            }
        };
    }

    private ConfigurableApplicationContext start(
            Class<?>[] additionalSources,
            String... profiles) {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(HarnessApplication.class)
                .web(WebApplicationType.NONE)
                .profiles(profiles)
                .properties(
                        "spring.main.banner-mode=off",
                        "spring.main.register-shutdown-hook=false",
                        "logging.level.root=ERROR");
        if (additionalSources.length > 0) {
            builder.sources(additionalSources);
        }
        return builder.run();
    }

    private String messageChain(Throwable error) {
        StringBuilder messages = new StringBuilder();
        Throwable current = error;
        while (current != null) {
            if (current.getMessage() != null) {
                messages.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }
        return messages.toString();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TrustedIdentityConfiguration {
        @Bean
        TrustedPrincipalSource trustedPrincipalSource() {
            return () -> "authenticated-user";
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BlankIdentityConfiguration {
        @Bean
        TrustedPrincipalSource trustedPrincipalSource() {
            return () -> " ";
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FailedIdentityConfiguration {
        @Bean
        TrustedPrincipalSource trustedPrincipalSource() {
            return () -> {
                throw new IllegalStateException("authentication backend offline");
            };
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ThreadLocalIdentityConfiguration {
        @Bean
        ThreadLocalTrustedPrincipalSource trustedPrincipalSource() {
            return new ThreadLocalTrustedPrincipalSource();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class AdditionalResolverConfiguration {
        @Bean
        PrincipalResolver additionalPrincipalResolver() {
            return () -> {
                throw new AssertionError("额外解析器不应进入生产调用链");
            };
        }
    }

    static final class ThreadLocalTrustedPrincipalSource implements TrustedPrincipalSource {
        private final ThreadLocal<String> currentPrincipal = new ThreadLocal<>();

        void set(String principalId) {
            currentPrincipal.set(principalId);
        }

        void clear() {
            currentPrincipal.remove();
        }

        @Override
        public String resolveAuthenticatedPrincipalId() {
            return currentPrincipal.get();
        }
    }
}
