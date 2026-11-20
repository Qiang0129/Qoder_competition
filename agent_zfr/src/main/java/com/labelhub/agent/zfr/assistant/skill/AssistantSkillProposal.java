package com.labelhub.agent.zfr.assistant.skill;

/**
 * 模型提交的一条规范草稿。
 *
 * 与字段建议一致：agent 只产出结构化内容并推送到界面，
 * 真正写盘必须由标注员在卡片上确认后经 backend 调用，模型无法自行保存。
 *
 * @param proposalId 本次草稿的唯一标识，界面据此回传决策
 * @param callId     触发的工具调用 ID，便于和工具记录对齐
 * @param name       规范名（已规范化为小写短横线格式）
 * @param description 一句话说明，展示在目录与卡片顶部
 * @param whenToUse  可选的使用时机
 * @param content    规范正文（Markdown，不含 YAML 头）
 * @param existing   同名个人规范是否已存在：界面据此提示「将更新」
 */
public record AssistantSkillProposal(
    String proposalId,
    String callId,
    String name,
    String description,
    String whenToUse,
    String content,
    boolean existing,
    String baseVersion,
    String beforeDescription,
    String beforeWhenToUse,
    String beforeContent
) {}