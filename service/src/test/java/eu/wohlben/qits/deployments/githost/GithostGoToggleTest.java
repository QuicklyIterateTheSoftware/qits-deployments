package eu.wohlben.qits.deployments.githost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.deployments.deployments.control.RepositoryRef;
import eu.wohlben.qits.deployments.edge.EdgeBreakGlass;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.http.RetryPolicy;
import io.opentelemetry.api.OpenTelemetry;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The spec read follows {@code githost-go-api-reads} (epic qits-3133, removed by qits-3168): off,
 * on, and a toggle read that fails. Three stubs on real sockets: today's githost, the Go githost and
 * qits-toggles.
 */
class GithostGoToggleTest {

  private static final String SHA = "a".repeat(40);
  private static final String SPEC = "/git/qits/gw/blob/" + SHA + "/.config/qits/deployments.yml";

  private HttpServer today;
  private HttpServer go;
  private HttpServer toggles;
  private final List<String> todayPaths = new CopyOnWriteArrayList<>();
  private final List<String> goPaths = new CopyOnWriteArrayList<>();
  private final List<String> asked = new CopyOnWriteArrayList<>();
  private final AtomicReference<String> answer = new AtomicReference<>("false");
  private final AtomicReference<Integer> status = new AtomicReference<>(200);

  @BeforeEach
  void start() throws Exception {
    today = githost(todayPaths);
    go = githost(goPaths);
    toggles = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    toggles.createContext(
        "/",
        exchange -> {
          asked.add(
              exchange.getRequestURI().getPath()
                  + " "
                  + exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] body = answer.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    toggles.start();
  }

  private static HttpServer githost(List<String> paths) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          paths.add(exchange.getRequestURI().getRawPath());
          byte[] body = "deployment_target: platform\n".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add(GitHostSpecSource.COMMIT_SHA_HEADER, SHA);
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    return server;
  }

  @AfterEach
  void stop() {
    today.stop(0);
    go.stop(0);
    toggles.stop(0);
  }

  private static String base(HttpServer server) {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private GithostGoToggle toggle(String togglesUrl) {
    Map<String, String> config =
        togglesUrl == null
            ? Map.of(GithostGoToggle.GITHOST_GO_URL, base(go))
            : Map.of(GithostGoToggle.GITHOST_GO_URL, base(go), GithostGoToggle.TOGGLES_URL, togglesUrl);
    GithostGoToggle toggle =
        new GithostGoToggle() {
          @Override
          Optional<String> config(String key) {
            return Optional.ofNullable(config.get(key));
          }
        };
    toggle.bearer = () -> Optional.of(GitHostSources.BEARER);
    return toggle;
  }

  private GitHostSpecSource source(GithostGoToggle toggle) {
    GitHostSpecSource source = GitHostSources.at(base(today));
    source.goToggle = toggle;
    return source;
  }

  private void readSpec(GithostGoToggle toggle) {
    source(toggle).read(new RepositoryRef("id-1", "qits", "gw"), SHA);
  }

  @Test
  void offReadsTodaysGithost() {
    answer.set("false");
    readSpec(toggle(base(toggles)));
    assertEquals(List.of(SPEC), todayPaths);
    assertTrue(goPaths.isEmpty());
    assertEquals(
        List.of("/toggles/api/toggle/githost-go-api-reads/boolean Bearer " + GitHostSources.BEARER),
        asked);
  }

  @Test
  void onReadsTheGoGithost() {
    answer.set("true");
    readSpec(toggle(base(toggles)));
    assertEquals(List.of(SPEC), goPaths);
    assertTrue(todayPaths.isEmpty());
  }

  @Test
  void aFailedToggleReadReadsTodaysGithost() {
    status.set(500);
    answer.set("oops");
    readSpec(toggle(base(toggles)));
    assertEquals(List.of(SPEC), todayPaths);
    assertTrue(goPaths.isEmpty());
  }

  @Test
  void anUnreachableTogglesServiceReadsTodaysGithost() {
    String dead = base(toggles);
    toggles.stop(0);
    readSpec(toggle(dead));
    assertEquals(List.of(SPEC), todayPaths);
  }

  @Test
  void noTogglesUrlAsksNothingAndReadsTodaysGithost() {
    answer.set("true");
    readSpec(toggle(null));
    assertEquals(List.of(SPEC), todayPaths);
    assertTrue(asked.isEmpty());
  }

  @Test
  void aHandBuiltSourceReadsTodaysGithost() {
    readSpec(null);
    assertEquals(List.of(SPEC), todayPaths);
  }

  @Test
  void anAnswerIsKeptForAFewSecondsOnly() {
    answer.set("true");
    GithostGoToggle toggle = toggle(base(toggles));
    assertTrue(toggle.on());
    answer.set("false");
    assertTrue(toggle.on());
    assertEquals(1, asked.size());
    assertTrue(GithostGoToggle.CACHE.getSeconds() <= 5);
  }

  @Test
  void theBreakGlassStillNamesTodaysGithostWhenTheGoGithostIsDown() throws Exception {
    // Toggle on, Go githost unreachable: the break-glass's one more try goes to today's githost's
    // internal address, which holds the same repositories while the sync runs.
    answer.set("true");
    go.stop(0);
    EdgeBreakGlass breakGlass = new EdgeBreakGlass();
    breakGlass.redirect(GitHostSpecSource.GIT_HOST_APPLICATION, base(today));
    GitHostSpecSource source =
        GitHostSources.at(
            base(today), QitsHttpClients.of(OpenTelemetry.noop(), null, RetryPolicy.none()), breakGlass);
    source.goToggle = toggle(base(toggles));
    source.read(new RepositoryRef("id-1", "qits", "gw"), SHA);
    assertEquals(List.of(SPEC), todayPaths);
  }
}
