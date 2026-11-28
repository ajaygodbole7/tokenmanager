/*
 * Copyright 2026 ajaygodbole7
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ajaygodbole7.tokenmanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * refreshThreshold vs. token lifetime. The lifetime is only known from the server's
 * expires_in, so the threshold is clamped per token to half the lifetime rather than
 * validated up front. Without the clamp, threshold >= lifetime would make every
 * getToken() go to the server.
 */
class TokenManagerRefreshThresholdTest extends AbstractMockServerTest {

  private static final String WARNING_FRAGMENT = "exceeds half the token lifetime";

  private CollectingAppender appender;
  private LoggerConfig loggerConfig;
  private LoggerContext loggerContext;
  private MutableClock clock;

  @BeforeEach
  void attachAppender() {
    clock = new MutableClock(Instant.now());
    loggerContext = (LoggerContext) LogManager.getContext(false);
    Configuration config = loggerContext.getConfiguration();
    loggerConfig = config.getLoggerConfig(OAuth2TokenManager.class.getName());
    appender = new CollectingAppender();
    appender.start();
    config.addAppender(appender);
    loggerConfig.addAppender(appender, null, null);
    loggerContext.updateLoggers();
  }

  @AfterEach
  void detachAppender() {
    loggerConfig.removeAppender(appender.getName());
    loggerContext.updateLoggers();
    appender.stop();
  }

  private OAuth2TokenManager managerWithThreshold(Duration threshold) {
    return new OAuth2TokenManager(TokenConfig.builder()
        .tokenEndpoint(mockWebServer.url(TOKEN_ENDPOINT).toString())
        .clientId("threshold-" + UUID.randomUUID())
        .clientSecret("secret")
        .httpTimeout(HTTP_TIMEOUT)
        .refreshThreshold(threshold)
        .clock(clock)
        .httpClient(httpClient)
        .build());
  }

  private long thresholdWarnings() {
    return appender.messages().stream().filter(m -> m.contains(WARNING_FRAGMENT)).count();
  }

  @Test
  void thresholdLongerThanLifetimeIsClampedToHalfLifetime() {
    // 60s threshold, 30s tokens -> effective threshold 15s.
    try (OAuth2TokenManager mgr = managerWithThreshold(Duration.ofSeconds(60))) {
      mockWebServer.enqueue(successResponse("t1", 30));
      mockWebServer.enqueue(successResponse("t2", 30));

      assertThat(mgr.getToken()).isEqualTo("t1");
      assertThat(mgr.getToken()).as("served from cache, not refreshed").isEqualTo("t1");

      clock.advance(Duration.ofSeconds(14));
      assertThat(mgr.getToken()).isEqualTo("t1");
      assertThat(mockWebServer.getRequestCount()).isEqualTo(1);

      clock.advance(Duration.ofSeconds(2)); // 16s in: inside the clamped 15s window
      assertThat(mgr.getToken()).isEqualTo("t2");
      assertThat(mockWebServer.getRequestCount()).isEqualTo(2);

      assertThat(thresholdWarnings()).as("warning is logged once, not per refresh").isEqualTo(1);
    }
  }

  @Test
  void thresholdBetweenHalfLifetimeAndLifetimeIsClamped() {
    // 20s threshold, 30s tokens -> clamped to 15s (unclamped would refresh at 10s in).
    try (OAuth2TokenManager mgr = managerWithThreshold(Duration.ofSeconds(20))) {
      mockWebServer.enqueue(successResponse("t1", 30));

      mgr.getToken();
      clock.advance(Duration.ofSeconds(12));

      assertThat(mgr.getToken()).isEqualTo("t1");
      assertThat(mockWebServer.getRequestCount()).isEqualTo(1);
      assertThat(thresholdWarnings()).isEqualTo(1);
    }
  }

  @Test
  void thresholdAtExactlyHalfLifetimeIsUsedAsConfigured() {
    try (OAuth2TokenManager mgr = managerWithThreshold(Duration.ofSeconds(15))) {
      mockWebServer.enqueue(successResponse("t1", 30));
      mockWebServer.enqueue(successResponse("t2", 30));

      mgr.getToken();
      clock.advance(Duration.ofSeconds(14));
      assertThat(mgr.getToken()).isEqualTo("t1");

      clock.advance(Duration.ofSeconds(2));
      assertThat(mgr.getToken()).isEqualTo("t2");
      assertThat(thresholdWarnings()).isZero();
    }
  }

  @Test
  void thresholdWellBelowLifetimeIsUnchangedAndDoesNotWarn() {
    try (OAuth2TokenManager mgr = managerWithThreshold(Duration.ofSeconds(30))) {
      mockWebServer.enqueue(successResponse("t1", 3600));
      mockWebServer.enqueue(successResponse("t2", 3600));

      mgr.getToken();
      clock.advance(Duration.ofSeconds(3569));
      assertThat(mgr.getToken()).isEqualTo("t1");

      clock.advance(Duration.ofSeconds(2)); // 29s left: inside the configured 30s
      assertThat(mgr.getToken()).isEqualTo("t2");
      assertThat(thresholdWarnings()).isZero();
    }
  }

  @Test
  void effectiveThresholdIsMinOfConfiguredAndHalfLifetime() {
    try (OAuth2TokenManager mgr = managerWithThreshold(Duration.ofSeconds(30))) {
      Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
      assertThat(mgr.effectiveRefreshThreshold(
          new OAuth2Token("a", OAuth2TokenType.BEARER, t0, t0.plusSeconds(3600), null)))
          .isEqualTo(Duration.ofSeconds(30));
      assertThat(mgr.effectiveRefreshThreshold(
          new OAuth2Token("a", OAuth2TokenType.BEARER, t0, t0.plusSeconds(40), null)))
          .isEqualTo(Duration.ofSeconds(20));
      assertThat(mgr.effectiveRefreshThreshold(
          new OAuth2Token("a", OAuth2TokenType.BEARER, t0, t0.plusSeconds(1), null)))
          .isEqualTo(Duration.ofMillis(500));
    }
  }

  private static final class CollectingAppender extends AbstractAppender {
    private final List<String> messages = new CopyOnWriteArrayList<>();

    CollectingAppender() {
      super("refresh-threshold-test-appender", null, PatternLayout.createDefaultLayout(), true, null);
    }

    @Override
    public void append(LogEvent event) {
      messages.add(event.getMessage().getFormattedMessage());
    }

    List<String> messages() {
      return messages;
    }
  }
}
