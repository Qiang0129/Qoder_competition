package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** gold 标签管理：仅 Owner，仅改 gold 样本的 gold_labels_json，源监督快照不可变。 */
@Service
public class AiReviewGoldService {

  private final AiReviewGoldRepository goldRepository;
  private final AiReviewRepository aiReviewRepository;
  private final ObjectMapper objectMapper;

  public AiReviewGoldService(
      AiReviewGoldRepository goldRepository,
      AiReviewRepository aiReviewRepository,
      ObjectMapper objectMapper) {
    this.goldRepository = goldRepository;
    this.aiReviewRepository = aiReviewRepository;
    this.objectMapper = objectMapper;
  }

  @Transactional
  public AiReviewGoldLabelsResponse updateGoldLabels(
      Authentication authentication,
      long sampleId,
      AiReviewGoldLabelsRequest request) {
    requireOwner(authentication);
    AiReviewGoldRepository.GoldSampleRecord sample = goldRepository.lockSampleForUpdate(sampleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_GOLD_SAMPLE_NOT_FOUND",
            "feedback sample not found"));
    if (!"gold".equals(sample.datasetRole())) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_GOLD_REQUIRED",
          "feedback sample must be marked gold before setting gold labels");
    }

    Map<String, Double> scores = normalizeScores(
        request == null ? null : request.expectedScores(), sample);
    List<String> fieldPaths = normalizeFieldPaths(
        request == null ? null : request.expectedFieldPaths(), sample.inputSnapshotJson());

    ObjectNode labels = objectMapper.createObjectNode();
    if (scores == null || scores.isEmpty()) {
      labels.putNull("expectedScores");
    } else {
      labels.set("expectedScores", objectMapper.valueToTree(scores));
    }
    if (fieldPaths == null) {
      labels.putNull("expectedFieldPaths");
    } else {
      ArrayNode paths = labels.putArray("expectedFieldPaths");
      fieldPaths.forEach(paths::add);
    }
    String labelsHash = new AiReviewExecutionSnapshots(objectMapper).hash(labels);
    labels.put("labelsHash", labelsHash);

    int updated = goldRepository.updateGoldLabels(sampleId, writeJson(labels));
    if (updated == 0) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_GOLD_REQUIRED",
          "feedback sample is not gold or changed concurrently");
    }
    return new AiReviewGoldLabelsResponse(
        Long.toString(sampleId), scores, fieldPaths, labelsHash);
  }

  /** 只读返回已保存的 gold 标签；未保存时派生 expectedFieldPaths，绝不把显式保存的 null 还原为默认。 */
  @Transactional(readOnly = true)
  public AiReviewGoldLabelsResponse getGoldLabels(
      Authentication authentication,
      long sampleId) {
    requireOwner(authentication);
    AiReviewGoldRepository.GoldLabelReadRecord sample = goldRepository.readSample(sampleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_GOLD_SAMPLE_NOT_FOUND",
            "feedback sample not found"));
    if (!"gold".equals(sample.datasetRole())) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_GOLD_REQUIRED",
          "feedback sample must be marked gold before reading gold labels");
    }

    JsonNode labels = readJson(sample.goldLabelsJson());
    if (labels != null && labels.isObject() && labels.has("expectedScores")) {
      return new AiReviewGoldLabelsResponse(
          Long.toString(sampleId),
          readSavedScores(labels.get("expectedScores")),
          readSavedFieldPaths(labels.get("expectedFieldPaths")),
          readSavedHash(labels.get("labelsHash")));
    }

    return new AiReviewGoldLabelsResponse(
        Long.toString(sampleId),
        null,
        deriveFieldPaths(sample.fieldChangesJson(), sample.inputSnapshotJson()),
        null);
  }

  private Map<String, Double> readSavedScores(JsonNode node) {
    if (node == null || node.isNull() || !node.isObject()) {
      return null;
    }
    Map<String, Double> scores = new TreeMap<>();
    node.fields().forEachRemaining(entry -> {
      if (entry.getKey() != null && entry.getValue() != null && entry.getValue().isNumber()) {
        scores.put(entry.getKey(), entry.getValue().asDouble());
      }
    });
    return scores;
  }

  private List<String> readSavedFieldPaths(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isArray()) {
      return null;
    }
    List<String> paths = new ArrayList<>();
    for (JsonNode element : node) {
      if (element != null && element.isTextual()) {
        paths.add(element.asText());
      }
    }
    return paths;
  }

  private String readSavedHash(JsonNode node) {
    return node == null || !node.isTextual() ? null : node.asText();
  }

  private Map<String, Double> normalizeScores(
      Map<String, Double> raw, AiReviewGoldRepository.GoldSampleRecord sample) {
    if (raw == null || raw.isEmpty()) {
      return null;
    }
    if (sample.ruleId() == null || sample.ruleVersion() == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_GOLD_SCORES",
          "expectedScores require a source rule version");
    }
    AiReviewRepository.AiReviewRuleVersionRecord version = aiReviewRepository
        .findRuleVersion(sample.ruleId(), sample.ruleVersion())
        .orElseThrow(() -> new ApiException(
            HttpStatus.BAD_REQUEST,
            "INVALID_AI_REVIEW_GOLD_SCORES",
            "source rule version not found"));
    Set<String> dimensions = new HashSet<>();
    for (AiReviewDimension dimension : AiReviewRuleSnapshots.readDimensions(
        objectMapper, version.dimensionsJson())) {
      dimensions.add(dimension.key());
    }
    Map<String, Double> normalized = new TreeMap<>();
    for (Map.Entry<String, Double> entry : raw.entrySet()) {
      String key = entry.getKey();
      Double value = entry.getValue();
      if (key == null || !dimensions.contains(key)) {
        throw new ApiException(
            HttpStatus.BAD_REQUEST,
            "INVALID_AI_REVIEW_GOLD_SCORES",
            "expectedScores contains unknown dimension: " + key);
      }
      if (value == null || !Double.isFinite(value) || value < 0 || value > 100) {
        throw new ApiException(
            HttpStatus.BAD_REQUEST,
            "INVALID_AI_REVIEW_GOLD_SCORES",
            "expectedScores value must be finite between 0 and 100: " + key);
      }
      normalized.put(key, value);
    }
    return normalized;
  }

  private List<String> normalizeFieldPaths(List<String> raw, String inputSnapshotJson) {
    if (raw == null) {
      return null;
    }
    Set<String> fieldNames = schemaFieldNames(inputSnapshotJson);
    LinkedHashSet<String> canonical = new LinkedHashSet<>();
    for (String path : raw) {
      if (path == null) {
        throw invalidFieldPath("expectedFieldPaths must not contain null");
      }
      canonical.add(canonicalFieldPath(path, fieldNames));
    }
    List<String> sorted = new ArrayList<>(canonical);
    Collections.sort(sorted);
    return sorted;
  }

  /** 直接字段名按 RFC 6901 转义；JSON pointer 需恰好一个 token 且解码后与 Schema 字段名一致。 */
  private String canonicalFieldPath(String raw, Set<String> fieldNames) {
    String input = raw.trim();
    if (input.isBlank()) {
      throw invalidFieldPath("expectedFieldPaths must not contain a blank path");
    }
    String fieldName;
    if (input.startsWith("/")) {
      fieldName = decodeSinglePointerToken(input);
    } else {
      fieldName = input;
    }
    if (!fieldNames.contains(fieldName)) {
      throw invalidFieldPath("unknown schema field path: " + input);
    }
    return "/" + escapeFieldName(fieldName);
  }

  private String decodeSinglePointerToken(String pointer) {
    String rest = pointer.substring(1);
    String[] tokens = rest.split("/", -1);
    if (tokens.length != 1) {
      throw invalidFieldPath("field path pointer must reference exactly one field: " + pointer);
    }
    StringBuilder decoded = new StringBuilder();
    String token = tokens[0];
    int index = 0;
    while (index < token.length()) {
      char current = token.charAt(index);
      if (current != '~') {
        decoded.append(current);
        index++;
        continue;
      }
      if (index + 1 >= token.length()) {
        throw invalidFieldPath("invalid JSON pointer escape in field path: " + pointer);
      }
      char next = token.charAt(index + 1);
      if (next == '0') {
        decoded.append('~');
      } else if (next == '1') {
        decoded.append('/');
      } else {
        throw invalidFieldPath("invalid JSON pointer escape in field path: " + pointer);
      }
      index += 2;
    }
    return decoded.toString();
  }

  private String escapeFieldName(String fieldName) {
    return fieldName.replace("~", "~0").replace("/", "~1");
  }

  private ApiException invalidFieldPath(String message) {
    return new ApiException(
        HttpStatus.BAD_REQUEST,
        "INVALID_AI_REVIEW_GOLD_FIELD_PATH",
        message);
  }

  /** 未保存时从 changedFields 按冻结 Schema 派生；changedFields 缺失/未知返回 null，明确 [] 保留为空列表。 */
  private List<String> deriveFieldPaths(String fieldChangesJson, String inputSnapshotJson) {
    JsonNode changed = readJson(fieldChangesJson);
    if (changed == null || !changed.isArray()) {
      return null;
    }
    Set<String> fieldNames = schemaFieldNames(inputSnapshotJson);
    LinkedHashSet<String> canonical = new LinkedHashSet<>();
    for (JsonNode field : changed) {
      if (field == null || !field.isTextual()) {
        continue;
      }
      String fieldName = field.asText();
      if (fieldName.isBlank() || !fieldNames.contains(fieldName)) {
        continue;
      }
      canonical.add("/" + escapeFieldName(fieldName));
    }
    List<String> sorted = new ArrayList<>(canonical);
    Collections.sort(sorted);
    return sorted;
  }

  private Set<String> schemaFieldNames(String inputSnapshotJson) {
    Set<String> fieldNames = new HashSet<>();
    JsonNode snapshot = readJson(inputSnapshotJson);
    if (snapshot == null || !snapshot.isObject()) {
      return fieldNames;
    }
    JsonNode input = snapshot.has("input") ? snapshot.get("input") : snapshot;
    JsonNode fields = input.path("schemaSnapshot").path("fields");
    if (fields.isArray()) {
      for (JsonNode field : fields) {
        String fieldName = field.path("fieldName").asText("");
        if (!fieldName.isBlank()) {
          fieldNames.add(fieldName);
        }
      }
    }
    return fieldNames;
  }

  private JsonNode readJson(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      return null;
    }
  }

  private String writeJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (Exception exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "gold labels cannot be serialized");
    }
  }

  private AuthenticatedUser requireOwner(Authentication authentication) {
    if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains("owner")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "owner role is required");
    }
    return principal;
  }
}
