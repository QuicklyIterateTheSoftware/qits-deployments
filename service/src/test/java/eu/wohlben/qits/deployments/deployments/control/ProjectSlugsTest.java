package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-2907: how a deployment event's project id becomes the slug it names. Plain JUnit over a
 * scripted directory — the listing read, its cache and its failure are the whole of it.
 */
class ProjectSlugsTest {

  private final List<ProjectDirectory.Project> listing = new ArrayList<>();
  private int reads;
  private String failure;
  private Instant now = Instant.parse("2026-11-30T20:00:00Z");
  private ProjectSlugs slugs;

  @BeforeEach
  void setUp() {
    slugs = new ProjectSlugs();
    slugs.directory =
        new ProjectDirectory() {
          @Override
          public List<Project> projects() {
            reads++;
            if (failure != null) {
              throw new ProjectDirectoryException(failure);
            }
            return List.copyOf(listing);
          }

          @Override
          public Optional<Wrapper> wrapperOf(String projectId) {
            return Optional.empty();
          }

          @Override
          public String repositoryName(String repositoryId) {
            throw new ProjectDirectoryException("unused");
          }
        };
    slugs.clock =
        new Clock() {
          @Override
          public ZoneOffset getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now;
          }
        };
    listing.add(new ProjectDirectory.Project("8273c743-e0bb-4d93-90d4-391aa10d9151", "qits"));
  }

  @Test
  void anIdIsNamedByItsSlugAndTheListingIsReadOnce() {
    assertEquals("qits", slugs.slugOf("8273c743-e0bb-4d93-90d4-391aa10d9151"));
    assertEquals("qits", slugs.slugOf("8273c743-e0bb-4d93-90d4-391aa10d9151"));
    assertEquals(1, reads);
  }

  @Test
  void aSlugPassesThroughSoNothingChangesWhenReleasesNameSlugs() {
    assertEquals("qits", slugs.slugOf("qits"));
  }

  @Test
  void noProjectIsNoSlugAndCostsNoRead() {
    assertNull(slugs.slugOf(null));
    assertNull(slugs.slugOf(" "));
    assertEquals(0, reads);
  }

  @Test
  void anUnknownProjectRereadsTheListingAtMostOncePerFloor() {
    assertEquals("qits", slugs.slugOf("qits"));
    listing.add(new ProjectDirectory.Project("p-new", "fresh"));

    // Within the floor the listing is not read again for a stranger.
    assertNull(slugs.slugOf("p-new"));
    assertEquals(1, reads);

    now = now.plus(ProjectSlugs.REFRESH_FLOOR);
    assertEquals("fresh", slugs.slugOf("p-new"));
    assertEquals(2, reads);
  }

  @Test
  void anUnreachableDirectoryIsNoSlugRatherThanAFailure() {
    failure = "qits-projects is down";
    assertNull(slugs.slugOf("8273c743-e0bb-4d93-90d4-391aa10d9151"));

    failure = null;
    now = now.plus(ProjectSlugs.REFRESH_FLOOR);
    assertEquals("qits", slugs.slugOf("8273c743-e0bb-4d93-90d4-391aa10d9151"));
  }

  @Test
  void eitherFormIsResolvedToTheProjectUuid() {
    // qits-3081: what a deployment request stores, whichever form the release named.
    assertEquals("8273c743-e0bb-4d93-90d4-391aa10d9151", slugs.idOf("qits"));
    assertEquals(
        "8273c743-e0bb-4d93-90d4-391aa10d9151",
        slugs.idOf("8273c743-e0bb-4d93-90d4-391aa10d9151"));
    assertEquals(1, reads);
  }

  @Test
  void anUnknownOrUnreadableProjectHasNoUuid() {
    assertNull(slugs.idOf(null));
    assertNull(slugs.idOf("stranger"));
    failure = "qits-projects is down";
    slugs.reset();
    assertNull(slugs.idOf("qits"));
  }

  @Test
  void theFormsOfAProjectAreItsValueUuidAndSlug() {
    assertEquals(
        Set.of("qits", "8273c743-e0bb-4d93-90d4-391aa10d9151"),
        slugs.formsOf("8273c743-e0bb-4d93-90d4-391aa10d9151"));
    assertEquals(Set.of("qits", "8273c743-e0bb-4d93-90d4-391aa10d9151"), slugs.formsOf("qits"));
    assertEquals(Set.of("stranger"), slugs.formsOf("stranger"));
    assertEquals(Set.of(), slugs.formsOf(" "));
  }
}
