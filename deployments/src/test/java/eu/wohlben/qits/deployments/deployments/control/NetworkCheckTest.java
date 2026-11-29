package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.deployments.dto.SplitCheckDto;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The network half of the split check (qits-2215): {@code bridged}, {@code misplaced} and clean. */
class NetworkCheckTest {

  private static final String FLAT = "qits-net";
  private static final String PRIVATE = "qits-private";

  private static DeploymentDriver.LabelledService placed(String service, String placement) {
    Map<String, String> labels = new HashMap<>();
    labels.put(DeploymentDriver.APP_NAME_LABEL, service);
    if (placement != null) {
      labels.put(DeploymentDriver.PLACEMENT_LABEL, placement);
    }
    return new DeploymentDriver.LabelledService(service, labels);
  }

  @Test
  void everyServiceOnItsOnePlacementIsClean() {
    NetworkCheck.Findings findings =
        NetworkCheck.check(
            List.of(placed("dev-qits-ci", FLAT), placed("dev-qits-stt", PRIVATE)),
            Map.of("dev-qits-ci", Set.of(FLAT), "dev-qits-stt", Set.of(PRIVATE)),
            FLAT,
            PRIVATE);

    assertTrue(findings.clean(), findings.toString());
  }

  @Test
  void aServiceOnBothNetworksIsBridgedAndMisplacedWhateverItsLabel() {
    NetworkCheck.Findings findings =
        NetworkCheck.check(
            List.of(placed("dev-qits-edge", FLAT), placed("dev-qits-ci", FLAT)),
            Map.of("dev-qits-edge", Set.of(PRIVATE, FLAT), "dev-qits-ci", Set.of(FLAT)),
            FLAT,
            PRIVATE);

    assertEquals(
        List.of(new SplitCheckDto.Bridged("dev-qits-edge", List.of(FLAT, PRIVATE))),
        findings.bridged());
    assertEquals(
        List.of(new SplitCheckDto.Misplaced("dev-qits-edge", FLAT, List.of(FLAT, PRIVATE))),
        findings.misplaced());
  }

  private static DeploymentDriver.LabelledService both(String service, String placement) {
    DeploymentDriver.LabelledService placed = placed(service, placement);
    Map<String, String> labels = new HashMap<>(placed.labels());
    labels.put(DeploymentDriver.EXPOSURE_LABEL, "both");
    return new DeploymentDriver.LabelledService(service, labels);
  }

  @Test
  void aServiceLabelledBothOnTheTwoIsCountedAndNoFinding() {
    // qits-2819: the transitional exposure is no bridge, but it is counted so a leftover shows.
    NetworkCheck.Findings findings =
        NetworkCheck.check(
            List.of(both("dev-qits-idp", FLAT + "," + PRIVATE), placed("dev-qits-ci", FLAT)),
            Map.of("dev-qits-idp", Set.of(FLAT, PRIVATE), "dev-qits-ci", Set.of(FLAT)),
            FLAT,
            PRIVATE);

    assertTrue(findings.clean(), findings.toString());
    assertEquals(List.of("dev-qits-idp"), findings.both());
  }

  @Test
  void anEdgeOrTheDeployerLabelledBothOnTheTwoIsStillBridged() {
    // qits-2819: `both` is for ordinary services; the label exempts neither an edge nor the
    // deployer.
    Map<String, Set<String>> attached = new HashMap<>();
    List<DeploymentDriver.LabelledService> services = new java.util.ArrayList<>();
    for (String app :
        List.of("qits-edge", "qits-edge-private", "qits-edge-overlay", "qits-deployments")) {
      services.add(both(app, FLAT + "," + PRIVATE));
      attached.put(app, Set.of(FLAT, PRIVATE));
    }

    NetworkCheck.Findings findings = NetworkCheck.check(services, attached, FLAT, PRIVATE);

    assertEquals(List.of(), findings.both());
    assertEquals(
        List.of("qits-deployments", "qits-edge", "qits-edge-overlay", "qits-edge-private"),
        findings.bridged().stream().map(SplitCheckDto.Bridged::service).toList());
    assertTrue(!findings.clean());
  }

  @Test
  void aServiceLabelledBothOnOneNetworkIsMisplacedAndNotCounted() {
    NetworkCheck.Findings findings =
        NetworkCheck.check(
            List.of(both("dev-qits-idp", FLAT + "," + PRIVATE)),
            Map.of("dev-qits-idp", Set.of(FLAT)),
            FLAT,
            PRIVATE);

    assertEquals(List.of(), findings.both());
    assertEquals(List.of(), findings.bridged());
    assertEquals(
        List.of(new SplitCheckDto.Misplaced("dev-qits-idp", FLAT + "," + PRIVATE, List.of(FLAT))),
        findings.misplaced());
  }

  @Test
  void aServiceOnAnotherNetworkThanItsLabelIsMisplaced() {
    NetworkCheck.Findings findings =
        NetworkCheck.check(
            List.of(placed("dev-qits-stt", PRIVATE), placed("dev-qits-docs", PRIVATE)),
            Map.of(
                "dev-qits-stt", Set.of(FLAT),
                // A leftover attachment beside the right one is a difference too.
                "dev-qits-docs", Set.of(PRIVATE, "qits-platform")),
            FLAT,
            PRIVATE);

    assertEquals(List.of(), findings.bridged());
    assertEquals(
        List.of(
            new SplitCheckDto.Misplaced("dev-qits-docs", PRIVATE, List.of("qits-platform", PRIVATE)),
            new SplitCheckDto.Misplaced("dev-qits-stt", PRIVATE, List.of(FLAT))),
        findings.misplaced(),
        "sorted by service");
  }

  @Test
  void aServiceWithoutAPlacementIsOnlyEverBridged() {
    NetworkCheck.Findings findings =
        NetworkCheck.check(
            List.of(placed("dev-unplaced", null), placed("dev-bridged", null)),
            Map.of("dev-unplaced", Set.of(PRIVATE), "dev-bridged", Set.of(FLAT, PRIVATE)),
            FLAT,
            PRIVATE);

    assertEquals(List.of("dev-bridged"), findings.bridged().stream().map(SplitCheckDto.Bridged::service).toList());
    assertEquals(List.of(), findings.misplaced());
  }

  @Test
  void aServiceWhoseNetworksCouldNotBeReadIsInNeitherList() {
    NetworkCheck.Findings findings =
        NetworkCheck.check(List.of(placed("dev-unread", FLAT)), Map.of(), FLAT, PRIVATE);

    assertTrue(findings.clean());
  }
}
