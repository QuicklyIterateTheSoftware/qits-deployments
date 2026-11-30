package eu.wohlben.qits.deployments.deployments.control;

import java.util.Optional;

/**
 * The seam to qits-projects' issue doors and its release request read (qits-2803), which {@link
 * HoldIssues} uses to put a held deploy on the board: {@code GET
 * /projects/api/repositories/{repoId}/release-requests/{qualifiedId}} for who held it, why, and the
 * work item it carries, {@code POST /projects/api/work} to file the issue, and {@code POST
 * /projects/api/work/{qualifiedId}/status} to resolve it — all with this component's own {@code
 * qits:system} bearer. Its implementation is {@code projectshost/HttpHoldIssueDesk}; the suite
 * installs {@code FakeHoldIssueDesk}.
 *
 * <p>Every call throws {@link ProjectDirectoryException} when qits-projects could not be reached or
 * answered what its door does not promise; {@link HoldIssues} tries again on its next pass.
 */
public interface HoldIssueDesk {

  /**
   * What the release request says about its hold.
   *
   * @param holder who last switched the hold ({@code deployHoldBy}), or null
   * @param workItem the qualified id of the first work item the request's sources name, or null
   * @param reason the one-line reason the hold was given ({@code deployHoldReason}, qits-2806), or
   *     null when none was given — or when qits-projects is older than the reason and sends none
   */
  record Held(String holder, String workItem, String reason) {

    /** A hold with no reason given. */
    public Held(String holder, String workItem) {
      this(holder, workItem, null);
    }
  }

  /**
   * The release request's hold, or empty when qits-projects knows no such request (a 404) — the
   * issue is then filed without a holder or a related item rather than not at all.
   */
  Optional<Held> releaseRequest(String repoId, String releaseRequestQualifiedId);

  /**
   * Files an OPEN issue and answers its qualified id.
   *
   * @param relatedTo the work item it is related to, or null
   */
  String open(String projectId, String title, String description, String relatedTo);

  /** Moves the issue to RESOLVED with a one-line reason. */
  void resolve(String issueQualifiedId, String reason);
}
