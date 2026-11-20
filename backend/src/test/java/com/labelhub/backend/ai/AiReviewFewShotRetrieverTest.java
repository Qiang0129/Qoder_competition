package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** 第6项独立检索核心的针对性测试：SQL 契约 + 打分/过滤/预算行为。 */
class AiReviewFewShotRetrieverTest {

  private final ObjectMapper mapper = new ObjectMapper();

  // ---------- Repository：参数化 SQL 契约 ----------

  /** 训练候选只取本任务 training，gold 让位用 NOT EXISTS，排除 item 全走占位符。 */
  @Test
  void repositoryUsesParameterizedSqlWithGoldGuardAndExclusions() {
    Fixture fixture = Fixture.create();

    fixture.repository().listTrainingCandidates(9L, new LinkedHashSet<>(List.of(1L, 2L, 3L)));

    Captured captured = fixture.captureQuery();
    assertThat(captured.sql()).contains("WHERE f.task_id = ?");
    assertThat(captured.sql()).contains("AND f.dataset_role = 'training'");
    assertThat(captured.sql()).contains(
        "AND NOT EXISTS (");
    assertThat(captured.sql()).contains("g.dataset_role = 'gold'");
    assertThat(captured.sql()).contains("WHERE g.task_id = f.task_id");
    assertThat(captured.sql()).contains("AND g.item_id = f.item_id");
    assertThat(captured.sql()).contains("AND f.item_id NOT IN (?, ?, ?)");
    assertThat(captured.sql()).contains("ORDER BY f.created_at DESC, f.id DESC");
    assertThat(captured.sql()).contains("LIMIT 100");
    // 排除 ID 不允许以值拼接进 SQL。
    assertThat(captured.sql()).doesNotContain("NOT IN (1, 2, 3)");
    assertThat(captured.args()).containsExactly(9L, 1L, 2L, 3L);
    assertThat(countPlaceholders(captured.sql())).isEqualTo(captured.args().length);
  }

  /** 空排除集不留下空 NOT IN，参数只剩 taskId。 */
  @Test
  void repositoryWithoutExclusionsKeepsSinglePlaceholder() {
    Fixture fixture = Fixture.create();

    fixture.repository().listTrainingCandidates(4L, Set.of());

    Captured captured = fixture.captureQuery();
    assertThat(captured.sql()).doesNotContain("NOT IN");
    assertThat(captured.args()).containsExactly(4L);
    assertThat(countPlaceholders(captured.sql())).isEqualTo(1);
  }

  // ---------- Retriever：Schema 匹配、打分、去重、预算、空集 ----------

  /** Schema 不匹配（多一个字段定义）的候选直接跳过，不进入 examples。 */
  @Test
  void retrieverSkipsCandidatesWithDifferentSchema() {
    ObjectNode schema = schema("name", "comment");
    JsonNode otherSchema = schema("name", "comment", "extra");
    AiReviewFewShotRepository.TrainingCandidate matching =
        candidate(1L, 11L, 101L, schema, raw("张三 好评"), answer("name", "张三"),
            answer("name", "张三"), "[\"name\"]", "FALSE_REJECT", "reason");
    AiReviewFewShotRepository.TrainingCandidate mismatched =
        candidate(2L, 12L, 102L, otherSchema, raw("张三 好评"), answer("name", "张三"),
            answer("name", "张三"), "[\"name\"]", "FALSE_REJECT", "reason");
    ObjectNode result = retrieve(schema, matching, mismatched);

    assertThat(ids(result, "sampleId")).containsExactly("1");
  }

  /** 坏 JSON 输入快照按保守语义跳过该候选，不影响其他候选。 */
  @Test
  void retrieverSkipsCandidateWithMalformedInputSnapshot() {
    ObjectNode schema = schema("name");
    AiReviewFewShotRepository.TrainingCandidate good =
        candidate(1L, 11L, 101L, schema, raw("同一文本"), answer("name", "同一文本"),
            null, "[\"name\"]", "PASS", "");
    AiReviewFewShotRepository.TrainingCandidate malformed =
        new AiReviewFewShotRepository.TrainingCandidate(
            2L,
            12L,
            1L,
            102L,
            Timestamp.valueOf(LocalDateTime.of(2026, 11, 1, 0, 0)),
            "PASS",
            "",
            "[]",
            answer("name", "同一文本").toString(),
            null,
            "[\"name\"]",
            "{not-json");
    ObjectNode result = retrieve(schema, answer("name", "同一文本"), malformed, good);

    assertThat(ids(result, "sampleId")).containsExactly("1");
  }

  /** 中文双字片段 Jaccard 决定排序：重叠更高的候选排前。 */
  @Test
  void retrieverRanksChineseOverlapFirst() {
    ObjectNode schema = schema("name", "comment");
    AiReviewFewShotRepository.TrainingCandidate closer =
        candidate(1L, 11L, 101L, schema, raw("张三写了一条好评"),
            answer("name", "张三", "comment", "好评"), null, "[\"name\"]", "PASS", "");
    AiReviewFewShotRepository.TrainingCandidate farther =
        candidate(2L, 12L, 102L, schema, raw("李四完全无关内容"),
            answer("name", "李四", "comment", "无关"), null, "[\"name\"]", "PASS", "");
    // 显式给出与 closer 有中文双字重叠（张三/好评）的当前文本，farther 无任何文本重合，
    // 确保排序由文本相似度决定，而非仅凭 sampleId。
    ObjectNode result = retrieve(schema, answer("name", "张三", "comment", "好评"), closer, farther);

    assertThat(ids(result, "sampleId")).containsExactly("1", "2");
    assertThat(result.path("examples").get(0).path("score").asDouble())
        .isGreaterThan(result.path("examples").get(1).path("score").asDouble());
  }

  /** 两相似度全 0 的候选不入选。 */
  @Test
  void retrieverDropsZeroSimilarityCandidates() {
    ObjectNode schema = schema("name", "comment");
    AiReviewFewShotRepository.TrainingCandidate unrelated =
        candidate(1L, 11L, 101L, schema, raw("xyz"), answer("name", "abc"),
            answer("name", "cba"), "[]", "PASS", "");
    ObjectNode result = retrieve(schema,
        answer("name", "张三", "comment", "中文内容"), unrelated);

    assertThat(result.path("examples").isArray()).isTrue();
    assertThat(result.path("examples")).isEmpty();
  }

  /** 同分时 sampleId 数值升序；同 itemId 去重只保留一个。 */
  @Test
  void retrieverSortsByScoreDescThenSampleIdAscAndDedupesItemId() {
    ObjectNode schema = schema("name");
    AiReviewFewShotRepository.TrainingCandidate second =
        candidate(2L, 12L, 101L, schema, raw("同一文本"), answer("name", "同一"), null, "[]", "PASS", "");
    AiReviewFewShotRepository.TrainingCandidate third =
        candidate(3L, 13L, 103L, schema, raw("同一文本"), answer("name", "同一"), null, "[]", "PASS", "");
    AiReviewFewShotRepository.TrainingCandidate first =
        candidate(4L, 14L, 101L, schema, raw("同一文本"), answer("name", "同一"), null, "[]", "PASS", "");
    ObjectNode result = retrieve(schema, answer("name", "同一"), third, first, second);

    // 候选3、4 同 itemId=101 与候选2 竞争：三者分数相同，id 升序选 2，
    // 但 id=2 与 id=4 同 itemId，先到先得（按排序后顺序），因此 2 与 3 入选。
    assertThat(ids(result, "sampleId")).containsExactly("2", "3");
  }

  /** 最多 3 例；超长（>4000 chars）候选跳过不占名额。 */
  @Test
  void retrieverCapsAtThreeExamplesAndSkipsOversized() {
    ObjectNode schema = schema("name");
    StringBuilder longText = new StringBuilder();
    for (int i = 0; i < 300; i++) {
      longText.append("超长字段").append(i).append("内容文本");
    }
    AiReviewFewShotRepository.TrainingCandidate oversized =
        candidate(1L, 11L, 101L, schema, raw(longText.toString()),
            answer("name", "同一文本"), null, "[]", "PASS", "");
    List<AiReviewFewShotRepository.TrainingCandidate> candidates = new ArrayList<>();
    candidates.add(oversized);
    for (long id = 2; id <= 6; id++) {
      candidates.add(candidate(id, 10L + id, 100L + id, schema, raw("同一文本"),
          answer("name", "同一文本"), null, "[]", "PASS", ""));
    }
    ObjectNode result = retrieve(schema, answer("name", "同一文本"),
        candidates.toArray(AiReviewFewShotRepository.TrainingCandidate[]::new));

    assertThat(ids(result, "sampleId")).containsExactly("2", "3", "4");
  }

  /** 无 Schema 或无候选时输出稳定空数组，retrievalVersion 不变。 */
  @Test
  void retrieverReturnsStableEmptyResultWithoutSchemaOrCandidates() {
    AiReviewFewShotRetriever retriever = new AiReviewFewShotRetriever(emptyRepository(), mapper);
    ObjectNode result = retriever.retrieve(1L, Set.of(2L), mapper.createObjectNode(),
        mapper.createObjectNode(), null);

    assertThat(result.path("retrievalVersion").asText()).isEqualTo("lexical-few-shot-v1");
    assertThat(result.path("examples")).isEmpty();

    ObjectNode withSchema = retriever.retrieve(1L, Set.of(), mapper.createObjectNode(),
        mapper.createObjectNode(), schema("name"));
    assertThat(withSchema.path("examples")).isEmpty();
  }

  /** correctedAnswer 为 null 保留 null，不把 return 原答案当正例。 */
  @Test
  void retrieverKeepsNullCorrectedAnswerAndStringIds() {
    ObjectNode schema = schema("name");
    AiReviewFewShotRepository.TrainingCandidate sample =
        candidate(1L, 11L, 101L, schema, raw("同一文本"), answer("name", "同一文本"),
            null, "[\"name\"]", "FIELD_CORRECTION", "说明");
    ObjectNode result = retrieve(schema, answer("name", "同一文本"), sample);

    JsonNode example = result.path("examples").get(0);
    assertThat(example.path("correctedAnswer").isNull()).isTrue();
    assertThat(example.path("originalAnswer").path("name").asText()).isEqualTo("同一文本");
    assertThat(example.path("sampleId").asText()).isEqualTo("1");
    assertThat(example.path("humanReviewId").asText()).isEqualTo("11");
    assertThat(example.path("itemId").asText()).isEqualTo("101");
    assertThat(example.path("fieldChanges").get(0).asText()).isEqualTo("name");
    assertThat(example.path("referenceInput").path("rawPayload").path("text").asText())
        .isEqualTo("同一文本");
    // 文本与字段均重叠，得分高于纯字段重叠分。
    assertThat(example.path("score").asDouble()).isGreaterThan(0.25);
  }

  /** 纠错加权读取 errorTypesJson 而非 humanDecision，纠偏候选得分更高排前。 */
  @Test
  void retrieverWeightsCorrectionFromErrorTypesNotHumanDecision() {
    ObjectNode schema = schema("name");
    AiReviewFewShotRepository.TrainingCandidate corrected =
        candidateWithErrorTypes(1L, 11L, 101L, schema, raw("同一文本"),
            answer("name", "同一文本"), null, "[\"name\"]", "[\"FALSE_REJECT\"]", "PASS", "");
    AiReviewFewShotRepository.TrainingCandidate plain =
        candidateWithErrorTypes(2L, 12L, 102L, schema, raw("同一文本"),
            answer("name", "同一文本"), null, "[\"name\"]", "[]", "FIELD_CORRECTION", "");
    ObjectNode result = retrieve(schema, answer("name", "同一文本"), plain, corrected);

    assertThat(ids(result, "sampleId")).containsExactly("1", "2");
    assertThat(result.path("examples").get(0).path("score").asDouble())
        .isGreaterThan(result.path("examples").get(1).path("score").asDouble());
  }

  // ---------- helpers ----------

  private static int countPlaceholders(String sql) {
    int count = 0;
    int index = sql.indexOf("?");
    while (index >= 0) {
      count++;
      index = sql.indexOf("?", index + 1);
    }
    return count;
  }

  private ObjectNode retrieve(
      JsonNode schema,
      JsonNode currentAnswer,
      AiReviewFewShotRepository.TrainingCandidate... candidates) {
    AiReviewFewShotRepository repository = mock(AiReviewFewShotRepository.class);
    when(repository.listTrainingCandidates(any(Long.class).longValue(), any())).thenReturn(List.of(candidates));
    return new AiReviewFewShotRetriever(repository, mapper)
        .retrieve(1L, Set.of(), mapper.createObjectNode().put("text", "同一文本"),
            currentAnswer, schema);
  }

  private ObjectNode retrieve(
      ObjectNode schema,
      AiReviewFewShotRepository.TrainingCandidate... candidates) {
    return retrieve((JsonNode) schema,
        answer("name", "同一文本", "comment", "文本"), candidates);
  }

  private List<String> ids(JsonNode result, String field) {
    List<String> ids = new ArrayList<>();
    result.path("examples").forEach(example -> ids.add(example.path(field).asText()));
    return ids;
  }

  private ObjectNode schema(String... fieldNames) {
    ObjectNode schema = mapper.createObjectNode();
    var fields = schema.putArray("fields");
    for (String name : fieldNames) {
      fields.addObject().put("fieldName", name).put("label", name);
    }
    return schema;
  }

  private ObjectNode raw(String text) {
    return mapper.createObjectNode().put("text", text);
  }

  private ObjectNode answer(Object... pairs) {
    ObjectNode answer = mapper.createObjectNode();
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      answer.put((String) pairs[i], (String) pairs[i + 1]);
    }
    return answer;
  }

  private AiReviewFewShotRepository.TrainingCandidate candidate(
      long id,
      long humanReviewId,
      long itemId,
      JsonNode schema,
      ObjectNode rawPayload,
      ObjectNode originalAnswer,
      ObjectNode correctedAnswer,
      String fieldChangesJson,
      String humanDecision,
      String reason) {
    return candidateWithErrorTypes(id, humanReviewId, itemId, schema, rawPayload,
        originalAnswer, correctedAnswer, fieldChangesJson, "[]", humanDecision, reason);
  }

  private AiReviewFewShotRepository.TrainingCandidate candidateWithErrorTypes(
      long id,
      long humanReviewId,
      long itemId,
      JsonNode schema,
      ObjectNode rawPayload,
      ObjectNode originalAnswer,
      ObjectNode correctedAnswer,
      String fieldChangesJson,
      String errorTypesJson,
      String humanDecision,
      String reason) {
    ObjectNode input = mapper.createObjectNode();
    input.put("taskTitle", "任务");
    input.set("rawPayload", rawPayload);
    input.set("answerJson", originalAnswer);
    input.set("schemaSnapshot", schema);
    ObjectNode snapshot = mapper.createObjectNode();
    snapshot.set("input", input);
    snapshot.put("provenanceSource", "human_review");
    return new AiReviewFewShotRepository.TrainingCandidate(
        id,
        humanReviewId,
        1L,
        itemId,
        Timestamp.valueOf(LocalDateTime.of(2026, 11, 1, 0, 0)),
        humanDecision,
        reason,
        errorTypesJson,
        originalAnswer == null ? null : originalAnswer.toString(),
        correctedAnswer == null ? null : correctedAnswer.toString(),
        fieldChangesJson,
        snapshot.toString());
  }

  private AiReviewFewShotRepository emptyRepository() {
    AiReviewFewShotRepository repository = mock(AiReviewFewShotRepository.class);
    when(repository.listTrainingCandidates(any(Long.class).longValue(), any())).thenReturn(List.of());
    return repository;
  }

  private record Captured(String sql, Object[] args) {}

  private record Fixture(JdbcTemplate jdbc, AiReviewFewShotRepository repository) {

    static Fixture create() {
      JdbcTemplate jdbc = mock(JdbcTemplate.class);
      when(jdbc.query(any(String.class), anyRowMapper(), ArgumentMatchers.<Object[]>any()))
          .thenReturn(List.of());
      return new Fixture(jdbc, new AiReviewFewShotRepository(jdbc));
    }

    Captured captureQuery() {
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
      verify(jdbc).query(sql.capture(), anyRowMapper(), args.capture());
      return new Captured(sql.getValue(), args.getValue());
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> RowMapper<T> anyRowMapper() {
    return ArgumentMatchers.any(RowMapper.class);
  }
}
