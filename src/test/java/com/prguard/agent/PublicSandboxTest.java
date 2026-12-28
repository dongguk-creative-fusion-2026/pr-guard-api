package com.prguard.agent;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.prguard.analysis.FindingRepository;
import com.prguard.common.ApiException;
import com.prguard.github.GitHubClient;
import com.prguard.github.GitHubRepo;
import com.prguard.github.RepoRef;
import com.prguard.pipeline.PullTracker;
import com.prguard.pipeline.ReviewWorker;
import com.prguard.pipeline.WebLinks;
import com.prguard.project.Project;
import com.prguard.project.ProjectRepository;
import com.prguard.review.Review;
import com.prguard.review.ReviewRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PublicSandboxTest {
    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final GitHubClient github = mock(GitHubClient.class);
    private final ReviewRepository reviews = mock(ReviewRepository.class);
    private final FindingRepository findings = mock(FindingRepository.class);
    private final AgentAnalysisController controller = new AgentAnalysisController(mock(AgentAccess.class),
            projects, github, mock(PullTracker.class), mock(ReviewWorker.class), reviews, findings, new WebLinks(null), null, null, null,
            mock(com.prguard.execution.SqsCostService.class), new RegionalPrices("us-east-1",""));

    @Test void anonymousKnowledgeOfAReviewIdDoesNotGrantAccessToOtherProjects() {
        ReflectionTestUtils.setField(controller, "publicSandbox", true);
        var review = mock(Review.class);
        var project = mock(Project.class);
        when(reviews.findById(4)).thenReturn(Optional.of(review));
        when(review.projectId()).thenReturn(7L);
        when(projects.findById(7)).thenReturn(Optional.of(project));
        when(project.ref()).thenReturn(new RepoRef("other", "pr-guard-sandbox"));
        assertThatThrownBy(() -> controller.get(null, 4)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("AUTH_REQUIRED");
        verifyNoInteractions(github, findings);
    }

    @Test void anonymousAnalysisStopsIfTheSandboxBecomesPrivate() {
        ReflectionTestUtils.setField(controller, "publicSandbox", true);
        var ref = new RepoRef("dongguk-creative-fusion-2026", "pr-guard-sandbox");
        var repo = mock(GitHubRepo.class);
        when(repo.isPrivate()).thenReturn(true);
        when(github.getRepo(ref)).thenReturn(repo);
        var request = new AgentAnalysisController.Request("https://github.com/" + ref.fullName() + "/pull/25");
        assertThatThrownBy(() -> controller.analyze(null, request)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("AUTH_REQUIRED");
        verifyNoInteractions(projects, reviews, findings);
    }
}
