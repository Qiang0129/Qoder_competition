import { useCallback, useEffect, useRef, useState } from 'react';
import { App as AntdApp, Alert, Button, Card, Input, Space, Tag, Typography } from 'antd';
import { aiReviewApi } from '../../../api/aiReview';
import { getApiErrorMessage } from '../../../api/client';
import type { AiReviewGoldLabels } from '../../../types/aiReview';

const { Text, Paragraph } = Typography;

interface ParsedScoresResult {
  ok: true;
  value: Record<string, number> | null;
}

interface ParsedPathsResult {
  ok: true;
  value: string[] | null;
}

/**
 * 金标标签编辑小组件。
 *
 * 只负责读写 `/ai-review/feedback-samples/{id}/gold-labels`，不触碰原监督答案。
 * 已挂载到反馈样本详情（AiReviewFeedbackPanel）供主审维护金标答案。
 */
export function AiReviewGoldLabelsEditor({
  sampleId,
  onSaved,
}: {
  sampleId: string;
  onSaved?: () => void;
}) {
  const { message } = AntdApp.useApp();
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [labels, setLabels] = useState<AiReviewGoldLabels | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [scoresText, setScoresText] = useState('');
  const [pathsText, setPathsText] = useState('');
  const requestSeq = useRef(0);

  const applyLabels = useCallback((next: AiReviewGoldLabels | null) => {
    setLabels(next);
    setScoresText(next?.expectedScores ? JSON.stringify(next.expectedScores, null, 2) : '');
    setPathsText(
      next?.expectedFieldPaths == null
        ? ''
        : next.expectedFieldPaths.length === 0
          ? '[]'
          : next.expectedFieldPaths.join('\n'),
    );
  }, []);

  const load = useCallback(
    (id: string) => {
      const seq = ++requestSeq.current;
      setLoading(true);
      setLoadError(null);
      aiReviewApi
        .getGoldLabels(id)
        .then((next) => {
          if (requestSeq.current !== seq) return;
          applyLabels(next);
        })
        .catch((error) => {
          if (requestSeq.current !== seq) return;
          applyLabels(null);
          setLoadError(getApiErrorMessage(error, '金标标签加载失败'));
        })
        .finally(() => {
          if (requestSeq.current === seq) setLoading(false);
        });
    },
    [applyLabels],
  );

  useEffect(() => {
    if (!sampleId) {
      requestSeq.current += 1;
      applyLabels(null);
      setLoadError(null);
      setLoading(false);
      return;
    }
    applyLabels(null);
    setLoadError(null);
    load(sampleId);
    return () => {
      requestSeq.current += 1;
    };
  }, [applyLabels, load, sampleId]);

  function parseScores(text: string): ParsedScoresResult | { ok: false; error: string } {
    const trimmed = text.trim();
    if (!trimmed) {
      return { ok: true, value: null };
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(trimmed);
    } catch {
      return { ok: false, error: '期望分数不是合法 JSON，请输入对象，例如 {"accuracy": 90}' };
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { ok: false, error: '期望分数必须是 JSON 对象（键为维度名，值为 0..100 的有限数字）' };
    }
    const record: Record<string, number> = {};
    for (const [key, value] of Object.entries(parsed as Record<string, unknown>)) {
      if (typeof value !== 'number' || !Number.isFinite(value) || value < 0 || value > 100) {
        return { ok: false, error: `维度「${key}」的分数必须是 0..100 的有限数字` };
      }
      record[key] = value;
    }
    return { ok: true, value: record };
  }

  function parsePaths(text: string): ParsedPathsResult | { ok: false; error: string } {
    const trimmed = text.trim();
    if (!trimmed) {
      return { ok: true, value: null };
    }
    if (trimmed.startsWith('[')) {
      let parsed: unknown;
      try {
        parsed = JSON.parse(trimmed);
      } catch {
        return { ok: false, error: '字段路径不是合法 JSON 数组，例如 ["/title", "/desc"]' };
      }
      if (!Array.isArray(parsed) || parsed.some((item) => typeof item !== 'string')) {
        return { ok: false, error: '字段路径 JSON 必须是字符串数组' };
      }
      return { ok: true, value: parsed as string[] };
    }
    const paths = trimmed
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.length > 0);
    return { ok: true, value: paths };
  }

  async function handleSave() {
    const scores = parseScores(scoresText);
    if (!scores.ok) {
      message.error(scores.error);
      return;
    }
    const paths = parsePaths(pathsText);
    if (!paths.ok) {
      message.error(paths.error);
      return;
    }
    setSaving(true);
    try {
      const saved = await aiReviewApi.saveGoldLabels(sampleId, {
        expectedScores: scores.value,
        expectedFieldPaths: paths.value,
      });
      applyLabels(saved);
      message.success('金标标签已保存');
      onSaved?.();
    } catch (error) {
      message.error(getApiErrorMessage(error, '金标标签保存失败'));
    } finally {
      setSaving(false);
    }
  }

  const editingDisabled = loading || !!loadError || saving;

  return (
    <Card
      size="small"
      title={
        <Space wrap>
          <span>金标标签编辑</span>
          {labels?.labelsHash ? (
            <Tag color="blue">labelsHash {labels.labelsHash.slice(0, 12)}…</Tag>
          ) : null}
        </Space>
      }
      loading={loading}
    >
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        {loadError && sampleId ? (
          <Alert
            type="error"
            showIcon
            message={loadError}
            action={
              <Button size="small" onClick={() => void load(sampleId)}>
                重试读取
              </Button>
            }
          />
        ) : null}

        <Paragraph type="secondary" style={{ marginBottom: 0 }}>
          金标答案仅用于 gold 评测，保存不会改动样本的原监督答案。留空表示「未标注」，提交 null。
        </Paragraph>

        <div>
          <Text strong>期望分数 expectedScores</Text>
          <Input.TextArea
            rows={6}
            value={scoresText}
            onChange={(event) => setScoresText(event.target.value)}
            placeholder={'{\n  "accuracy": 90,\n  "completeness": 85\n}'}
            disabled={editingDisabled}
            style={{ fontFamily: 'monospace', marginTop: 4 }}
          />
          <Text type="secondary" style={{ fontSize: 12 }}>
            纯文本 JSON 对象；值为 0..100 的有限数字。留空提交 null。
          </Text>
        </div>

        <div>
          <Text strong>期望字段问题路径 expectedFieldPaths</Text>
          <Input.TextArea
            rows={5}
            value={pathsText}
            onChange={(event) => setPathsText(event.target.value)}
            placeholder={'/title\n/desc'}
            disabled={editingDisabled}
            style={{ fontFamily: 'monospace', marginTop: 4 }}
          />
          <Text type="secondary" style={{ fontSize: 12 }}>
            每行一个路径，或输入 JSON 字符串数组；空数组 [] 表示「明确无字段问题」，留空提交 null。
            路径为 schema.fields 中字段名对应的单字段 JSON Pointer；字段名包含 / 写 ~1，包含 ~ 写 ~0。
          </Text>
        </div>

        <Space>
          <Button
            type="primary"
            loading={saving}
            disabled={!sampleId || editingDisabled}
            onClick={() => void handleSave()}
          >
            保存金标标签
          </Button>
        </Space>
      </Space>
    </Card>
  );
}

export default AiReviewGoldLabelsEditor;
