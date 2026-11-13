package com.labelhub.backend.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 离线 A/B 评估执行器配置；默认小并发，避免与生产 agent 抢资源。 */
@Component
@ConfigurationProperties(prefix = "labelhub.ai-review-eval")
public class AiReviewEvalProperties {

  private boolean enabled = true;
  private int poolSize = 2;
  private int queueCapacity = 20;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public int getPoolSize() {
    return poolSize;
  }

  public void setPoolSize(int poolSize) {
    this.poolSize = poolSize;
  }

  public int getQueueCapacity() {
    return queueCapacity;
  }

  public void setQueueCapacity(int queueCapacity) {
    this.queueCapacity = queueCapacity;
  }
}
