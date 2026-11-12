package com.labelhub.backend.ownerreview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.labelhub.backend.ai.AiReviewQualityRepository;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

@ExtendWith(MockitoExtension.class)
class OwnerReviewRepositoryTest {

  private static final LocalDateTime START = LocalDateTime.of(2026, 11, 5, 0, 0);
  private static final LocalDateTime END = LocalDateTime.of(2026, 11, 12, 0, 0);

  @Mock
  private JdbcTemplate jdbcTemplate;

  @Mock
  private AiReviewQualityRepository qualityRepository;

  private OwnerReviewRepository repository;

  @BeforeEach
  void setUp() {
    repository = new OwnerReviewRepository(jdbcTemplate, qualityRepository);
  }

  @Test
  void taskAnnotationsUseTaskGlobalItemIndex() {
    repository.listTaskAnnotations(1L, 28L, null, 20, 0);

    ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate).query(
        sqlCaptor.capture(),
        org.mockito.ArgumentMatchers.<RowMapper<OwnerReviewRepository.AnnotationRecord>>any(),
        eq(1L),
        eq(28L),
        eq(20),
        eq(0));

    String sql = sqlCaptor.getValue();
    assertThat(sql)
        .contains("FROM task_items ti")
        .contains("ti.position_no")
        .contains("ti.task_id = a.task_id")
        .contains("ti.item_id = a.item_id")
        .contains("ORDER BY annotation_rows.item_index ASC, annotation_rows.labeler_name ASC, annotation_rows.annotation_id ASC");
    assertThat(sql)
        .doesNotContain("ranked.labeler_id = a.labeler_id")
        .doesNotContain("ranked.id <= a.id");
  }

  @Test
  void auditLogUsesTaskGlobalItemIndex() {
    repository.listTaskAuditLogForExport(1L, 28L, false);

    ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate).query(
        sqlCaptor.capture(),
        org.mockito.ArgumentMatchers.<RowMapper<OwnerReviewRepository.AuditLogRecord>>any(),
        eq(1L),
        eq(28L));

    String sql = sqlCaptor.getValue();
    assertThat(sql)
        .contains("FROM task_items ti")
        .contains("ti.position_no")
        .contains("ti.task_id = context_assignment.task_id")
        .contains("ti.item_id = context_assignment.item_id");
    assertThat(sql)
        .doesNotContain("ranked.labeler_id = context_assignment.labeler_id")
        .doesNotContain("ranked.id <= context_assignment.id");
  }

  @Test
  void countConsistencyDelegatesToSharedMetricAndKeepsOwnerScope() {
    when(qualityRepository.getQualityMatrix(any())).thenReturn(List.of(
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "approve", 4),
        new AiReviewQualityRepository.QualityMatrixRecord("REJECT", "return", 1),
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "revise", 3),
        new AiReviewQualityRepository.QualityMatrixRecord("NEED_HUMAN_REVIEW", "approve", 3)));

    OwnerReviewRepository.ConsistencyCounts counts = repository.countConsistency(1L, START, END);

    assertThat(counts.matched()).isEqualTo(5);
    assertThat(counts.total()).isEqualTo(11);
    ArgumentCaptor<AiReviewQualityRepository.QualityFilter> filter =
        ArgumentCaptor.forClass(AiReviewQualityRepository.QualityFilter.class);
    verify(qualityRepository).getQualityMatrix(filter.capture());
    assertThat(filter.getValue().ownerId()).isEqualTo(1L);
    assertThat(filter.getValue().reviewerId()).isNull();
    assertThat(filter.getValue().startAt()).isEqualTo(START);
    assertThat(filter.getValue().endExclusive()).isEqualTo(END);
    assertThat(filter.getValue().scopePredicate())
        .contains("tua.allocation_role = 'reviewer'")
        .contains("hr.reviewer_id");
    // 最终裁决子查询必须套同一份分配过滤器，只换别名，否则样本集合会漂移。
    assertThat(filter.getValue().scopePredicateHr2())
        .isEqualTo(filter.getValue().scopePredicate().replace("hr.reviewer_id", "hr2.reviewer_id"));
    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void countConsistencyByReviewerAttributesSamplesToFinalReviewerOnly() {
    when(qualityRepository.getQualityMatrixByReviewer(any())).thenReturn(List.of(
        new AiReviewQualityRepository.ReviewerQualityMatrixRecord(4L, "PASS", "approve", 4),
        new AiReviewQualityRepository.ReviewerQualityMatrixRecord(4L, "PASS", "return", 6),
        new AiReviewQualityRepository.ReviewerQualityMatrixRecord(5L, "REJECT", "return", 2)));

    Map<Long, OwnerReviewRepository.ConsistencyCounts> counts =
        repository.countConsistencyByReviewer(1L, START, END);

    assertThat(counts).containsOnlyKeys(4L, 5L);
    assertThat(counts.get(4L)).isEqualTo(new OwnerReviewRepository.ConsistencyCounts(4, 10));
    assertThat(counts.get(5L)).isEqualTo(new OwnerReviewRepository.ConsistencyCounts(2, 2));
    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void reviewerWorkloadSqlNoLongerComputesConsistency() {
    repository.listReviewerWorkloads(1L, START, END, 8);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate).query(
        sql.capture(),
        org.mockito.ArgumentMatchers.<RowMapper<OwnerReviewRepository.ReviewerWorkloadRecord>>any(),
        eq(1L),
        eq(Timestamp.valueOf(START)),
        eq(Timestamp.valueOf(END)),
        eq(8));
    assertThat(sql.getValue())
        .contains("avg_duration_sec")
        .doesNotContain("ai_review_jobs")
        .doesNotContain("consistency_matched");
    verifyNoInteractions(qualityRepository);
  }
}
