package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

/**
 * 服务端可核实评测环境：只采集不涉密、后端能重建的模型安全参数与流水线策略版本。
 *
 * <p>主备模型配置统一由 {@link AiReviewModelRoutingService#environment()} 在事务内解析，
 * 本类只负责组装环境快照；禁止读取或返回 apiKey，timeout 不在后端可核实范围，不进入环境快照。
 */
@Service
public class AiReviewEvaluationEnvironment {

  private final AiReviewModelRoutingService routingService;
  private final ObjectMapper objectMapper;

  public AiReviewEvaluationEnvironment(
      AiReviewModelRoutingService routingService,
      ObjectMapper objectMapper) {
    this.routingService = routingService;
    this.objectMapper = objectMapper;
  }

  public ObjectNode capture() {
    ObjectNode routing = routingService.environment();
    ObjectNode root = objectMapper.createObjectNode();
    root.set("primary", routing.path("primary").deepCopy());
    root.set("routing", routing);
    root.put("scoringPolicyVersion", "weighted-score-v1");
    root.put("verificationPolicyVersion", "evidence-verification-v1");
    root.put("retrievalVersion", "lexical-few-shot-v1");
    return root;
  }

  /** 环境快照哈希；与 {@link AiReviewExecutionSnapshots#hash} 同口径。 */
  public String hash() {
    return new AiReviewExecutionSnapshots(objectMapper).hash(capture());
  }
}
