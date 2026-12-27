package com.prguard.agent;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.prguard.analysis.FindingRepository;
import com.prguard.analysis.Verdict;
import com.prguard.common.ApiException;
import com.prguard.github.GitHubClient;
import com.prguard.github.GitHubException;
import com.prguard.github.GitHubPull;
import com.prguard.github.RepoRef;
import com.prguard.pipeline.PullTracker;
import com.prguard.pipeline.ReviewWorker;
import com.prguard.pipeline.WebLinks;
import com.prguard.project.ProjectRepository;
import com.prguard.review.Review;
import com.prguard.review.ReviewRepository;
import com.prguard.review.ReviewStatus;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/analyses")
public class AgentAnalysisController {
    private static final String SANDBOX = "dongguk-creative-fusion-2026/pr-guard-sandbox";
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentAnalysisController.class);
    @org.springframework.beans.factory.annotation.Value("${prguard.agent.public-sandbox:false}")
    private boolean publicSandbox;
    private static final Pattern URL = Pattern.compile(
            "^https://github\\.com/([A-Za-z0-9-]{1,39})/([A-Za-z0-9._-]{1,100})/pull/([1-9][0-9]{0,9})/?(?:[?#][^\\s]*)?$");
    private final AgentAccess access;
    private final ProjectRepository projects;
    private final GitHubClient github;
    private final PullTracker tracker;
    private final ReviewWorker worker;
    private final ReviewRepository reviews;
    private final FindingRepository findings;
    private final WebLinks links;

    public AgentAnalysisController(AgentAccess access, ProjectRepository projects, GitHubClient github,
            PullTracker tracker, ReviewWorker worker, ReviewRepository reviews, FindingRepository findings, WebLinks links) {
        this.access = access;
        this.projects = projects;
        this.github = github;
        this.tracker = tracker;
        this.worker = worker;
        this.reviews = reviews;
        this.findings = findings;
        this.links = links;
    }

    @PostMapping
    public ResponseEntity<Result> analyze(@RequestHeader(value = "Authorization", required = false) String header,
            @RequestBody Request request) {
        Long user = principal(header);
        var match = URL.matcher(request.prUrl() == null ? "" : request.prUrl().trim());
        if (!match.matches() || match.group(2).matches("\\.{1,2}")) throw invalidUrl();
        int number;
        try {
            number = Integer.parseInt(match.group(3));
        } catch (NumberFormatException e) {
            throw invalidUrl();
        }
        var repo = new RepoRef(match.group(1), match.group(2));
        if (user == null) requirePublic(repo);
        long project = projects.findIdByRepo(repo.owner(), repo.name()).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_CONNECTED", "연결된 저장소가 아닙니다."));
        if (user != null) access.requireMember(user, project);
        GitHubPull pull;
        try {
            pull = github.getPull(repo, number);
        } catch (GitHubException e) {
            if (e.status() == 429) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "GITHUB_RATE_LIMITED",
                    "GitHub 요청 한도에 도달해 현재 커밋을 확인하지 못했습니다. 잠시 후 다시 시도하세요.");
            if (e.status() == 403) throw new ApiException(HttpStatus.FORBIDDEN, "GITHUB_ACCESS_DENIED",
                    "GitHub가 서버의 PR 조회를 거부했습니다. 저장소 접근 설정을 확인하세요.");
            if (e.status() == 404) throw new ApiException(HttpStatus.NOT_FOUND, "PULL_NOT_FOUND", "PR을 찾을 수 없습니다.");
            throw e;
        }
        if (!"open".equals(pull.state())) throw new ApiException(HttpStatus.CONFLICT, "PULL_CLOSED", "닫힌 PR입니다.");
        boolean created = tracker.track(project, pull);
        if (created) worker.wake();
        Review review = reviews.basicReview(project, number, pull.head().sha());
        log.info("Agent analyze project={} pr={} sha={} review={} created={} anonymous={}",
                project, number, review.headSha(), review.id(), created, user == null);
        return ResponseEntity.status(created ? HttpStatus.ACCEPTED : HttpStatus.OK).body(result(review));
    }

    @GetMapping("/{id}")
    public Result get(@RequestHeader(value = "Authorization", required = false) String header, @PathVariable long id) {
        Long user = principal(header);
        Review review = reviews.findById(id).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "ANALYSIS_NOT_FOUND", "분석을 찾을 수 없습니다."));
        if (user == null) requirePublic(projects.findById(review.projectId()).orElseThrow().ref());
        else access.requireMember(user, review.projectId());
        log.info("Agent result review={} status={} anonymous={}", id, review.status(), user == null);
        return result(review);
    }

    private Long principal(String header) {
        if (publicSandbox && header == null) return null;
        return access.user(header);
    }

    private void requirePublic(RepoRef repo) {
        if (!SANDBOX.equalsIgnoreCase(repo.fullName()) || github.getRepo(repo).isPrivate()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "로그인이 필요합니다.");
        }
    }

    private Result result(Review review) {
        String web = links.webUrl();
        boolean done = review.status() == ReviewStatus.DONE;
        return new Result(review.id(), review.headSha(), review.status(), review.verdict(), review.summary(),
                done ? findings.findByReview(review.id()) : List.of(),
                done ? reviews.changeEvidence(review.id()).orElse(null) : null,
                web == null || web.isBlank() ? null : web.replaceAll("/$", "") + "/agent/reports/" + review.id());
    }

    private static ApiException invalidUrl() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PR_URL", "GitHub PR 링크를 입력하세요.");
    }

    public record Request(String prUrl) {}
    public record Result(long analysisId, String headSha, ReviewStatus status, Verdict verdict, String summary,
            List<FindingRepository.StoredFinding> findings, @JsonRawValue String changeEvidence, String reportUrl) {}
}
