package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;

@RestController
@RequestMapping("/api/ai-review/rules/{ruleId}/optimization")
public class AiReviewOptimizationController {

  private static final Logger log = LoggerFactory.getLogger(AiReviewOptimizationController.class);
  private final Map<Long, Job> jobs = new ConcurrentHashMap<>();
  private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

  private final AiReviewService rules;
  private final AiReviewRepository repository;
  private final AiReviewFeedbackService feedback;
  private final AiReviewPreviewClient agent;
  private final ObjectMapper mapper;

  public AiReviewOptimizationController(AiReviewService rules, AiReviewRepository repository,
      AiReviewFeedbackService feedback, AiReviewPreviewClient agent, ObjectMapper mapper) {
    this.rules = rules;
    this.repository = repository;
    this.feedback = feedback;
    this.agent = agent;
    this.mapper = mapper;
    executor.setCorePoolSize(2);
    executor.setMaxPoolSize(2);
    executor.setQueueCapacity(4);
    executor.setThreadNamePrefix("ai-review-optimization-");
    executor.initialize();
  }

  @PreDestroy
  void shutdown() {
    executor.shutdown();
  }

  @GetMapping
  public State current(Authentication auth, @PathVariable long ruleId) {
    Job job = jobs.get(ruleId);
    AiReviewRuleResponse rule = rules.getRule(auth, ruleId);
    if (job != null) {
      return job.state();
    }
    Result result = repository.findOptimization(ruleId, rule.version())
        .map(record -> toResult(ruleId, rule, record))
        .orElse(null);
    return new State(result == null ? "idle" : "ready", result, null, List.of(), null);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.ACCEPTED)
  public State optimize(Authentication auth, @PathVariable long ruleId, @RequestBody Request request) {
    // getRule 先校验 Owner 权限，再读取规则和人工样本。
    AiReviewRuleResponse current = rules.getRule(auth, ruleId);
    if (request.expectedVersion() == null || request.expectedVersion() != current.version()) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_OPTIMIZATION_VERSION_CONFLICT",
          "规则版本已变化，请刷新后重新优化");
    }
    long taskId = positiveId(request.taskId());
    int baselineVersion = current.publishedVersion() == null ? current.version() : current.publishedVersion();
    AiReviewRepository.AiReviewRuleVersionRecord version = repository.findRuleVersion(ruleId, baselineVersion)
        .orElseThrow(() -> invalid("找不到基线规则版本"));
    if (version.scopeTaskId() != null && version.scopeTaskId() != taskId) {
      throw invalid("反馈的任务须与规则适用任务一致");
    }
    if (request.sampleIds() == null || request.sampleIds().size() < 2 || request.sampleIds().size() > 8) {
      throw invalid("请选择 2 至 8 条不同原题的训练反馈");
    }

    Map<Long, Long> sampleIdsByItem = new LinkedHashMap<>();
    ArrayNode samples = mapper.createArrayNode();
    for (String rawId : request.sampleIds()) {
      long sampleId = positiveId(rawId);
      AiReviewFeedbackSampleDetailResponse sample = feedback.getSample(auth, sampleId);
      long itemId = positiveId(sample.itemId());
      if (!"training".equals(sample.datasetRole()) || taskId != positiveId(sample.taskId())
          || sampleIdsByItem.putIfAbsent(itemId, sampleId) != null) {
        throw invalid("反馈必须属于同一任务、用途为训练，且每道原题只能选一条");
      }
      if (repository.hasGoldForItem(itemId)) {
        throw invalid("所选反馈对应的原题已有金标，请更换错例");
      }
      JsonNode input = sample.inputSnapshot() == null ? null : sample.inputSnapshot().path("input");
      if (input == null || !input.isObject() || !input.hasNonNull("answerJson")
          || !input.hasNonNull("schemaSnapshot") || sample.aiResultSnapshot() == null
          || !sample.aiResultSnapshot().isObject()) {
        throw invalid("所选反馈缺少可回放输入或 AI 预审结果，样本 #" + sampleId);
      }
      ObjectNode node = samples.addObject();
      node.put("sampleId", sample.sampleId());
      node.put("expectedDecision", "approve".equals(sample.humanDecision()) ? "PASS" : "REJECT");
      node.put("reason", sample.reason());
      node.set("input", input);
      node.set("fieldChanges", sample.fieldChanges());
      node.set("correctedAnswer", sample.correctedAnswer());
      node.set("aiResult", sample.aiResultSnapshot());
    }

    AiReviewRepository.AiReviewRuleRecord baseline =
        AiReviewRuleSnapshots.toRuleRecord(version, current.scopeTaskTitle());
    ObjectNode payload = mapper.createObjectNode();
    payload.set("ruleSnapshot", readJson(AiReviewRuleSnapshots.write(mapper, baseline)));
    payload.set("samples", samples);
    String proposalId = UUID.randomUUID().toString();
    State queued = new State("running", null, null,
        List.of(mapper.createObjectNode().put("stage", "queued")), null);
    Job submitted = new Job(proposalId, queued, null);
    jobs.compute(ruleId, (id, existing) -> {
      if (existing != null && !"failed".equals(existing.state().status())) {
        throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_OPTIMIZATION_PENDING",
            "这条规则已有优化任务或待选方案，请先完成处理");
      }
      return submitted;
    });
    try {
      executor.execute(() -> {
        try {
          JsonNode result = agent.optimize(payload, step -> appendStep(ruleId, step));
          List<Choice> choices = new ArrayList<>();
          for (JsonNode choice : result.path("choices")) {
            choices.add(parseChoice(baseline.promptTemplate(), choice));
          }
          if (choices.isEmpty() || choices.size() > 2
              || choices.stream().map(Choice::id).distinct().count() != choices.size()) {
            throw invalidOutput();
          }
          Proposal proposal = new Proposal(proposalId, baselineVersion, baseline.promptTemplate(),
              result.path("recommendedId").asInt(), List.copyOf(choices));
          Selection selection = new Selection(request.expectedVersion(), taskId, baseline, Map.copyOf(sampleIdsByItem));
          jobs.computeIfPresent(ruleId, (id, job) -> new Job(job.id(),
              new State("awaiting_decision", null, null, job.state().steps(), proposal), selection));
        } catch (ApiException exception) {
          markFailed(ruleId, exception.getMessage());
        } catch (RuntimeException exception) {
          log.error("optimization failed for ruleId={}, error={}", ruleId, exception.getClass().getSimpleName());
          markFailed(ruleId, "规则优化失败，请重试");
        }
      });
    } catch (TaskRejectedException exception) {
      jobs.remove(ruleId, submitted);
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_REVIEW_OPTIMIZATION_BUSY",
          "优化队列已满，请稍后再试");
    }
    return queued;
  }

  @PostMapping("/decision")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void decide(Authentication auth, @PathVariable long ruleId, @RequestBody Decision request) {
    rules.getRule(auth, ruleId);
    jobs.compute(ruleId, (id, job) -> {
      if (job == null || job.selection() == null || !job.id().equals(request.proposalId())) {
        throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_OPTIMIZATION_PROPOSAL_EXPIRED",
            "该方案已处理或已失效，请刷新优化页面");
      }
      if (request.choiceId() == null) {
        throw invalid("请选择一份方案或明确保留现有规则");
      }
      if (request.choiceId() == 0) {
        return null;
      }
      Choice choice = job.state().proposal().choices().stream()
          .filter(option -> option.id() == request.choiceId())
          .findFirst().orElseThrow(() -> invalid("选定的方案不存在"));
      Selection selection = job.selection();
      rules.saveOptimizedPrompt(auth, ruleId, selection.expectedVersion(), selection.baseline(),
          choice.promptTemplate(), selection.taskId(), choice.reason(), choice.screening().toString(),
          selection.sampleIdsByItem());
      return null;
    });
  }

  private void appendStep(long ruleId, JsonNode step) {
    jobs.computeIfPresent(ruleId, (id, job) -> {
      List<JsonNode> steps = new ArrayList<>(job.state().steps());
      steps.add(step);
      return new Job(job.id(), new State("running", null, null, List.copyOf(steps), null), null);
    });
  }

  private void markFailed(long ruleId, String message) {
    jobs.computeIfPresent(ruleId, (id, job) ->
        new Job(job.id(), new State("failed", null, message, job.state().steps(), null), null));
  }

  private Choice parseChoice(String baselinePrompt, JsonNode node) {
    int id = node.path("id").asInt();
    String prompt = node.path("promptTemplate").asText();
    String reason = node.path("reason").asText();
    JsonNode screening = node.path("screening");
    if (id < 1 || id > 2 || prompt.isBlank() || prompt.equals(baselinePrompt) || prompt.length() > 12_000
        || reason.isBlank() || reason.length() > 2_000 || !screening.isObject()) {
      throw invalidOutput();
    }
    return new Choice(id, prompt, reason, screening);
  }

  private static ApiException invalidOutput() {
    return new ApiException(HttpStatus.BAD_GATEWAY, "AI_REVIEW_OPTIMIZATION_INVALID_OUTPUT",
        "模型未返回有效的规则方案");
  }

  private Result toResult(long ruleId, AiReviewRuleResponse candidate,
      AiReviewRepository.OptimizationRecord record) {
    return new Result(Long.toString(record.taskId()), record.baselineVersion(), record.baselinePrompt(),
        candidate, record.explanation(), readJson(record.screeningJson()), record.evaluationRunId(),
        repository.listOptimizationItemIds(ruleId, candidate.version()).stream().map(String::valueOf).toList());
  }

  private JsonNode readJson(String value) {
    try {
      return mapper.readTree(value);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("optimization JSON cannot be read", exception);
    }
  }

  private static long positiveId(String id) {
    try {
      long parsed = Long.parseLong(id);
      if (parsed > 0) {
        return parsed;
      }
    } catch (NumberFormatException exception) {
      throw invalid("任务或样本编号无效");
    }
    throw invalid("任务或样本编号无效");
  }

  private static ApiException invalid(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "AI_REVIEW_OPTIMIZATION_INVALID_INPUT", message);
  }

  public record State(String status, Result result, String error, List<JsonNode> steps, Proposal proposal) {}

  public record Decision(String proposalId, Integer choiceId) {}

  public record Proposal(String id, int baselineVersion, String baselinePrompt, int recommendedId, List<Choice> choices) {}

  public record Choice(int id, String promptTemplate, String reason, JsonNode screening) {}

  private record Job(String id, State state, Selection selection) {}

  private record Selection(int expectedVersion, long taskId, AiReviewRepository.AiReviewRuleRecord baseline,
      Map<Long, Long> sampleIdsByItem) {}

  public record Request(Integer expectedVersion, String taskId, List<String> sampleIds) {}

  public record Result(String taskId, int baselineVersion, String baselinePrompt,
      AiReviewRuleResponse candidate, String reason, JsonNode screening,
      String evaluationRunId, List<String> excludedItemIds) {}
}
