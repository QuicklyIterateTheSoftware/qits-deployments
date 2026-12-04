package eu.wohlben.qits.deployments.githost;

import java.util.Map;
import java.util.Optional;

/**
 * The shipped {@link GithostGoToggle}, aimed at any qits-toggles — a pact mock server included —
 * presenting the given bearer. TEMPORARY: goes with the toggle, qits-3168.
 */
public final class GithostGoToggles {

  /** The Go githost base url every toggle built here answers when on. */
  public static final String GO_BASE = "http://githost-go.invalid";

  private GithostGoToggles() {}

  public static GithostGoToggle at(String togglesUrl, String bearer) {
    Map<String, String> config =
        Map.of(GithostGoToggle.TOGGLES_URL, togglesUrl, GithostGoToggle.GITHOST_GO_URL, GO_BASE);
    GithostGoToggle toggle =
        new GithostGoToggle() {
          @Override
          Optional<String> config(String key) {
            return Optional.ofNullable(config.get(key));
          }
        };
    toggle.bearer = () -> Optional.of(bearer);
    return toggle;
  }
}
