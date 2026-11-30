package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * The project an application's deployment events name (qits-2907): the SLUG of the project whose
 * repository the application is released from, the value the events store filters a project's
 * events by ({@code attr=projectid=<slug>}) and the logical id epic qits-2909 rules every event
 * names a project by.
 *
 * <p>The project is the one the application's newest deployment request recorded — the {@code
 * projectId} its {@code SoftwareRelease} carried, today the project's UUID. That is turned into the
 * slug through {@link ProjectDirectory}'s project listing, read once and kept; a value the listing
 * does not know triggers one re-read, at most every {@link #REFRESH_FLOOR}, so a project created
 * after the last read is found and a stranger does not cost a call per event. A value that already
 * IS a slug passes through as it is, so nothing changes here when qits-ci starts publishing slugs.
 *
 * <p><b>It never throws and never blocks an announcement on qits-projects.</b> An unreachable
 * directory or a project it does not know is null — the event goes out without a project, which is
 * what it carried before this class existed — and the next event asks again.
 */
@ApplicationScoped
public class ProjectSlugs {

  private static final Logger LOG = Logger.getLogger(ProjectSlugs.class);

  /** The least time between two listing reads caused by an unknown project. */
  static final Duration REFRESH_FLOOR = Duration.ofMinutes(1);

  @Inject PdDeploymentRequestRepository requests;

  @Inject ProjectDirectory directory;

  Clock clock = Clock.systemUTC();

  /** Project id → slug, and every slug → itself; null until the first read. */
  private volatile Map<String, String> slugs;

  private volatile Instant lastRead = Instant.EPOCH;

  /** The slug of the project {@code applicationName} was last released from, or null. */
  public String ofApplication(String applicationName) {
    if (applicationName == null) {
      return null;
    }
    String projectId;
    try {
      projectId =
          QuarkusTransaction.joiningExisting()
              .call(() -> requests.latestProjectIdOf(applicationName).orElse(null));
    } catch (RuntimeException e) {
      LOG.debugf(e, "Reading the project of %s failed", applicationName);
      return null;
    }
    return slugOf(projectId);
  }

  /** The slug of the project {@code projectId} names (an id or already a slug), or null. */
  public String slugOf(String projectId) {
    if (projectId == null || projectId.isBlank()) {
      return null;
    }
    Map<String, String> known = slugs;
    if (known != null && known.containsKey(projectId)) {
      return known.get(projectId);
    }
    known = refresh(known);
    return known == null ? null : known.get(projectId);
  }

  /** Forgets the listing — for the suite, whose directory changes between tests. */
  public synchronized void reset() {
    slugs = null;
    lastRead = Instant.EPOCH;
  }

  private synchronized Map<String, String> refresh(Map<String, String> seen) {
    if (slugs != seen) {
      return slugs;
    }
    Instant now = clock.instant();
    // The floor holds after a failed read too: an unreachable qits-projects costs one call a minute,
    // not one per event on the deploy worker.
    if (now.isBefore(lastRead.plus(REFRESH_FLOOR))) {
      return slugs;
    }
    lastRead = now;
    try {
      List<ProjectDirectory.Project> projects = directory.projects();
      Map<String, String> fresh = new HashMap<>();
      for (ProjectDirectory.Project project : projects) {
        if (project.slug() == null || project.slug().isBlank()) {
          continue;
        }
        fresh.put(project.slug(), project.slug());
        if (project.id() != null) {
          fresh.put(project.id(), project.slug());
        }
      }
      slugs = Map.copyOf(fresh);
    } catch (RuntimeException e) {
      LOG.warnf("Reading the project listing for event project slugs failed: %s", e.getMessage());
    }
    return slugs;
  }
}
