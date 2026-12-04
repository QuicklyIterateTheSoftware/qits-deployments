package eu.wohlben.qits.deployments.githost;

import eu.wohlben.qits.http.CallerHeader;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.http.RetryPolicy;
import io.opentelemetry.api.OpenTelemetry;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

/**
 * Whether the spec read goes to the Go githost: the toggle {@code githost-go-api-reads} (epic
 * qits-3133).
 *
 * <p>TEMPORARY: removed with the four githost toggles by qits-3168.
 *
 * <p>Asked at call time, {@code GET <toggles-url>/toggles/api/toggle/githost-go-api-reads/boolean},
 * with this component's own bearer. An answer is kept for {@link #CACHE} only, so a flip back takes
 * effect at once. When the toggle is off, the toggles call fails or times out, or a url is blank,
 * the answer is empty and the read goes to {@code qits.deployments.git-host-url} exactly as before.
 *
 * <p>The toggle read takes no break-glass: with the edge down it fails, so the spec read stays on
 * today's githost, which is also where the break-glass's internal address points.
 */
@ApplicationScoped
public class GithostGoToggle {

  private static final Logger LOG = Logger.getLogger(GithostGoToggle.class);

  static final String SLUG = "githost-go-api-reads";
  static final String TOGGLES_URL = "qits.deployments.toggles.url";
  static final String GITHOST_GO_URL = "qits.deployments.git-host-go-url";

  static final Duration TIMEOUT = Duration.ofSeconds(2);
  static final Duration CACHE = Duration.ofSeconds(5);
  private static final Duration WARN_EVERY = Duration.ofMinutes(1);

  /** For the CLIENT span; the toggle read's own client is NOT retried (see {@link #client}). */
  @Inject Instance<OpenTelemetry> openTelemetry;

  @Inject GitHostBearer bearer;

  private record Cached(boolean on, long at) {}

  private volatile Cached cached;
  private volatile long lastWarn;
  private volatile HttpClient client;

  /** The Go githost base url when the toggle is on; empty means: use today's githost. */
  public Optional<String> goBase() {
    if (!on()) {
      return Optional.empty();
    }
    return config(GITHOST_GO_URL);
  }

  boolean on() {
    long now = System.nanoTime();
    Cached last = cached;
    if (last != null && now - last.at() < CACHE.toNanos()) {
      return last.on();
    }
    boolean on = ask();
    cached = new Cached(on, now);
    return on;
  }

  /** The toggle's answer; false on every failure. */
  private boolean ask() {
    Optional<String> base = config(TOGGLES_URL);
    if (base.isEmpty()) {
      return false;
    }
    String url = trimTrailingSlash(base.get()) + "/toggles/api/toggle/" + SLUG + "/boolean";
    Optional<String> token =
        bearer == null ? Optional.empty() : bearer.token().filter(value -> !value.isBlank());
    if (token.isEmpty()) {
      warn("no bearer to read toggle " + SLUG + "; reading specs from today's githost");
      return false;
    }
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(TIMEOUT)
              .header("Authorization", "Bearer " + token.get())
              .header("Accept", "application/json")
              .GET()
              .build();
      HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
      String body = response.body() == null ? "" : response.body().trim();
      if (response.statusCode() == 200 && ("true".equals(body) || "false".equals(body))) {
        return "true".equals(body);
      }
      warn(url + " answered " + response.statusCode() + "; reading specs from today's githost");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      warn(url + " was interrupted; reading specs from today's githost");
    } catch (Exception e) {
      warn(url + " could not be called: " + e + "; reading specs from today's githost");
    }
    return false;
  }

  private HttpClient client() {
    HttpClient existing = client;
    if (existing == null) {
      synchronized (this) {
        existing = client;
        if (existing == null) {
          HttpClient plain = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
          // No retry: a toggle read that fails means "off" at once, never a 30 s retry window.
          OpenTelemetry otel =
              openTelemetry != null && openTelemetry.isResolvable()
                  ? openTelemetry.get()
                  : OpenTelemetry.noop();
          existing =
              QitsHttpClients.wrap(
                  plain, otel, CallerHeader.value().orElse(null), RetryPolicy.none());
          client = existing;
        }
      }
    }
    return existing;
  }

  @PreDestroy
  void close() {
    HttpClient existing = client;
    if (existing != null) {
      existing.shutdownNow();
    }
  }

  private void warn(String message) {
    long now = System.nanoTime();
    if (lastWarn == 0 || now - lastWarn >= WARN_EVERY.toNanos()) {
      lastWarn = now;
      LOG.warn(message);
    }
  }

  /** A url key, read at call time; blank counts as not configured. A test replaces it. */
  Optional<String> config(String key) {
    try {
      return ConfigProvider.getConfig()
          .getOptionalValue(key, String.class)
          .map(String::strip)
          .filter(value -> !value.isEmpty());
    } catch (RuntimeException e) {
      // An expansion that cannot resolve (no QITS_DOMAIN) counts as not configured: today's githost.
      warn(key + " cannot be read: " + e.getMessage());
      return Optional.empty();
    }
  }

  private static String trimTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}
