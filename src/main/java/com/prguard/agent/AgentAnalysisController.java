package com.prguard.agent;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.prguard.pull.InvariantExecutionService;
import com.prguard.pull.InvariantRuleCompiler;
import com.prguard.pull.InvariantSuggestionController;
import com.prguard.pull.PullRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import com.prguard.analysis.FindingRepository;
import com.prguard.analysis.Verdict;
import com.prguard.common.ApiException;
import com.prguard.execution.SqsCost;
import com.prguard.execution.SqsCostService;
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
    private final PullRequestRepository pulls;
    private final InvariantExecutionService execution;
    private final InvariantSuggestionController suggestions;

    @org.springframework.beans.factory.annotation.Value("${prguard.cost.monthly-runs:0}")
    private long monthlyRuns;
    private final RegionalPrices prices;
    private final AgentAccess access;
    private final ProjectRepository projects;
    private final GitHubClient github;
    private final PullTracker tracker;
    private final ReviewWorker worker;
    private final ReviewRepository reviews;
    private final FindingRepository findings;
    private final WebLinks links;
    private final SqsCostService costs;

    @Autowired
    public AgentAnalysisController(AgentAccess access, ProjectRepository projects, GitHubClient github,
            PullTracker tracker, ReviewWorker worker, ReviewRepository reviews, FindingRepository findings, WebLinks links,
            PullRequestRepository pulls, InvariantExecutionService execution, InvariantSuggestionController suggestions,
            SqsCostService costs, RegionalPrices prices) {
        this.pulls = pulls;
        this.execution = execution;
        this.suggestions = suggestions;
        this.prices = prices;
        this.access = access;
        this.projects = projects;
        this.github = github;
        this.tracker = tracker;
        this.worker = worker;
        this.reviews = reviews;
        this.findings = findings;
        this.links = links;
        this.costs = costs;
    }

    @PostMapping
    public ResponseEntity<Result> analyze(@RequestHeader(value = "Authorization", required = false) String header,
            @RequestBody Request request) {
        var target = resolve(header, request.prUrl(), false);
        var pull = target.pull();
        long project = target.project();
        int number = pull.number();
        if (!"open".equals(pull.state())) throw new ApiException(HttpStatus.CONFLICT, "PULL_CLOSED", "닫힌 PR입니다.");
        boolean created = tracker.track(project, pull);
        if (created) worker.wake();
        Review review = reviews.basicReview(project, number, pull.head().sha());
        log.info("Agent analyze project={} pr={} sha={} review={} created={} anonymous={}",
                project, number, review.headSha(), review.id(), created, header == null);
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

    /** Read the latest review without creating or waking a review job. */
    @GetMapping("/lookup")
    public Lookup lookup(@RequestHeader(value = "Authorization", required = false) String header,
                         @RequestParam String prUrl) {
        var target = resolve(header, prUrl, false);
        var pull = target.pull();
        return new Lookup(pull.head().sha(), reviews.latestForPull(target.project(), pull.number())
                .map(this::result).orElse(null), pull.title());
    }

    @GetMapping("/projects")
    public List<String> repositories(@RequestHeader(value = "Authorization", required = false) String header) {
        Long user = principal(header);
        if (user != null) return access.repositories(user);
        var repo = RepoRef.parse(SANDBOX);
        requirePublic(repo);
        return projects.findIdByRepo(repo.owner(), repo.name()).isPresent() ? List.of(SANDBOX) : List.of();
    }

    @GetMapping("/pulls")
    public List<PullSummary> pulls(@RequestHeader(value = "Authorization", required = false) String header,
                                   @RequestParam String repository) {
        Long user = principal(header);
        RepoRef repo;
        try { repo = RepoRef.parse(repository); }
        catch (IllegalArgumentException e) { throw invalidUrl(); }
        long project = authorize(user, repo);
        return pulls.findByProject(project).stream().filter(p -> p.isOpen())
                .map(p -> new PullSummary(p.number(), p.title(), p.headSha(), p.latestReviewStatus())).toList();
    }

    @GetMapping("/invariants/status")
    public InvariantStatus status(@RequestHeader(value = "Authorization", required = false) String header,
                                  @RequestParam String prUrl) {
        var target = resolve(header, prUrl, false);
        var pull = target.pull();
        var run = execution.latest(target.project(), pull.number()).path("run");
        return new InvariantStatus(pull.head().sha(), run);
    }

    @PostMapping("/invariants/suggest")
    public InvariantSuggestionController.Suggestions suggest(@RequestHeader(value = "Authorization", required = false) String header,
                                                           @RequestBody Request request) {
        var target = resolve(header, request.prUrl(), true);
        return suggestions.suggest(target.project(), target.pull().number());
    }

    @PostMapping("/invariants/run")
    public JsonNode run(@RequestHeader(value = "Authorization", required = false) String header, @RequestBody RunRequest request) {
        var target = resolve(header, request.prUrl(), true);
        if (!"post-author-preserved-on-update".equals(request.ruleId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVARIANT_NOT_EXECUTABLE", "지원하지 않는 규칙입니다.");
        }
        if (request.headSha() == null || !request.headSha().equals(target.pull().head().sha())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVARIANT_PR_CHANGED", "현재 커밋을 다시 확인하세요.");
        }
        if (!"open".equals(target.pull().state())) throw new ApiException(HttpStatus.CONFLICT, "PULL_CLOSED", "닫힌 PR입니다.");
        var candidate = InvariantRuleCompiler.compile("게시글 수정 전후 작성자 ID는 같아야 한다");
        return execution.start(target.project(), target.pull().number(), candidate, request.headSha());
    }

    private long authorize(Long user, RepoRef repo) {
        if (user == null) requirePublic(repo);
        long project = projects.findIdByRepo(repo.owner(), repo.name()).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_CONNECTED", "연결된 저장소가 아닙니다."));
        if (user != null) access.requireMember(user, project);
        return project;
    }

    private Target resolve(String header, String prUrl, boolean memberOnly) {
        Long user = memberOnly ? Long.valueOf(access.user(header)) : principal(header);
        var match = URL.matcher(prUrl == null ? "" : prUrl.trim());
        if (!match.matches() || match.group(2).matches("\\.{1,2}")) throw invalidUrl();
        int number;
        try {
            number = Integer.parseInt(match.group(3));
        } catch (NumberFormatException e) {
            throw invalidUrl();
        }
        var repo = new RepoRef(match.group(1), match.group(2));
        long project = authorize(user, repo);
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
        if (pull == null || pull.head() == null || pull.head().sha() == null) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "PULL_UNAVAILABLE", "PR의 현재 커밋을 확인하지 못했습니다.");
        }
        return new Target(project, pull);
    }

    private record Target(long project, GitHubPull pull) {}
    public record PullSummary(int number, String title, String headSha, String status) {}
    public record InvariantStatus(String currentHeadSha, JsonNode run) {}
    public record RunRequest(String prUrl, String ruleId, String headSha) {}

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
        String evidence = done ? reviews.changeEvidence(review.id()).orElse(null) : null;
        var measured = done ? costs.forReview(review.id(), review.headSha()) : null;
        return new Result(review.id(), review.prNumber(), review.headSha(), review.status(), review.verdict(), review.summary(),
                done ? findings.findByReview(review.id()) : List.of(),
                evidence,
                web == null || web.isBlank() ? null : web.replaceAll("/$", "") + "/agent/reports/" + review.id(),
                measured, done ? AwsCostReview.build(evidence, measured, monthlyRuns, prices) : null,
                projects.findById(review.projectId()).map(project -> project.ref().fullName()).orElse(null));
    }

    private static ApiException invalidUrl() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PR_URL", "GitHub PR 링크를 입력하세요.");
    }

    public record Request(String prUrl) {}
    public record Lookup(String currentHeadSha, Result review, String title) {}
    public record Result(long analysisId, int prNumber, String headSha, ReviewStatus status, Verdict verdict, String summary,
            List<FindingRepository.StoredFinding> findings, @JsonRawValue String changeEvidence, String reportUrl,
            SqsCost.Comparison sqsCost, AwsCostReview costReview, String repository) {
        @com.fasterxml.jackson.annotation.JsonProperty("awsCost")
        public SqsCost.AwsComparison awsCost() {
            return SqsCost.awsComparison(sqsCost);
        }
    }
}
