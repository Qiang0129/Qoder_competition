package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 第6项独立检索核心：同任务 training 反馈样本中按词法与字段重叠度挑选 few-shot 示例。
 *
 * <p>打分 = 0.7*文本Jaccard + 0.25*字段Jaccard + 0.05*纠偏决策加成；
 * Schema 以规范化哈希严格匹配；输出不含 Prompt、密钥、人员名或评测标签。
 */
@Service
public class AiReviewFewShotRetriever {

  static final String RETRIEVAL_VERSION = "lexical-few-shot-v1";
  private static final int MAX_EXAMPLES = 3;
  private static final int MAX_EXAMPLE_JSON_CHARS = 4_000;
  private static final int MAX_TOTAL_CONTEXT_CHARS = 12_000;
  private static final Set<String> CORRECTION_DECISIONS =
      Set.of("FALSE_REJECT", "FALSE_PASS", "FIELD_CORRECTION");

  private record Scored(AiReviewFewShotRepository.TrainingCandidate candidate, double score) {}

  private final AiReviewFewShotRepository repository;
  private final ObjectMapper mapper;
  private final AiReviewExecutionSnapshots snapshots;

  public AiReviewFewShotRetriever(
      AiReviewFewShotRepository repository, ObjectMapper mapper) {
    this.repository = repository;
    this.mapper = mapper;
    this.snapshots = new AiReviewExecutionSnapshots(mapper);
  }

  public ObjectNode retrieve(
      long taskId,
      Set<Long> excludedItemIds,
      JsonNode rawPayload,
      JsonNode answerJson,
      JsonNode schemaSnapshot) {
    ObjectNode result = mapper.createObjectNode();
    result.put("retrievalVersion", RETRIEVAL_VERSION);
    ArrayNode examples = mapper.createArrayNode();
    result.set("examples", examples);

    JsonNode schema = schemaSnapshot == null ? null : schemaSnapshot.isObject() ? schemaSnapshot : null;
    if (schema != null && !schema.path("fields").isArray()) {
      schema = null;
    }
    if (schema != null) {
      String schemaHash = snapshots.hash(schema);
      Set<String> schemaFields = schemaFieldNames(schema);
      Set<String> currentTextTokens = textTokens(rawPayload, answerJson);
      Set<String> currentFields = currentFieldSet(answerJson, schemaFields);

      List<Scored> scoredList = new ArrayList<>();
      for (AiReviewFewShotRepository.TrainingCandidate candidate
          : repository.listTrainingCandidates(taskId, excludedItemIds)) {
        JsonNode input = parseInputSnapshot(candidate.inputSnapshotJson());
        if (input == null) {
          continue;
        }
        JsonNode candidateSchema = input.path("schemaSnapshot");
        if (!candidateSchema.isObject() || !candidateSchema.path("fields").isArray()) {
          continue;
        }
        if (!schemaHash.equals(snapshots.hash(candidateSchema))) {
          continue;
        }
        Set<String> candidateTextTokens = textTokens(
            input.path("rawPayload"), parseOrNull(candidate.originalAnswerJson()));
        double textSim = jaccard(currentTextTokens, candidateTextTokens);
        double fieldSim = jaccard(currentFields, changedFieldSet(candidate.fieldChangesJson()));
        if (textSim == 0.0 && fieldSim == 0.0) {
          continue;
        }
        double score = 0.7 * textSim + 0.25 * fieldSim
            + (isCorrection(candidate) ? 0.05 : 0.0);
        scoredList.add(new Scored(candidate, score));
      }
      scoredList.sort(Comparator
          .comparingDouble(Scored::score).reversed()
          .thenComparingLong(scored -> scored.candidate().id()));

      Set<Long> seenItemIds = new HashSet<>();
      for (Scored scored : scoredList) {
        if (examples.size() >= MAX_EXAMPLES) {
          break;
        }
        if (seenItemIds.contains(scored.candidate().itemId())) {
          continue;
        }
        ObjectNode example = example(scored.candidate(), scored.score());
        if (example.toString().length() > MAX_EXAMPLE_JSON_CHARS) {
          continue;
        }
        examples.add(example);
        if (result.toString().length() > MAX_TOTAL_CONTEXT_CHARS) {
          examples.remove(examples.size() - 1);
          continue;
        }
        seenItemIds.add(scored.candidate().itemId());
      }
    }
    return result;
  }

  private ObjectNode example(
      AiReviewFewShotRepository.TrainingCandidate candidate, double score) {
    JsonNode input = parseInputSnapshot(candidate.inputSnapshotJson());
    ObjectNode example = mapper.createObjectNode();
    example.put("sampleId", Long.toString(candidate.id()));
    example.put("humanReviewId", Long.toString(candidate.humanReviewId()));
    example.put("itemId", Long.toString(candidate.itemId()));
    example.put("score", round(score));
    example.put("humanDecision", orEmpty(candidate.humanDecision()));
    example.set("errorTypes", stringArray(candidate.errorTypesJson()));
    example.set("originalAnswer", parseOrNull(candidate.originalAnswerJson()));
    JsonNode corrected = parseOrNull(candidate.correctedAnswerJson());
    example.set("correctedAnswer", corrected == null ? mapper.nullNode() : corrected);
    example.put("reason", orEmpty(candidate.reason()));
    example.set("fieldChanges", stringArray(candidate.fieldChangesJson()));
    ObjectNode referenceInput = mapper.createObjectNode();
    referenceInput.set("rawPayload",
        input == null ? mapper.nullNode() : input.path("rawPayload").deepCopy());
    example.set("referenceInput", referenceInput);
    return example;
  }

  private Set<String> schemaFieldNames(JsonNode schema) {
    Set<String> names = new LinkedHashSet<>();
    JsonNode fields = schema.path("fields");
    if (fields.isArray()) {
      for (JsonNode field : fields) {
        String name = field.path("fieldName").asText("");
        if (!name.isBlank()) {
          names.add(name);
        }
      }
    }
    return names;
  }

  private Set<String> currentFieldSet(JsonNode answerJson, Set<String> schemaFields) {
    Set<String> fields = new LinkedHashSet<>();
    if (answerJson != null && answerJson.isObject()) {
      answerJson.fieldNames().forEachRemaining(name -> {
        if (schemaFields.contains(name)) {
          fields.add(name);
        }
      });
    }
    return fields;
  }

  private Set<String> changedFieldSet(String fieldChangesJson) {
    Set<String> fields = new LinkedHashSet<>();
    for (JsonNode value : stringArray(fieldChangesJson)) {
      String name = value.asText("");
      if (!name.isBlank()) {
        fields.add(name);
      }
    }
    return fields;
  }

  private Set<String> textTokens(JsonNode... nodes) {
    Set<String> tokens = new HashSet<>();
    for (JsonNode node : nodes) {
      collectTextTokens(node, tokens);
    }
    return tokens;
  }

  private void collectTextTokens(JsonNode node, Set<String> tokens) {
    if (node == null || node.isNull()) {
      return;
    }
    if (node.isTextual()) {
      tokens.addAll(tokenize(node.asText()));
      return;
    }
    if (node.isContainerNode()) {
      node.forEach(child -> collectTextTokens(child, tokens));
    }
  }

  /** 英数词（小写化）与连续汉字的双字片段。 */
  private Set<String> tokenize(String text) {
    Set<String> tokens = new HashSet<>();
    if (text == null) {
      return tokens;
    }
    int length = text.length();
    int index = 0;
    while (index < length) {
      int codePoint = text.codePointAt(index);
      if (isCjk(codePoint)) {
        int start = index;
        while (index < length && isCjk(text.codePointAt(index))) {
          index += Character.charCount(text.codePointAt(index));
        }
        addCjkTokens(text.substring(start, index), tokens);
      } else if (isWordCharacter(codePoint)) {
        int start = index;
        while (index < length && isWordCharacter(text.codePointAt(index))) {
          index += Character.charCount(text.codePointAt(index));
        }
        tokens.add(text.substring(start, index).toLowerCase(Locale.ROOT));
      } else {
        index += Character.charCount(codePoint);
      }
    }
    return tokens;
  }

  /** 连续汉字按 Unicode code point 切双字片段，避免补充区代理对被截断。 */
  private void addCjkTokens(String segment, Set<String> tokens) {
    int[] codePoints = segment.codePoints().toArray();
    if (codePoints.length == 1) {
      tokens.add(segment);
      return;
    }
    for (int i = 0; i + 1 < codePoints.length; i++) {
      tokens.add(new StringBuilder()
          .appendCodePoint(codePoints[i])
          .appendCodePoint(codePoints[i + 1])
          .toString());
    }
  }

  private boolean isCjk(int codePoint) {
    return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
  }

  private boolean isWordCharacter(int codePoint) {
    return Character.isLetterOrDigit(codePoint) && !isCjk(codePoint);
  }

  private double jaccard(Set<String> left, Set<String> right) {
    if (left.isEmpty() || right.isEmpty()) {
      return 0.0;
    }
    Set<String> intersection = new HashSet<>(left);
    intersection.retainAll(right);
    if (intersection.isEmpty()) {
      return 0.0;
    }
    Set<String> union = new HashSet<>(left);
    union.addAll(right);
    return (double) intersection.size() / union.size();
  }

  private boolean isCorrection(AiReviewFewShotRepository.TrainingCandidate candidate) {
    for (JsonNode value : stringArray(candidate.errorTypesJson())) {
      String decision = value.asText("");
      if (!decision.isBlank()
          && CORRECTION_DECISIONS.contains(decision.trim().toUpperCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private JsonNode parseInputSnapshot(String json) {
    JsonNode parsed = parseOrNull(json);
    if (parsed == null) {
      return null;
    }
    JsonNode input = parsed.path("input");
    return input.isObject() ? input : null;
  }

  private JsonNode parseOrNull(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      JsonNode parsed = mapper.readTree(json);
      return parsed.isNull() ? null : parsed;
    } catch (JsonProcessingException exception) {
      return null;
    } catch (RuntimeException exception) {
      return null;
    }
  }

  private ArrayNode stringArray(String json) {
    ArrayNode array = mapper.createArrayNode();
    JsonNode parsed = parseOrNull(json);
    if (parsed != null && parsed.isArray()) {
      parsed.forEach(value -> {
        if (value.isTextual()) {
          array.add(value.asText());
        }
      });
    }
    return array;
  }

  private String orEmpty(String value) {
    return value == null ? "" : value;
  }

  private double round(double value) {
    return Math.round(value * 10_000.0) / 10_000.0;
  }
}
