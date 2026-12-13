package com.platform.almbackend.collab;

import com.platform.almbackend.collab.IssueActivityService.ActivityResponse;
import com.platform.almbackend.collab.CollaborationService.CommentResponse;
import com.platform.almbackend.collab.IssueLinkService.LinkResponse;
import com.platform.almbackend.collab.IssueLinkService.LinkView;
import com.platform.almbackend.collab.IssueLinkService.WebLinkOutcome;
import com.platform.almbackend.collab.IssueLinkService.WebLinkResponse;
import com.platform.almbackend.collab.CollaborationService.WorklogResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static com.platform.almbackend.issue.IssueController.userId;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequiredArgsConstructor
public class CollaborationController {
    private final CollaborationService service;
    private final IssueLinkService linkService;
    private final IssueActivityService activityLog;

    public record CommentRequest(String body, List<Long> mentionedUserIds) {}
    public record WorklogRequest(BigDecimal hours, String comment, LocalDate workedOn) {}
    public record LinkRequest(long targetId, String type) {}
    public record WebLinkRequest(String url, String title, String kind) {}

    @Tag(name = "Comments")
    @Operation(summary = "이슈의 댓글을 조회한다")
    @GetMapping("/api/alm/issues/{issueId}/comments")
    public List<CommentResponse> comments(@Parameter(description = "이슈 ID") @PathVariable long issueId, @AuthenticationPrincipal Jwt jwt) {
        return service.comments(userId(jwt), issueId);
    }

    @Tag(name = "Comments")
    @Operation(summary = "이슈에 댓글을 단다")
    @PostMapping("/api/alm/issues/{issueId}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    public CommentResponse addComment(@Parameter(description = "이슈 ID") @PathVariable long issueId, @RequestBody CommentRequest request, @AuthenticationPrincipal Jwt jwt) {
        return service.addComment(userId(jwt), issueId, request.body(), request.mentionedUserIds());
    }

    @Tag(name = "Comments")
    @Operation(summary = "댓글 본문과 멘션을 수정한다")
    @PutMapping("/api/alm/comments/{id}")
    public CommentResponse updateComment(@Parameter(description = "댓글 ID") @PathVariable long id, @RequestBody CommentRequest request, @AuthenticationPrincipal Jwt jwt) {
        return service.updateComment(userId(jwt), id, request.body(), request.mentionedUserIds());
    }

    @Tag(name = "Comments")
    @Operation(summary = "댓글을 삭제한다")
    @DeleteMapping("/api/alm/comments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteComment(@Parameter(description = "댓글 ID") @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        service.deleteComment(userId(jwt), id);
    }

    @Tag(name = "Worklogs")
    @Operation(summary = "프로젝트의 작업 시간 기록을 기간으로 집계한다")
    @GetMapping("/api/alm/projects/{projectId}/worklogs")
    public List<CollaborationService.ProjectWorklogRow> projectWorklogs(
            @Parameter(description = "프로젝트 ID") @PathVariable long projectId,
            @Parameter(description = "집계 시작일(포함). 생략하면 처음부터")
            @org.springframework.web.bind.annotation.RequestParam(required = false) LocalDate since,
            @Parameter(description = "집계 종료일(포함). 생략하면 끝까지")
            @org.springframework.web.bind.annotation.RequestParam(required = false) LocalDate until,
            @AuthenticationPrincipal Jwt jwt) {
        return service.projectWorklogs(userId(jwt), projectId, since, until);
    }

    @Tag(name = "Worklogs")
    @Operation(summary = "이슈의 작업 시간 기록을 조회한다")
    @GetMapping("/api/alm/issues/{issueId}/worklogs")
    public List<WorklogResponse> worklogs(@Parameter(description = "이슈 ID") @PathVariable long issueId, @AuthenticationPrincipal Jwt jwt) {
        return service.worklogs(userId(jwt), issueId);
    }

    @Tag(name = "Worklogs")
    @Operation(summary = "이슈에 작업 시간을 기록한다")
    @PostMapping("/api/alm/issues/{issueId}/worklogs")
    @ResponseStatus(HttpStatus.CREATED)
    public WorklogResponse addWorklog(@Parameter(description = "이슈 ID") @PathVariable long issueId, @RequestBody WorklogRequest request, @AuthenticationPrincipal Jwt jwt) {
        return service.addWorklog(userId(jwt), issueId, request.hours(), request.comment(), request.workedOn());
    }

    @Tag(name = "Worklogs")
    @Operation(summary = "작업 시간 기록을 삭제한다")
    @DeleteMapping("/api/alm/worklogs/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteWorklog(@Parameter(description = "작업 시간 기록 ID") @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        service.deleteWorklog(userId(jwt), id);
    }

    @Tag(name = "Issue Links")
    @Operation(summary = "이슈에 걸린 연결을 조회한다")
    @GetMapping("/api/alm/issues/{issueId}/links")
    public List<LinkView> links(@Parameter(description = "이슈 ID") @PathVariable long issueId, @AuthenticationPrincipal Jwt jwt) {
        return linkService.links(userId(jwt), issueId);
    }

    @Tag(name = "Issue Links")
    @Operation(summary = "프로젝트에 걸린 이슈 연결을 한 번에 조회한다", description = "출발(sourceId)이나 도착(targetId)이 이 프로젝트의 "
            + "이슈인 연결을 id 순으로 최대 10000건 돌려준다. X-Total-Count 헤더는 자르기 전 건수다. 한쪽이라도 보관된 이슈면 빠진다. "
            + "다른 프로젝트 이슈와의 연결도 나오지만 이슈 정보는 ID뿐이다. 프로젝트 VIEW 권한이 필요하다.")
    @GetMapping("/api/alm/projects/{projectId}/links")
    public ResponseEntity<List<LinkResponse>> projectLinks(@Parameter(description = "프로젝트 ID") @PathVariable long projectId, @AuthenticationPrincipal Jwt jwt) {
        IssueLinkService.ProjectLinks result = linkService.projectLinks(userId(jwt), projectId);
        return ResponseEntity.ok().header("X-Total-Count", String.valueOf(result.total())).body(result.items());
    }

    /** 경로의 이슈가 source — blocks면 "이 이슈가 target을 차단" */
    @Tag(name = "Issue Links")
    @Operation(summary = "이슈를 다른 이슈와 연결한다")
    @PostMapping("/api/alm/issues/{issueId}/links")
    @ResponseStatus(HttpStatus.CREATED)
    public LinkResponse addLink(@Parameter(description = "이슈 ID") @PathVariable long issueId, @RequestBody LinkRequest request, @AuthenticationPrincipal Jwt jwt) {
        return linkService.addLink(userId(jwt), issueId, request.targetId(), request.type());
    }

    @Tag(name = "Issue Links")
    @Operation(summary = "이슈 연결을 끊는다")
    @DeleteMapping("/api/alm/links/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeLink(@Parameter(description = "이슈 연결 ID") @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        linkService.removeLink(userId(jwt), id);
    }

    @Tag(name = "Web Links")
    @Operation(summary = "이슈에 걸린 외부 링크(PR·커밋·웹)를 최신순으로 조회한다")
    @GetMapping("/api/alm/issues/{issueId}/web-links")
    public List<WebLinkResponse> webLinks(@Parameter(description = "이슈 ID") @PathVariable long issueId, @AuthenticationPrincipal Jwt jwt) {
        return linkService.webLinks(userId(jwt), issueId);
    }

    /** 같은 issueId+url이면 새로 만들지 않고 기존 링크를 200으로 돌려준다(멱등, 커밋 파서 재실행 대비) */
    @Tag(name = "Web Links")
    @Operation(summary = "이슈에 외부 링크(PR·커밋·웹)를 붙인다")
    @PostMapping("/api/alm/issues/{issueId}/web-links")
    public ResponseEntity<WebLinkResponse> addWebLink(@Parameter(description = "이슈 ID") @PathVariable long issueId, @RequestBody WebLinkRequest request, @AuthenticationPrincipal Jwt jwt) {
        WebLinkOutcome outcome = linkService.addWebLink(userId(jwt), issueId, request.url(), request.title(), request.kind());
        return ResponseEntity.status(outcome.created() ? HttpStatus.CREATED : HttpStatus.OK).body(outcome.link());
    }

    @Tag(name = "Web Links")
    @Operation(summary = "외부 링크를 삭제한다")
    @DeleteMapping("/api/alm/web-links/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeWebLink(@Parameter(description = "외부 링크 ID") @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        linkService.removeWebLink(userId(jwt), id);
    }

    @Tag(name = "Issue History")
    @Operation(summary = "이슈의 활동 피드를 조회한다")
    @GetMapping("/api/alm/issues/{issueId}/activity")
    public List<ActivityResponse> activity(@Parameter(description = "이슈 ID") @PathVariable long issueId, @AuthenticationPrincipal Jwt jwt) {
        return activityLog.activity(userId(jwt), issueId);
    }
}
