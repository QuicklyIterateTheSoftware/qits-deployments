package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdQualityGate;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>A held deploy is on the board</b> (qits-2803). A request held for a person's approval ({@link
 * DeployHold}, qits-2268) used to wait with nothing saying so: whether anybody heard of it depended
 * on an agent filing an issue. This files one itself, at qits-projects, as this component's own
 * {@code qits:system} client ({@link HoldIssueDesk}), and resolves it with a one-line reason once
 * the deploy goes ahead or will never go ahead:
 *
 * <ul>
 *   <li><b>Open</b>: a request that is held — {@code deploy_hold}, its gate unanswered — and still
 *       the newest release of its application ({@link ReleaseTips#isTip}) gets an OPEN issue naming
 *       the application, the version, the tier, the release request, who held it, and the approve
 *       and decline commands; related to the release request's work item. {@code hold_issue} (V28)
 *       records it.
 *   <li><b>Resolve</b>: approved ({@code approved_at}), declined ({@code declined_at}), passed on an
 *       earlier approval, or overtaken by a newer release of the application — which nothing can
 *       approve any more, since an approval of it would be a rollback. {@code
 *       hold_issue_resolved_at} records it.
 * </ul>
 *
 * <p><b>One reconcile, from the rows, rather than a call at each event.</b> Everything it needs is on
 * the request row, so the same pass serves every trigger: {@link DeployService} nudges it after a
 * held request is written, approved or declined, a tick retries it while qits-projects cannot be
 * reached, and the boot pass files the issues of requests held before this component knew how. A
 * filing whose answer was lost before {@code hold_issue} was written is filed again — a duplicate
 * issue a person can close, never a held deploy nobody hears of.
 *
 * <p>One thread, a plain daemon one for {@link OwedReleaseSweep}'s reasons; the nudges only wake it.
 * Nothing runs on its own in test mode: the suite drives {@link #sweep()}.
 */
@ApplicationScoped
public class HoldIssues {

  private static final Logger LOG = Logger.getLogger(HoldIssues.class);

  /** qits-projects' limit on an issue's description ({@code Archetypes.ISSUE_DESCRIPTION_LIMIT}). */
  static final int DESCRIPTION_LIMIT = 280;

  @Inject PdDeploymentRequestRepository requests;

  @Inject ReleaseTips tips;

  @Inject EnvironmentService environments;

  @Inject HoldIssueDesk desk;

  @ConfigProperty(name = "qits.deployments.hold-issue-sweep-seconds")
  long sweepIntervalSeconds;

  private final Semaphore wake = new Semaphore(0);

  private volatile Thread ticker;

  void onStart(@Observes @Priority(Interceptor.Priority.APPLICATION + 700) StartupEvent event) {
    if (LaunchMode.current() == LaunchMode.TEST) {
      return;
    }
    Thread thread =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  sweep();
                } catch (RuntimeException e) {
                  LOG.warnf(e, "Could not reconcile the issues of held deploys");
                }
                try {
                  if (sweepIntervalSeconds <= 0) {
                    wake.acquire();
                  } else {
                    wake.tryAcquire(sweepIntervalSeconds, TimeUnit.SECONDS);
                  }
                  wake.drainPermits();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            },
            "pd-hold-issues");
    thread.setDaemon(true);
    ticker = thread;
    thread.start();
  }

  @PreDestroy
  void shutdown() {
    Thread thread = ticker;
    if (thread != null) {
      thread.interrupt();
    }
  }

  /** Something a pass would act on may have changed: run one soon, off the caller's thread. */
  public void nudge() {
    wake.release();
  }

  /** What one pass did. */
  public record Pass(int opened, int resolved) {}

  /**
   * One pass: files the issue of every held request that has none and is still the tip, then
   * resolves every open one whose request no longer waits. Each row is its own attempt, so one that
   * qits-projects refuses leaves the others to go ahead. Public so the suite drives it.
   */
  public synchronized Pass sweep() {
    Map<String, String> tiers = new HashMap<>();
    for (PdEnvironment environment : environments.list()) {
      tiers.put(environment.id, environment.name);
    }
    List<PdDeploymentRequest> held =
        QuarkusTransaction.requiringNew().call(() -> requests.listHeldWithoutIssue());
    int opened = 0;
    for (PdDeploymentRequest row : held) {
      if (!tips.isTip(row.applicationName, row.version)) {
        continue; // overtaken already: nothing can approve it, so there is nothing to ask a person
      }
      if (open(row, tiers.getOrDefault(row.environmentId, row.environmentId))) {
        opened++;
      }
    }
    List<PdDeploymentRequest> open =
        QuarkusTransaction.requiringNew().call(() -> requests.listWithOpenHoldIssue());
    int resolved = 0;
    for (PdDeploymentRequest row : open) {
      String reason = resolution(row, tiers.getOrDefault(row.environmentId, row.environmentId));
      if (reason != null && resolve(row, reason)) {
        resolved++;
      }
    }
    return new Pass(opened, resolved);
  }

  private boolean open(PdDeploymentRequest row, String tier) {
    if (row.projectId == null) {
      LOG.warnf(
          "The held deployment request %s of %s@%s names no project, so no issue is filed for it",
          row.id, row.applicationName, row.version);
      return false;
    }
    String issue;
    try {
      HoldIssueDesk.Held hold =
          row.releaseRequestQualifiedId == null || row.repoId == null
              ? null
              : desk.releaseRequest(row.repoId, row.releaseRequestQualifiedId).orElse(null);
      issue =
          desk.open(
              row.projectId,
              title(row, tier),
              description(
                  row, hold == null ? null : hold.holder(), hold == null ? null : hold.reason()),
              hold == null ? null : hold.workItem());
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not file the issue of the held deployment request %s (%s@%s), trying again on the"
              + " next pass: %s",
          row.id, row.applicationName, row.version, e.getMessage());
      return false;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeploymentRequest fresh = requests.findById(row.id);
              if (fresh != null && fresh.holdIssue == null) {
                fresh.holdIssue = issue;
              }
            });
    LOG.infof(
        "Filed issue %s for the held deployment request %s of %s@%s in %s",
        issue, row.id, row.applicationName, row.version, tier);
    return true;
  }

  private boolean resolve(PdDeploymentRequest row, String reason) {
    try {
      desk.resolve(row.holdIssue, reason);
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not resolve issue %s of the deployment request %s, trying again on the next pass:"
              + " %s",
          row.holdIssue, row.id, e.getMessage());
      return false;
    }
    Instant now = Instant.now();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeploymentRequest fresh = requests.findById(row.id);
              if (fresh != null && fresh.holdIssueResolvedAt == null) {
                fresh.holdIssueResolvedAt = now;
              }
            });
    LOG.infof("Resolved issue %s of the deployment request %s: %s", row.holdIssue, row.id, reason);
    return true;
  }

  /** {@code Deploy held: <app>@<version> in <tier>}. */
  static String title(PdDeploymentRequest row, String tier) {
    return "Deploy held: "
        + row.applicationName
        + "@"
        + row.version
        + (tier == null ? "" : " in " + tier);
  }

  /**
   * Who held it, why, on which release request, and the two answers, within qits-projects' 280
   * characters. The reason the hold was given is quoted (qits-2806), and an issue without one says
   * none was given. When that is too long the wording compacts first, then the holder gives way, and
   * last the reason is cut short with an ellipsis: the approve command always stays whole.
   */
  static String description(PdDeploymentRequest row, String holder, String reason) {
    String request = row.releaseRequestQualifiedId == null ? "The release" : row.releaseRequestQualifiedId;
    String answers =
        " Approve: qits deployments requests approve --request " + row.id + " (or decline).";
    String who = holder == null || holder.isBlank() ? "" : " by " + oneLine(holder);
    String why = reason == null || reason.isBlank() ? null : oneLine(reason);
    List<String> candidates = new ArrayList<>();
    candidates.add(
        request
            + " was held"
            + who
            + " for a person's approval"
            + (why == null ? "; no reason was given" : ": \"" + why + "\"")
            + ". Nothing deploys until then."
            + answers);
    String compactWhy = why == null ? "; no reason given." : ": \"" + why + "\".";
    candidates.add(request + " held" + who + compactWhy + answers);
    candidates.add(request + " held" + compactWhy + answers);
    for (String candidate : candidates) {
      if (candidate.length() <= DESCRIPTION_LIMIT) {
        return candidate;
      }
    }
    if (why != null) {
      int room = DESCRIPTION_LIMIT - (request + " held: \"…\"." + answers).length();
      if (room > 0) {
        return request + " held: \"" + why.substring(0, room).strip() + "…\"." + answers;
      }
    }
    String last = candidates.get(candidates.size() - 1);
    return last.length() > DESCRIPTION_LIMIT ? last.substring(0, DESCRIPTION_LIMIT) : last;
  }

  /** {@link #description(PdDeploymentRequest, String, String)} of a hold with no reason given. */
  static String description(PdDeploymentRequest row, String holder) {
    return description(row, holder, null);
  }

  /**
   * The one-line reason an open issue resolves with, or null while its request still waits: held,
   * unanswered, and still the newest release of its application.
   */
  String resolution(PdDeploymentRequest row, String tier) {
    String what = row.applicationName + "@" + row.version;
    String where = tier == null ? "" : " in " + tier;
    if (row.approvedAt != null) {
      return "Approved by " + oneLine(row.approvedBy) + "; " + what + " deploys" + where + ".";
    }
    if (row.declinedAt != null) {
      return capitalized(oneLine(row.gateDetail == null ? "declined by " + row.declinedBy : row.gateDetail))
          + "; "
          + what
          + " does not deploy.";
    }
    if (row.qualityGate == PdQualityGate.MET || row.gateSettledAt != null) {
      return "The gate settled ("
          + oneLine(row.gateDetail == null ? row.qualityGate.name() : row.gateDetail)
          + "); "
          + what
          + " no longer waits.";
    }
    if (!tips.isTip(row.applicationName, row.version)) {
      Optional<String> newest =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      requests.requestedVersionsOf(row.applicationName).stream()
                          .max(Versions::compare));
      return "Superseded by "
          + row.applicationName
          + newest.map(version -> "@" + version).orElse("'s newer release")
          + ", a later release; "
          + row.version
          + " will not deploy.";
    }
    return null;
  }

  private static String oneLine(String text) {
    return text == null ? "an operator" : text.replaceAll("\\s+", " ").strip();
  }

  private static String capitalized(String text) {
    return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }
}
