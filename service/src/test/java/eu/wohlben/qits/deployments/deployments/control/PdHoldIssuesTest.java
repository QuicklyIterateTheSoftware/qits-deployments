package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import eu.wohlben.qits.deployments.bus.PdSoftwareReleaseSubscriber;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A held deploy files an issue by itself, and resolves it once the deploy goes ahead</b>
 * (qits-2803): {@link HoldIssues} against {@link FakeHoldIssueDesk}, driven by hand with {@link
 * HoldIssues#sweep()} as the suite drives every sweep. Every method releases its own application,
 * and reads only its own issues: the suite shares one database.
 */
@QuarkusTest
public class PdHoldIssuesTest {

  private static final String OLDER = "2026.1115.93059";
  private static final String NEWER = "2026.1115.193059";
  private static final String STORAGE_UUID = "7d1c2b3a-4e5f-4a6b-8c7d-9e0f1a2b3c4e";

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject FakeHoldIssueDesk desk;
  @Inject DeployService deployService;
  @Inject HoldIssues holdIssues;
  @Inject PdDeploymentRequestRepository requests;
  @Inject PdSoftwareReleaseSubscriber subscriber;

  @BeforeEach
  void reset() {
    driver.reset();
    specs.reset();
    desk.reset();
  }

  @Test
  public void aHeldDeployFilesOneIssueNamingTheRequestTheHolderAndTheApproveCommand() {
    createEntryTier("issue-open");
    String qid = "issue-open-service-rr-3";
    desk.releaseRequest(qid, "developer", "qits-2725");

    release("issue-open-app", NEWER, true, qid);
    PdDeploymentRequest held = newestRequest("issue-open-app");
    holdIssues.sweep();

    FakeHoldIssueDesk.Filed issue = issueFor(held);
    assertEquals("qits", issue.projectId());
    assertEquals("Deploy held: issue-open-app@" + NEWER + " in issue-open", issue.title());
    assertTrue(issue.description().startsWith(qid + " was held by developer"), issue.description());
    assertTrue(
        issue.description().contains("qits deployments requests approve --request " + held.id),
        issue.description());
    assertTrue(issue.description().length() <= HoldIssues.DESCRIPTION_LIMIT);
    assertEquals("qits-2725", issue.relatedTo());
    assertNull(issue.resolution());
    assertEquals(issue.qualifiedId(), requestById(held.id).holdIssue);

    holdIssues.sweep();
    assertEquals(1, issuesOf("issue-open-app").size(), "one issue, however many passes");
  }

  @Test
  public void anUnknownReleaseRequestStillFilesTheIssueWithoutAHolderOrItem() {
    createEntryTier("issue-unknown");
    release("issue-unknown-app", NEWER, true, "issue-unknown-service-rr-1");
    holdIssues.sweep();

    FakeHoldIssueDesk.Filed issue = issueFor(newestRequest("issue-unknown-app"));
    assertTrue(
        issue.description().startsWith("issue-unknown-service-rr-1 was held for a person's"),
        issue.description());
    assertNull(issue.relatedTo());
  }

  @Test
  public void anApprovalResolvesTheIssue() {
    createEntryTier("issue-approve");
    release("issue-approve-app", NEWER, true, "issue-approve-service-rr-1");
    holdIssues.sweep();
    PdDeploymentRequest held = newestRequest("issue-approve-app");

    given()
        .header("Authorization", SuiteBearers.bearer("approving-agent", "qits:agent"))
        .when()
        .post("/deployments/api/deployment-requests/" + held.id + "/approve")
        .then()
        .statusCode(200);
    awaitWorkerIdle();
    holdIssues.sweep();

    assertEquals(
        "Approved by approving-agent; issue-approve-app@" + NEWER + " deploys in issue-approve.",
        issueFor(held).resolution());
    assertNotNull(requestById(held.id).holdIssueResolvedAt);
  }

  @Test
  public void aDeclineResolvesTheIssueWithTheNote() {
    createEntryTier("issue-decline");
    release("issue-decline-app", NEWER, true, "issue-decline-service-rr-1");
    holdIssues.sweep();
    PdDeploymentRequest held = newestRequest("issue-decline-app");

    given()
        .header("Authorization", SuiteBearers.bearer("declining-agent", "qits:agent"))
        .contentType(ContentType.JSON)
        .body("{\"note\":\"the change is wrong\"}")
        .when()
        .post("/deployments/api/deployment-requests/" + held.id + "/decline")
        .then()
        .statusCode(200);
    holdIssues.sweep();

    assertEquals(
        "Declined by declining-agent: the change is wrong; issue-decline-app@"
            + NEWER
            + " does not deploy.",
        issueFor(held).resolution());
  }

  @Test
  public void aNewerReleaseSupersedesTheHeldOneAndAnOvertakenHoldFilesNothing() {
    createEntryTier("issue-supersede");
    release("issue-supersede-app", OLDER, true, "issue-supersede-service-rr-1");
    holdIssues.sweep();
    PdDeploymentRequest older = newestRequest("issue-supersede-app");
    assertNotNull(issueFor(older));

    release("issue-supersede-app", NEWER, false, "issue-supersede-service-rr-2");
    holdIssues.sweep();

    assertEquals(
        "Superseded by issue-supersede-app@" + NEWER + ", a later release; " + OLDER
            + " will not deploy.",
        issueFor(older).resolution());

    // A held request already overtaken when the sweep first sees it asks nobody anything.
    createEntryTier("issue-overtaken");
    release("issue-overtaken-app", OLDER, true, "issue-overtaken-service-rr-1");
    release("issue-overtaken-app", NEWER, false, "issue-overtaken-service-rr-2");
    holdIssues.sweep();
    assertEquals(List.of(), issuesOf("issue-overtaken-app"));
  }

  @Test
  public void aProjectsOutageFilesNothingAndTheNextPassCatchesUp() {
    createEntryTier("issue-outage");
    release("issue-outage-app", NEWER, true, "issue-outage-service-rr-1");
    desk.failWith("qits-projects is down");
    holdIssues.sweep();
    PdDeploymentRequest held = newestRequest("issue-outage-app");
    assertNull(requestById(held.id).holdIssue);

    desk.failWith(null);
    holdIssues.sweep();
    assertNotNull(issueFor(held));
  }

  /** qits-2806: the reason the hold was given is quoted, and an issue without one says so. */
  @Test
  public void theIssueQuotesTheReasonTheHoldWasGiven() {
    createEntryTier("issue-reason");
    String qid = "issue-reason-service-rr-4";
    desk.releaseRequest(qid, "developer", "qits-2806", "Waiting for the owner to try it first.");

    release("issue-reason-app", NEWER, true, qid);
    PdDeploymentRequest held = newestRequest("issue-reason-app");
    holdIssues.sweep();

    String description = issueFor(held).description();
    assertTrue(
        description.startsWith(
            qid
                + " was held by developer for a person's approval: \"Waiting for the owner to try"
                + " it first.\""),
        description);
    assertTrue(description.contains("approve --request " + held.id), description);
    assertTrue(description.length() <= HoldIssues.DESCRIPTION_LIMIT, description);
  }

  /** A hold with no reason, from a qits-projects that sends none or a holder who gave none. */
  @Test
  public void anIssueWithoutAReasonSaysNoneWasGiven() {
    createEntryTier("issue-no-reason");
    String qid = "issue-no-reason-service-rr-2";
    desk.releaseRequest(qid, "developer", "qits-2806");

    release("issue-no-reason-app", NEWER, true, qid);
    PdDeploymentRequest held = newestRequest("issue-no-reason-app");
    holdIssues.sweep();

    String description = issueFor(held).description();
    assertTrue(
        description.startsWith(
            qid + " was held by developer for a person's approval; no reason was given."),
        description);
  }

  /** The longest reason qits-projects takes, with a long holder: the holder gives way first. */
  @Test
  public void aLongReasonKeepsTheApproveCommandWhole() {
    PdDeploymentRequest row = new PdDeploymentRequest();
    row.id = UUID.randomUUID().toString();
    row.releaseRequestQualifiedId = "qits-platform-access-monorepo-rr-1234";
    String reason = "r".repeat(120);

    String text = HoldIssues.description(row, "tok-project-agent-qits-developer", reason);
    assertTrue(text.length() <= HoldIssues.DESCRIPTION_LIMIT, text);
    assertTrue(text.contains(reason), text);
    assertTrue(text.endsWith("approve --request " + row.id + " (or decline)."), text);

    String cut = HoldIssues.description(row, "developer", "r".repeat(300));
    assertTrue(cut.length() <= HoldIssues.DESCRIPTION_LIMIT, cut);
    assertTrue(cut.contains("r…\""), cut);
    assertTrue(cut.endsWith("approve --request " + row.id + " (or decline)."), cut);
  }

  @Test
  public void theDescriptionDropsTheHolderBeforeItOutgrowsTheLimit() {
    PdDeploymentRequest row = new PdDeploymentRequest();
    row.id = UUID.randomUUID().toString();
    row.releaseRequestQualifiedId = "qits-idp-service-rr-217";
    String text = HoldIssues.description(row, "x".repeat(300));
    assertTrue(text.length() <= HoldIssues.DESCRIPTION_LIMIT, text);
    assertTrue(text.contains("approve --request " + row.id), text);
  }

  // --- helpers -----------------------------------------------------------------------------------

  private FakeHoldIssueDesk.Filed issueFor(PdDeploymentRequest row) {
    String id = requestById(row.id).holdIssue;
    assertNotNull(id, "an issue was filed for " + row.applicationName + "@" + row.version);
    return desk.issues().stream()
        .filter(issue -> issue.qualifiedId().equals(id))
        .findFirst()
        .orElseThrow();
  }

  private List<FakeHoldIssueDesk.Filed> issuesOf(String application) {
    return desk.issues().stream()
        .filter(issue -> issue.title().contains(" " + application + "@"))
        .toList();
  }

  /** A docker {@code SoftwareRelease} off the bus; canonical JSON is alphabetical and NON_NULL. */
  private void release(String application, String version, boolean hold, String qid) {
    subscriber.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            "SoftwareRelease",
            Instant.now(),
            ("{%s\"packageName\":\"qits/%s\",\"packageType\":\"docker\",\"projectId\":\"qits\","
                    + "\"releaseRequestQualifiedId\":\"%s\",\"repoId\":\"%s\","
                    + "\"repository\":\"%s\",\"version\":\"%s\"}")
                .formatted(
                    hold ? "\"deployHold\":true," : "",
                    application,
                    qid,
                    STORAGE_UUID,
                    STORAGE_UUID,
                    version),
            null,
            null,
            null));
    awaitWorkerIdle();
  }

  private PdDeploymentRequest requestById(String id) {
    return QuarkusTransaction.requiringNew().call(() -> requests.findById(id));
  }

  private PdDeploymentRequest newestRequest(String applicationName) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                requests.listByApplicationNewestFirst(applicationName).stream()
                    .findFirst()
                    .orElseThrow());
  }

  private static void createEntryTier(String name) {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("name", name, "platform", true))
        .when()
        .post("/deployments/api/environments")
        .then()
        .statusCode(201);
  }

  private void awaitWorkerIdle() {
    try {
      deployService.awaitIdle();
    } catch (Exception e) {
      throw new IllegalStateException("the deploy worker did not drain", e);
    }
  }
}
