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

import java.time.Clock;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.Builder.Default;
import lombok.NonNull;
import lombok.ToString;
import lombok.Value;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * Immutable configuration for {@link OAuth2TokenManager}, created via
 * {@link #builder()}.
 *
 * <p><b>Validation timing:</b> {@code build()} enforces only per-field null
 * checks. Full validation — HTTPS endpoint, blank checks, numeric ranges,
 * grant-type-specific required fields, custom-client redirect settings — runs in
 * {@link #validate()}, which the {@link OAuth2TokenManager} constructor invokes.
 * A built {@code TokenConfig} is therefore not necessarily valid until a manager
 * has been constructed from it (or {@code validate()} called directly).
 *
 * <p>Credentials are supplied as {@link Supplier}s so rotated secrets are picked
 * up on each refresh; the {@code clientSecret(String)} and
 * {@code assertion(String)} builder methods wrap fixed values for convenience.
 */
@Value
@Builder
@ToString(exclude = {
    "clientSecretSupplier", "username", "password", "authorizationCode",
    "codeVerifier", "refreshToken", "assertionSupplier"
})
public class TokenConfig {

  // Timeout for individual HTTP operations
  private static final Duration DEFAULT_HTTP_TIMEOUT = Duration.ofSeconds(10);
  // How long before token expiry should we refresh
  private static final Duration DEFAULT_REFRESH_THRESHOLD = Duration.ofSeconds(30);
  private static final int MAX_RETRY_ATTEMPTS_CEILING = 10;

  @NonNull String tokenEndpoint;
  @NonNull String clientId;
  @NonNull Supplier<String> clientSecretSupplier;

  @NonNull @Default OAuth2GrantType grantType = OAuth2GrantType.CLIENT_CREDENTIALS;

  @NonNull @Default Set<String> scope = Collections.emptySet();

  /**
   * How long before token expiry to trigger a proactive refresh. This is also the
   * outage window: while a refresh fails transiently, the cached token is served
   * until it hard-expires.
   *
   * <p>Clamped per token to half the lifetime issued by the authorization server
   * (logged once when it applies), so a generous threshold never defeats the cache
   * for short-lived tokens. E.g. a 5-minute threshold with 5-minute tokens refreshes
   * 2.5 minutes before expiry. Default: 30 seconds.
   */
  @NonNull @Default Duration refreshThreshold = DEFAULT_REFRESH_THRESHOLD;

  @NonNull @Default Duration httpTimeout = DEFAULT_HTTP_TIMEOUT;

  @NonNull @Default Clock clock = Clock.systemUTC();

  @NonNull @Default ClientAuthMethod clientAuthMethod = ClientAuthMethod.CLIENT_SECRET_POST;

  /**
   * Maximum number of retry attempts on transient failures. Capped at
   * {@value #MAX_RETRY_ATTEMPTS_CEILING} by {@link #validate()}: beyond that, the
   * exponential backoff schedule in
   * {@link OAuth2TokenManager#computeOverallTimeout()} overflows a {@code long}
   * millisecond total, producing a negative synchronous-call timeout that fails
   * {@link OAuth2TokenManager#getToken()} instantly regardless of server health.
   */
  @Default int maxRetryAttempts = 3;
  @NonNull @Default Duration initialRetryDelay = Duration.ofSeconds(1);
  /**
   * Minimum number of calls before the circuit breaker evaluates the failure rate.
   * The failure rate threshold is fixed at 100%, so the circuit breaker opens
   * after {@code circuitBreakerMinimumCalls} consecutive failures (i.e., every call
   * in the sliding window must fail).
   */
  @Default int circuitBreakerMinimumCalls = 3;
  @NonNull @Default Duration circuitBreakerWaitDuration = Duration.ofSeconds(60);

  @Default boolean eagerFetch = false;

  // Fields for other grant types
  String username; // For password grant
  String password;
  String authorizationCode; // For authorization_code grant
  String redirectUri;
  String codeVerifier; // PKCE (optional)
  String refreshToken; // For refresh_token grant
  Supplier<String> assertionSupplier; // For JWT_BEARER

  /**
   * Optional custom OkHttpClient. If provided, the caller owns its lifecycle —
   * {@link OAuth2TokenManager} will not close it.
   *
   * <p>{@code httpTimeout} controls the overall timeout formula for
   * {@link OAuth2TokenManager#getToken()}, regardless of whether a custom client
   * is supplied. If the custom client's connect/read/write timeouts exceed
   * {@code httpTimeout}, {@code getToken()} may time out while the HTTP call is
   * still in flight. Set {@code httpTimeout} to match or exceed the custom
   * client's effective timeout.
   *
   * <p>A custom client must be built with {@code followRedirects(false)} —
   * enforced by {@link #validate()}. The token request carries the client secret
   * (or assertion) in its form body, which OkHttp would replay to another host on
   * a 307/308 redirect. ({@code followSslRedirects} needs no separate check:
   * OkHttp consults it only when {@code followRedirects} is enabled.)
   */
  OkHttpClient httpClient;

  /**
   * Partial builder — Lombok merges these methods with the generated ones.
   * {@code clientSecretSupplier(Supplier<String>)} and {@code assertionSupplier(Supplier<String>)}
   * are still auto-generated by Lombok since they are not defined here.
   */
  public static class TokenConfigBuilder {
    public TokenConfigBuilder clientSecret(@NonNull String secret) {
      this.clientSecretSupplier = () -> secret;
      return this;
    }

    public TokenConfigBuilder assertion(@NonNull String assertion) {
      this.assertionSupplier = () -> assertion;
      return this;
    }

    public TokenConfigBuilder scope(@NonNull Set<String> scope) {
      this.scope$value = Set.copyOf(scope);
      this.scope$set = true;
      return this;
    }
  }

  /** Invokes the supplier on each call — secrets are always fresh. */
  public String getClientSecret() {
    return clientSecretSupplier.get();
  }

  /** Invokes the supplier on each call, or returns null if no assertion was configured. */
  public String getAssertion() {
    return assertionSupplier != null ? assertionSupplier.get() : null;
  }

  public void validate() {
    if (clientId.isBlank()) {
      throw new IllegalArgumentException("clientId must not be blank");
    }
    if (tokenEndpoint.isBlank()) {
      throw new IllegalArgumentException("tokenEndpoint must not be blank");
    }
    if (refreshThreshold.isNegative() || refreshThreshold.isZero()) {
      throw new IllegalArgumentException("refreshThreshold must be positive");
    }
    if (httpTimeout.isNegative() || httpTimeout.isZero()) {
      throw new IllegalArgumentException("httpTimeout must be positive");
    }
    if (maxRetryAttempts < 1 || maxRetryAttempts > MAX_RETRY_ATTEMPTS_CEILING) {
      throw new IllegalArgumentException(
          "maxRetryAttempts must be between 1 and " + MAX_RETRY_ATTEMPTS_CEILING);
    }
    if (initialRetryDelay.isNegative() || initialRetryDelay.isZero()) {
      throw new IllegalArgumentException("initialRetryDelay must be positive");
    }
    if (circuitBreakerMinimumCalls < 1) {
      throw new IllegalArgumentException("circuitBreakerMinimumCalls must be >= 1");
    }
    if (circuitBreakerWaitDuration.isNegative() || circuitBreakerWaitDuration.isZero()) {
      throw new IllegalArgumentException("circuitBreakerWaitDuration must be positive");
    }
    // Parse with the same parser the HTTP call uses, so an endpoint that passes
    // validation is guaranteed to be usable by OkHttp (a scheme-only check would
    // accept host-less URLs like "https://" that fail later at request time).
    HttpUrl parsedEndpoint = HttpUrl.parse(tokenEndpoint);
    if (parsedEndpoint == null || !parsedEndpoint.isHttps()) {
      throw new IllegalArgumentException("tokenEndpoint must be a valid HTTPS URL");
    }

    // The token request carries credentials in its form body, and OkHttp replays
    // the body on a 307/308 redirect (only the Authorization header is stripped
    // cross-host) — a redirect from a compromised endpoint would leak them to the
    // Location host. followRedirects(false) alone disables all redirect
    // following, including scheme switches: OkHttp consults followSslRedirects
    // only when followRedirects is true, so requiring it too would reject
    // already-safe clients built with just followRedirects(false).
    if (httpClient != null && httpClient.followRedirects()) {
      throw new IllegalArgumentException(
          "Custom httpClient must disable followRedirects: "
              + "redirects can replay the credential-bearing token request to another host");
    }

    // Validate based on grant type
    switch (grantType) {
      case PASSWORD -> {
        if (username == null || password == null) {
          throw new IllegalArgumentException("Password grant requires username and password");
        }
      }
      case AUTHORIZATION_CODE -> {
        if (authorizationCode == null || redirectUri == null) {
          throw new IllegalArgumentException(
              "Authorization code grant requires code and redirect URI");
        }
      }
      case REFRESH_TOKEN -> {
        if (refreshToken == null) {
          throw new IllegalArgumentException("Refresh token grant requires refresh token");
        }
      }
      case JWT_BEARER -> {
        if (assertionSupplier == null) {
          throw new IllegalArgumentException("JWT Bearer grant requires assertion");
        }
      }
      case IMPLICIT ->
          throw new IllegalArgumentException(
              "Implicit grant type is not supported by token endpoint");
      case CLIENT_CREDENTIALS -> {
        /* already validated by @NonNull fields */
      }
    }
  }

  String getScopeString() {
    return scope.isEmpty() ? "" : String.join(" ", scope);
  }
}
