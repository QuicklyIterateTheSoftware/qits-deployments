package eu.wohlben.qits.deployments.deployments.control;

import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The suite's stand-in for qits-projects' release request read and issue doors (qits-2803), the
 * eleventh fake: {@code @Mock}, so no {@code @QuarkusTest} files a real issue. What the real doors
 * are asked and answer is the pact's ({@code Contracts.PROJECTS}); what {@link HoldIssues} makes of
 * the rows is held here. Unscripted, every release request is unknown (a 404) and every filing
 * passes.
 *
 * <p>Application-scoped and shared: reset in {@code @BeforeEach}.
 */
@Mock
@ApplicationScoped
public class FakeHoldIssueDesk implements HoldIssueDesk {

  /** One issue as it was filed, and its resolution once there is one. */
  public record Filed(
      String qualifiedId,
      String projectId,
      String title,
      String description,
      String relatedTo,
      String resolution) {}

  private final Map<String, Held> holds = new LinkedHashMap<>();
  private final Map<String, Filed> issues = new LinkedHashMap<>();
  private volatile String failure;
  private int next = 1;

  public synchronized void reset() {
    holds.clear();
    issues.clear();
    failure = null;
    next = 1;
  }

  /** The release request {@code qualifiedId} was held by {@code holder} for {@code workItem}. */
  public synchronized void releaseRequest(String qualifiedId, String holder, String workItem) {
    releaseRequest(qualifiedId, holder, workItem, null);
  }

  /** The same, the hold given {@code reason} (qits-2806), or none for null. */
  public synchronized void releaseRequest(
      String qualifiedId, String holder, String workItem, String reason) {
    holds.put(qualifiedId, new Held(holder, workItem, reason));
  }

  /** Every call throws with this message, until reset or cleared (null). */
  public void failWith(String message) {
    failure = message;
  }

  /** Every issue filed, in filing order. */
  public synchronized List<Filed> issues() {
    return List.copyOf(new ArrayList<>(issues.values()));
  }

  @Override
  public synchronized Optional<Held> releaseRequest(String repoId, String releaseRequestQualifiedId) {
    fail();
    return Optional.ofNullable(holds.get(releaseRequestQualifiedId));
  }

  @Override
  public synchronized String open(
      String projectId, String title, String description, String relatedTo) {
    fail();
    String id = "qits-" + (9000 + next++);
    issues.put(id, new Filed(id, projectId, title, description, relatedTo, null));
    return id;
  }

  @Override
  public synchronized void resolve(String issueQualifiedId, String reason) {
    fail();
    Filed filed = issues.get(issueQualifiedId);
    if (filed == null) {
      throw new ProjectDirectoryException("no issue " + issueQualifiedId);
    }
    issues.put(
        issueQualifiedId,
        new Filed(
            filed.qualifiedId(),
            filed.projectId(),
            filed.title(),
            filed.description(),
            filed.relatedTo(),
            reason));
  }

  private void fail() {
    if (failure != null) {
      throw new ProjectDirectoryException(failure);
    }
  }
}
