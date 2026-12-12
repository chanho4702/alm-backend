package com.platform.almbackend.imports;

import com.platform.almbackend.attachment.AttachmentStorage;
import com.platform.almbackend.domain.ImportOrigin;
import com.platform.almbackend.domain.IssueResolution;
import com.platform.almbackend.domain.IssueTypeDef;
import com.platform.almbackend.domain.PriorityDef;
import com.platform.almbackend.domain.Project;
import com.platform.almbackend.imports.ImportDtos.CompleteRequest;
import com.platform.almbackend.imports.ImportDtos.Imported;
import com.platform.almbackend.imports.ImportDtos.KeyCheckRequest;
import com.platform.almbackend.imports.ImportDtos.KeyCheckResponse;
import com.platform.almbackend.imports.ImportDtos.LinkTypeInfo;
import com.platform.almbackend.imports.ImportDtos.Missing;
import com.platform.almbackend.imports.ImportDtos.NamedId;
import com.platform.almbackend.imports.ImportDtos.ProjectInfo;
import com.platform.almbackend.imports.ImportDtos.Stats;
import com.platform.almbackend.imports.ImportDtos.StatusInfo;
import com.platform.almbackend.imports.ImportDtos.Taken;
import com.platform.almbackend.realtime.RealtimeBus;
import com.platform.almbackend.realtime.RealtimeSignal;
import com.platform.almbackend.repository.ImportOriginRepository;
import com.platform.almbackend.settings.RegistryService;
import com.platform.almbackend.settings.SchemeService;
import com.platform.almbackend.settings.SettingsBody;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 이관의 앞뒤 — 대상 프로젝트가 받을 수 있는 값, 키 충돌, 대조 집계, 마감 */
@Service
@RequiredArgsConstructor
public class ImportProjectService {
    private final ImportSupport support;
    private final SchemeService schemes;
    private final RegistryService registry;
    private final ImportOriginRepository origins;
    private final AttachmentStorage storage;
    private final ImportedAttachmentWriter attachments;
    private final ObjectProvider<RealtimeBus> realtime;
    private final JdbcTemplate jdbc;

    @Value("${platform.alm.storage.files-dir:./data/attachments}")
    private String filesDir;

    @Transactional(readOnly = true)
    public ProjectInfo info(long projectId) {
        Project project = support.requireWritable(projectId);
        SettingsBody body = schemes.body(projectId);
        Map<String, List<String>> statusIds = new LinkedHashMap<>();
        List<NamedId> types = new ArrayList<>();
        for (IssueTypeDef type : registry.issueTypes()) {
            // 하위 작업 계층은 활성 목록과 무관하게 쓸 수 있다(SchemeService.assertTypeEnabled와 같은 규칙)
            if (!body.enabledTypes().contains(type.getId()) && !"subtask".equals(schemes.typeLevel(type.getId()))) continue;
            types.add(new NamedId(type.getId(), type.getName()));
            statusIds.put(type.getId(), body.workflowFor(type.getId()).statuses().stream().map(SettingsBody.WorkflowStatus::id).toList());
        }
        List<NamedId> priorities = registry.priorities().stream()
                .filter(p -> body.enabledPriorities().contains(p.getId()))
                .map((PriorityDef p) -> new NamedId(p.getId(), p.getName())).toList();
        Long issueCount = jdbc.queryForObject("select count(*) from issue where project_id = ?", Long.class, projectId);
        return new ProjectInfo(project.getId(), project.getKey(), project.getName(), issueCount == null ? 0 : issueCount,
                project.getLastIssueNumber(), types,
                body.workflowFor(null).statuses().stream().map(s -> new StatusInfo(s.id(), s.name(), s.kind())).toList(),
                statusIds, priorities,
                registry.linkTypes().stream()
                        .map(l -> new LinkTypeInfo(l.getId(), l.getName(), l.getOutward(), l.getInward())).toList(),
                Arrays.stream(IssueResolution.values()).map(Enum::name).toList(),
                attachments.maxBytes(), freeBytes());
    }

    /** S3는 남은 공간을 알려 주지 않는다 — 모르면 null이고, 화면은 "확인할 수 없음"으로 보인다 */
    private Long freeBytes() {
        if (storage.defaultBucket() != null) return null;
        File dir = new File(filesDir).getAbsoluteFile();
        while (dir != null && !dir.exists()) dir = dir.getParentFile();
        return dir == null ? null : dir.getUsableSpace();
    }

    /** 그 번호를 이미 쓰는 이슈와, 이미 가져온 원본 이슈 */
    @Transactional(readOnly = true)
    public KeyCheckResponse checkKeys(long projectId, KeyCheckRequest request) {
        Project project = support.requireWritable(projectId);
        List<Taken> taken = new ArrayList<>();
        Set<Long> numbers = new LinkedHashSet<>(request.numbers());
        if (!numbers.isEmpty()) {
            List<Object> args = new ArrayList<>();
            args.add(projectId);
            args.addAll(numbers);
            List<long[]> rows = jdbc.query("select id, issue_number from issue where project_id = ? and issue_number in ("
                            + String.join(",", Collections.nCopies(numbers.size(), "?")) + ") order by issue_number",
                    (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}, args.toArray());
            Map<Long, String> keys = new HashMap<>();
            if (!rows.isEmpty()) {
                origins.findByProjectIdAndKindAndTargetIdIn(projectId, ImportOrigin.Kind.ISSUE, rows.stream().map(r -> r[0]).toList())
                        .forEach(o -> keys.put(o.getTargetId(), o.getImportKey()));
            }
            for (long[] row : rows) taken.add(new Taken(row[1], project.getKey() + "-" + row[1], keys.get(row[0])));
        }
        List<Imported> imported = request.importKeys().isEmpty() ? List.of()
                : origins.findByProjectIdAndKindAndImportKeyIn(projectId, ImportOrigin.Kind.ISSUE, request.importKeys()).stream()
                        .map(o -> new Imported(o.getImportKey(), o.getTargetId())).toList();
        return new KeyCheckResponse(taken, imported);
    }

    /** 대조용 집계 — "가져온 적 있는 수"가 아니라 <b>지금 있는 수</b>다. 사람이 지운 것은 missing으로 따로 센다 */
    @Transactional(readOnly = true)
    public Stats stats(long projectId, String source) {
        long[] issue = count(projectId, source, "ISSUE", "issue");
        long[] comment = count(projectId, source, "COMMENT", "issue_comment");
        long[] attachment = count(projectId, source, "ATTACHMENT", "issue_attachment");
        Long bytes = jdbc.queryForObject("select coalesce(sum(a.size_bytes), 0) from alm_import_origin o "
                        + "join issue_attachment a on a.id = o.target_id "
                        + "where o.project_id = ? and o.source = ? and o.kind = 'ATTACHMENT'", Long.class, projectId, source);
        Long watchers = jdbc.queryForObject("select count(*) from alm_import_origin o "
                        + "join issue_watcher w on w.issue_id = o.issue_id and w.user_id = o.target_id "
                        + "where o.project_id = ? and o.source = ? and o.kind = 'WATCHER'", Long.class, projectId, source);
        return new Stats(issue[1], comment[1], attachment[1], bytes == null ? 0 : bytes,
                count(projectId, source, "WORKLOG", "worklog")[1], count(projectId, source, "LINK", "issue_link")[1],
                watchers == null ? 0 : watchers,
                new Missing(issue[0] - issue[1], comment[0] - comment[1], attachment[0] - attachment[1]));
    }

    /** {가져온 적 있는 수, 지금 있는 수}. table은 이 클래스의 상수만 온다 */
    private long[] count(long projectId, String source, String kind, String table) {
        return jdbc.queryForObject("select count(*), count(t.id) from alm_import_origin o left join " + table
                        + " t on t.id = o.target_id where o.project_id = ? and o.source = ? and o.kind = ?",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}, projectId, source, kind);
    }

    /**
     * 한 번의 실행이 끝났다 — 감사 로그 한 줄과 프로젝트 실시간 신호 한 번. 이슈마다 내지 않는 대신 여기서 열려 있는 화면이
     * 한 번 다시 읽는다. 같은 runId로 다시 불러도 한 번만 남는다.
     */
    @Transactional
    public void complete(long actorId, long projectId, CompleteRequest request) {
        Project project = support.requireWritable(projectId);
        String eventId = "import-" + request.runId();
        // 나란히 온 마감은 유니크 제약이 가른다 — 줄을 남긴 쪽만 신호를 낸다
        int inserted = jdbc.update("insert into audit_log (event_id, event_type, actor_id, project_id, target_key, summary, occurred_at) "
                        + "values (?, 'ISSUES_IMPORTED', ?, ?, ?, ?, ?) on conflict (event_id) do nothing",
                eventId, actorId, projectId, project.getKey(),
                "외부 이관: 이슈 " + request.issues() + " · 댓글 " + request.comments() + " · 첨부 " + request.attachments()
                        + " · 실패 " + request.failed(), ImportSupport.timestamp(ImportSupport.now()));
        if (inserted == 0) return;
        RealtimeSignal signal = new RealtimeSignal(null, "issue", "imported", projectId, null, null, null, null, null,
                actorId, ImportSupport.now());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                realtime.ifAvailable(bus -> bus.publish(signal));
            }
        });
    }
}
