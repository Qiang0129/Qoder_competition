package com.labelhub.backend.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** AI 预审任务租约与回收配置。 */
@Component
@ConfigurationProperties(prefix = "labelhub.ai-review")
public class AiReviewProperties {

  /** 紧急开关：关闭后不再回收过期任务，用于回收逻辑异常时止血。 */
  private boolean reaperEnabled = true;
  /** 租约时长，需大于心跳间隔的若干倍以容忍丢包；默认 90s 对应 30s 心跳。 */
  private int leaseSeconds = 90;
  /** 同一任务最多被回收几次，超过则落 fail 转人工，避免无限重跑必然崩溃的任务。 */
  private int maxReclaim = 3;
  /** 单轮回收扫描的任务数上限。 */
  private int reaperBatchSize = 50;

  public boolean isReaperEnabled() {
    return reaperEnabled;
  }

  public void setReaperEnabled(boolean reaperEnabled) {
    this.reaperEnabled = reaperEnabled;
  }

  public int getLeaseSeconds() {
    return leaseSeconds;
  }

  public void setLeaseSeconds(int leaseSeconds) {
    this.leaseSeconds = leaseSeconds;
  }

  public int getMaxReclaim() {
    return maxReclaim;
  }

  public void setMaxReclaim(int maxReclaim) {
    this.maxReclaim = maxReclaim;
  }

  public int getReaperBatchSize() {
    return reaperBatchSize;
  }

  public void setReaperBatchSize(int reaperBatchSize) {
    this.reaperBatchSize = reaperBatchSize;
  }
}