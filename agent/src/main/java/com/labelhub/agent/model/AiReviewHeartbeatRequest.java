package com.labelhub.agent.model;

/** 心跳续租请求，runToken 用于拒绝已被回收任务的续租。 */
public record AiReviewHeartbeatRequest(String runToken) {}