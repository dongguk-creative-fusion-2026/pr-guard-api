package com.prguard.pipeline;

import com.prguard.github.GitHubPull;
import com.prguard.pull.PullRequestRepository;
import com.prguard.review.ReviewRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PullTracker {
    private final PullRequestRepository pulls;
    private final ReviewRepository reviews;

    public PullTracker(PullRequestRepository pulls, ReviewRepository reviews) {
        this.pulls = pulls;
        this.reviews = reviews;
    }

    /** Commit the pull snapshot and canonical review together before waking the worker. */
    @Transactional
    public boolean track(long projectId, GitHubPull pr) {
        pulls.upsertOpen(projectId, pr);
        String sha = pr.head().sha();
        boolean queued = reviews.createPending(projectId, pr.number(), sha);
        reviews.supersedeOlder(projectId, pr.number(), sha);
        return queued;
    }
}
