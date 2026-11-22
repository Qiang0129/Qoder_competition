import type { ReactNode } from 'react';
import { Collapse, Empty, Tag } from 'antd';

import { RichTextMarkdown } from '../../modules/schema';

/**
 * Reviewer 原题材料卡片(纯只读)。
 *
 * 供 AI 预审审核台(ReviewerAiWorkbench)与争议详情(ReviewerDisputes)共用,
 * 把接口返回的 rawPayload 从"原始字段列表"整理成人工审核员可直接阅读的题目材料:
 *   - 标题区:题号 + 分类/难度/标签胶囊(沿用标注页 answer-cap-* 样式);
 *   - 正文:题目要求 / 模型回答 / 参考答案 / 评价维度,全部中文语义标题;
 *   - lang / source / media_type / media_url 等技术元数据永不作为字段行展示,
 *     媒体按 image/video 正常渲染并校验 URL 协议;
 *   - 非标准但有内容的业务字段收纳进默认收起的「补充材料」,避免丢失自定义题目内容。
 *
 * 视觉复用标注页 AnswerPage 的 answer-raw-* / answer-cap-* / answer-media /
 * answer-json 样式(含全局深浅色适配);Markdown 走现有 RichTextMarkdown 安全渲染。
 * 组件本身不做任何请求或写入,不修改标注员页面。
 */

/**
 * 原题展示中已单独排版或明确隐藏的键(存储归一后形式,与 normalizeKey 一致:
 * 小写 + 去掉非字母数字),不进入「补充材料」。
 */
const HANDLED_KEYS = new Set([
  'id',
  'itemid',
  'qid',
  'category',
  'difficulty',
  'tags',
  'prompt',
  'question',
  'modelanswer',
  'reference',
  'expecteddimensions',
  'contentmarkdown',
  'mediatype',
  'mediaurl',
  // 技术元数据:审核员不需要,且不作为普通字段展示
  'lang',
  'source',
]);

/** 代码类分类关键词:命中时模型回答用代码块保留缩进 */
const CODE_CATEGORY_PATTERN = /代码|编程|code|programming/i;

export function ReviewQuestionCard({
  rawPayload,
  itemId,
  className,
}: {
  /** 接口返回的原始题目数据 */
  rawPayload: Record<string, unknown>;
  /** rawPayload 缺少题号时的回退(通常传 annotation.itemId) */
  itemId?: string | number;
  /** 附加到根节点的类名(如沿用 ai-wb-answer-card 卡片容器样式) */
  className?: string;
}) {
  const payload = rawPayload ?? {};
  const questionId = firstText(payload.id, payload.item_id, payload.qid) ?? (itemId != null ? String(itemId) : '');
  const category = firstText(payload.category);
  const difficulty = firstText(payload.difficulty);
  const tags = normalizeTags(payload.tags);
  // 题目要求:prompt 优先,空白时回退 question
  const promptText = firstText(payload.prompt, payload.question);
  const contentMarkdown = firstText(payload.content_markdown);
  const modelAnswer = payload.model_answer;
  // 参考答案可能是字符串或结构化对象,取第一个有内容的值
  const referenceValue = firstContent(payload.reference);
  const referenceText =
    referenceValue == null ? '' : typeof referenceValue === 'string' ? referenceValue : readableText(referenceValue);
  const dimensions = normalizeTags(payload.expected_dimensions);
  const isCode = isCodeCategory(payload.category);
  // 模型回答含围栏代码块(```)时交给安全 Markdown 渲染器生成真正的代码块;
  // 其余代码类回答或非字符串(结构化对象)用等宽文本块保留缩进。
  const answerAsMarkdown =
    typeof modelAnswer === 'string' && (!isCode || modelAnswer.includes('```'));

  const mediaType = typeof payload.media_type === 'string' ? payload.media_type.trim().toLowerCase() : '';
  const mediaUrl = typeof payload.media_url === 'string' ? payload.media_url.trim() : '';
  const showMedia = (mediaType === 'image' || mediaType === 'video') && isSafeMediaUrl(mediaUrl);

  // 补充材料:非标准键中确实有内容的字段(空串/空数组/空对象不占位)
  const extraEntries = Object.entries(payload).filter(
    ([key, value]) => !HANDLED_KEYS.has(normalizeKey(key)) && hasContent(value),
  );

  const hasAnything =
    showMedia ||
    !!contentMarkdown ||
    !!promptText ||
    hasContent(modelAnswer) ||
    referenceValue != null ||
    dimensions.length > 0 ||
    extraEntries.length > 0;

  return (
    <section className={`rv-q-card${className ? ` ${className}` : ''}`}>
      {/* 标题区:题号 + 分类/难度/标签胶囊,沿用标注页样式 */}
      <div className="answer-raw-title">
        <span className="answer-raw-title-id">{questionId || '题目数据'}</span>
        <div className="answer-raw-title-caps">
          {category && <Tag className="answer-cap answer-cap-category">{category}</Tag>}
          {difficulty && (
            <Tag className={`answer-cap ${difficultyClass(difficulty)}`}>{difficulty}</Tag>
          )}
          {tags.map((tag) => (
            <Tag key={tag} className="answer-cap answer-cap-tag">
              {tag}
            </Tag>
          ))}
        </div>
      </div>

      {hasAnything ? (
        <div className="rv-q-stack">
          {/* 媒体:图片/视频正常渲染,URL 已校验协议,不显示 media_url 字段 */}
          {showMedia && mediaType === 'image' && <img src={mediaUrl} alt="原题图片" className="answer-media" />}
          {showMedia && mediaType === 'video' && (
            <video controls preload="metadata" className="answer-media-video" src={mediaUrl}>
              您的浏览器不支持 video 标签。
            </video>
          )}

          {/* Markdown 题目材料:走安全渲染器 */}
          {contentMarkdown && <RichTextMarkdown source={contentMarkdown} emptyText="暂无题目材料" />}

          {/* 题目要求:走安全 Markdown 渲染,支持粗体/列表等排版且不执行原始 HTML */}
          {promptText && (
            <div className="answer-raw-field">
              <div className="answer-raw-key">题目要求</div>
              <RichTextMarkdown source={promptText} emptyText="暂无题目要求" />
            </div>
          )}

          {/* 模型回答:围栏 Markdown 或普通文字走安全渲染,代码类/结构化对象用等宽代码块保留缩进 */}
          {hasContent(modelAnswer) && (
            <div className="answer-raw-field">
              <div className="answer-raw-key">模型回答</div>
              <div className="rv-q-answer">
                {answerAsMarkdown ? (
                  <RichTextMarkdown source={modelAnswer as string} emptyText="暂无模型回答" />
                ) : (
                  <pre className="rv-q-code">
                    <code>{readableText(modelAnswer)}</code>
                  </pre>
                )}
              </div>
            </div>
          )}

          {/* 参考答案 */}
          {referenceText && (
            <div className="answer-raw-field">
              <div className="answer-raw-key">参考答案</div>
              <div className="answer-raw-value">{referenceText}</div>
            </div>
          )}

          {/* 评价维度 */}
          {dimensions.length > 0 && (
            <div className="answer-raw-field">
              <div className="answer-raw-key">评价维度</div>
              <div className="answer-raw-value rv-q-dims">
                {dimensions.map((dimension) => (
                  <Tag key={dimension} className="answer-raw-tag">
                    {dimension}
                  </Tag>
                ))}
              </div>
            </div>
          )}

          {/* 补充材料:非标准字段默认收起(内容仍渲染在 DOM,避免自定义题目内容丢失) */}
          {extraEntries.length > 0 && (
            <Collapse
              size="small"
              className="rv-q-extra"
              items={[
                {
                  key: 'extras',
                  forceRender: true,
                  label: `补充材料 · ${extraEntries.length} 项`,
                  children: (
                    <div className="rv-q-extra-fields">
                      {extraEntries.map(([key, value]) => (
                        <div key={key} className="answer-raw-field">
                          <div className="answer-raw-key">{key}</div>
                          <div className="answer-raw-value">{renderExtraValue(value)}</div>
                        </div>
                      ))}
                    </div>
                  ),
                },
              ]}
            />
          )}
        </div>
      ) : (
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="该题暂无展示数据" />
      )}
    </section>
  );
}

/* ============ 内部工具 ============ */

/** 键归一:小写并去掉非字母数字,兼容 item_id/itemid 等写法 */
function normalizeKey(key: string): string {
  return key.trim().toLowerCase().replace(/[^a-z0-9]/g, '');
}

/** 依次取第一个非空文本(null / 空白字符串视为缺失) */
function firstText(...values: unknown[]): string {
  for (const value of values) {
    if (typeof value === 'string' && value.trim()) return value.trim();
  }
  return '';
}

/**
 * 是否有内容:null / undefined / 空白字符串 / 空数组 / 全空对象视为空;
 * 0 和 false 是有效业务值,不算空。
 */
function hasContent(value: unknown): boolean {
  if (value == null) return false;
  if (typeof value === 'string') return value.trim().length > 0;
  if (Array.isArray(value)) return value.some((item) => hasContent(item));
  if (typeof value === 'object') return Object.values(value).some((item) => hasContent(item));
  return true;
}

/** 依次取第一个有内容的值(字符串需非空白,0/false 有效) */
function firstContent(...values: unknown[]): unknown {
  for (const value of values) {
    if (hasContent(value)) return value;
  }
  return null;
}

/** 标签规整:过滤空值并去重,保持出现顺序 */
function normalizeTags(value: unknown): string[] {
  const list = Array.isArray(value) ? value : value == null ? [] : [value];
  const seen = new Set<string>();
  const result: string[] = [];
  for (const item of list) {
    if (item == null) continue;
    const text = String(item).trim();
    if (!text || seen.has(text)) continue;
    seen.add(text);
    result.push(text);
  }
  return result;
}

/** 难度 -> 颜色类名(与标注页 AnswerPage 保持一致) */
function difficultyClass(difficulty: string): string {
  const d = difficulty.trim().toLowerCase();
  if (['简单', 'easy', 'low', '低', '初级'].includes(d)) return 'answer-cap-easy';
  if (['困难', '难', 'hard', 'high', '高', '高级'].includes(d)) return 'answer-cap-hard';
  return 'answer-cap-medium';
}

/** 分类是否为代码类:决定模型回答是否按代码块展示 */
function isCodeCategory(category: unknown): boolean {
  return typeof category === 'string' && CODE_CATEGORY_PATTERN.test(category);
}

/**
 * 媒体 URL 校验:仅允许 http(s) 绝对地址与本地相对路径(/ 或 ./ 开头),
 * 拒绝 javascript: / data: 及协议相对地址(//)等危险写法。
 * 不依赖 window,保证 SSR 静态渲染下行为一致。
 */
function isSafeMediaUrl(url: string): boolean {
  if (!url) return false;
  // 反斜杠写法(如 /\host 或 \\host)可能被浏览器当作协议相对地址,直接拒绝
  if (url.includes('\\')) return false;
  if (url.startsWith('/') && !url.startsWith('//')) return true;
  if (url.startsWith('./')) return true;
  if (!/^https?:\/\//i.test(url)) return false;
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:';
  } catch {
    return false;
  }
}

/** 任意值转可读文本:字符串原样,其余 JSON 序列化,避免 [object Object] */
function readableText(value: unknown): string {
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

/** 补充材料字段值渲染:原始值走文本,基本类型数组走标签组,复杂结构走 JSON 块 */
function renderExtraValue(value: unknown): ReactNode {
  if (typeof value === 'string') return value;
  if (value == null || typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  if (
    Array.isArray(value) &&
    value.every((item) => item != null && ['string', 'number', 'boolean'].includes(typeof item))
  ) {
    return (
      <span className="rv-q-extra-tags">
        {value.map((item, index) => (
          <Tag key={`${String(item)}-${index}`} className="answer-raw-tag">
            {String(item)}
          </Tag>
        ))}
      </span>
    );
  }
  return <pre className="answer-json">{readableText(value)}</pre>;
}
