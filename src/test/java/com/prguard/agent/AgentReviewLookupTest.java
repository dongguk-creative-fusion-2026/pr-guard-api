package com.prguard.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.prguard.analysis.FindingRepository;
import com.prguard.github.GitHubClient;
import com.prguard.github.GitHubPull;
import com.prguard.github.RepoRef;
import com.prguard.pipeline.PullTracker;
import com.prguard.pipeline.ReviewWorker;
import com.prguard.pipeline.WebLinks;
import com.prguard.project.ProjectRepository;
import com.prguard.review.ReviewRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AgentReviewLookupTest {
    @Test void lookupDoesNotStartAnalysisWhenReviewIsMissing() {
        var access = mock(AgentAccess.class);
        var projects = mock(ProjectRepository.class);
        var github = mock(GitHubClient.class);
        var tracker = mock(PullTracker.class);
        var worker = mock(ReviewWorker.class);
        var reviews = mock(ReviewRepository.class);
        var pull = mock(GitHubPull.class, RETURNS_DEEP_STUBS);
        var repo = new RepoRef("owner", "repo");
        when(access.user("Bearer token")).thenReturn(7L);
        when(projects.findIdByRepo("owner", "repo")).thenReturn(Optional.of(3L));
        when(github.getPull(repo, 24)).thenReturn(pull);
        when(pull.head().sha()).thenReturn("current-sha");
        when(reviews.latestForPull(3L, 24)).thenReturn(Optional.empty());
        var controller = new AgentAnalysisController(access, projects, github, tracker, worker,
                reviews, mock(FindingRepository.class), new WebLinks(null), null, null, null, null, null);
        var result = controller.lookup("Bearer token", "https://github.com/owner/repo/pull/24");
        assertThat(result.currentHeadSha()).isEqualTo("current-sha");
        assertThat(result.review()).isNull();
        verify(access).requireMember(7L, 3L);
        verifyNoInteractions(tracker, worker);
    }
}
