import { useCallback, useEffect, useMemo, useState } from 'react';
import { App as AntdApp, Alert, Button, Card, Col, Collapse, Descriptions, Input, InputNumber, Progress, Row, Select, Space, Table, Tag, Typography } from 'antd';
import type { ColumnsType } from 'antd/es/table';

import { aiReviewApi } from '../../../api/aiReview';
import { getApiErrorMessage } from '../../../api/client';
import { ownerApi } from '../../../api/owner';
import type { OwnerTask } from '../../../types/owner';
import type {
  AiDecision,
  AiReviewEvalContext,
  AiReviewEvalDataset,
  AiReviewEvalDetail,
  AiReviewEvalGoldSummary,
  AiReviewGoldVersionStats,
  AiReviewEvalItem,
  AiReviewEvalRun,
  AiReviewRule,
  AiReviewRuleVersionSummary,
} from '../../../types/aiReview';

const { Text } = Typography;

const decisionMeta: Record<AiDecision, { label: string; color: string }> = {
  PASS: { label: 'PASS', color: 'success' },
  NEED_HUMAN_REVIEW: { label: 'NEED_HUMAN_REVIEW', color: 'warning' },
  REJECT: { label: 'REJECT', color: 'error' },
};

const evalStatusMeta: Record<AiReviewEvalRun['status'], { label: string; color: string }> = {
  pending: { label: '排队中', color: 'default' },
  running: { label: '评估中', color: 'processing' },
  completed: { label: '已完成', color: 'success' },
  failed: { label: '失败', color: 'error' },
  cancelled: { label: '已取消', color: 'default' },
};

const humanDecisionMeta: Record<string, { label: string; color: string }> = {
  approve: { label: '通过', color: 'success' },
  return: { label: '打回', color: 'error' },
  revise: { label: '修订', color: 'warning' },
  escalate: { label: '升级', color: 'purple' },
};

function percent(value?: number | null) {
  return value == null ? '—' : `${(value * 100).toFixed(1)}%`;
}

type GoldMetricKey =
  | 'successCount'
  | 'completionRate'
  | 'falseRejectRate'
  | 'falsePassRate'
  | 'strictAgreementRate'
  | 'coverage'
  | 'needHumanRate'
  | 'avgTotalTokens'
  | 'avgLatencyMs'
  | 'fieldIssuePrecision'
  | 'fieldIssueRecall'
  | 'fieldLabeledSamples'
  | 'scoreMAE'
  | 'comparedDimensions'
  | 'confidenceSamples'
  | 'confidenceECE';

interface GoldMetricDef {
  key: GoldMetricKey;
  label: string;
  format: 'rate' | 'count' | 'number';
}

const GOLD_METRICS: GoldMetricDef[] = [
  { key: 'successCount', label: '成功样本', format: 'count' },
  { key: 'completionRate', label: '完成率', format: 'rate' },
  { key: 'falseRejectRate', label: '误杀率', format: 'rate' },
  { key: 'falsePassRate', label: '漏放率', format: 'rate' },
  { key: 'strictAgreementRate', label: '严格一致率', format: 'rate' },
  { key: 'coverage', label: '有效覆盖率', format: 'rate' },
  { key: 'needHumanRate', label: '需人工率', format: 'rate' },
  { key: 'avgTotalTokens', label: '平均 Token', format: 'number' },
  { key: 'avgLatencyMs', label: '平均耗时 ms', format: 'number' },
  { key: 'fieldIssuePrecision', label: '字段精确率', format: 'rate' },
  { key: 'fieldIssueRecall', label: '字段召回率', format: 'rate' },
  { key: 'fieldLabeledSamples', label: '字段标注样本', format: 'count' },
  { key: 'scoreMAE', label: '维度分数 MAE', format: 'number' },
  { key: 'comparedDimensions', label: '比较维度数', format: 'count' },
  { key: 'confidenceSamples', label: '置信度样本数', format: 'count' },
  { key: 'confidenceECE', label: '置信度 ECE', format: 'number' },
];

function formatGoldMetric(value: number | null | undefined, format: GoldMetricDef['format']) {
  if (value == null) return '—';
  if (format === 'rate') return `${(value * 100).toFixed(2)}%`;
  if (format === 'count') return String(value);
  return Number.isInteger(value) ? String(value) : value.toFixed(2);
}

function EvalResultCell({ item }: { item?: AiReviewEvalItem }) {
  if (!item) return <Text type="secondary">等待中</Text>;
  if (item.status === 'failed') {
    return <Tag color="error">失败</Tag>;
  }
  if (item.status !== 'success' || !item.decision) {
    return <Text type="secondary">{item.status === 'running' ? '评估中' : '等待中'}</Text>;
  }
  return (
    <Space size={4} wrap>
      <Tag color={decisionMeta[item.decision].color}>{item.decision}</Tag>
      <Text>{item.totalScore == null ? '-' : item.totalScore.toFixed(2)}</Text>
    </Space>
  );
}

function resolveContext(detail: AiReviewEvalDetail | null): AiReviewEvalContext | null {
  if (!detail) return null;
  return detail.evaluationContext ?? detail.run.evaluationContext ?? null;
}

function ConfidenceBucketsTable({
  title,
  buckets,
}: {
  title: string;
  buckets: AiReviewGoldVersionStats['confidenceBuckets'];
}) {
  if (!buckets || buckets.length === 0) return null;
  return (
    <div>
      <Text strong style={{ display: 'block', marginBottom: 4 }}>{title}</Text>
      <Table
        size="small"
        rowKey={(record, index) => `${title}-${record.count}-${index}`}
        pagination={false}
        dataSource={buckets}
        columns={[
          {
            title: '置信度区间',
            width: 120,
            render: (_, __, index) => `${index * 10}% ~ ${(index + 1) * 10}%`,
          },
          { title: '样本数', dataIndex: 'count', width: 90 },
          {
            title: '平均置信度',
            width: 110,
            render: (_, record) =>
              record.avgConfidence == null ? '—' : record.avgConfidence.toFixed(4),
          },
          {
            title: '准确率',
            width: 100,
            render: (_, record) =>
              record.accuracy == null ? '—' : `${(record.accuracy * 100).toFixed(2)}%`,
          },
        ]}
      />
    </div>
  );
}

export function GoldSummaryView({
  gold,
  baselineVersion,
  candidateVersion,
  isBootstrap,
  context,
}: {
  gold: AiReviewEvalGoldSummary;
  baselineVersion: number;
  candidateVersion: number;
  isBootstrap: boolean;
  context: AiReviewEvalContext | null;
}) {
  const candidate = gold.candidate ?? null;
  const baseline = gold.baseline ?? null;
  const rows = GOLD_METRICS.map((metric) => ({
    key: metric.key,
    label: metric.label,
    format: metric.format,
    baseline: baseline?.[metric.key],
    candidate: candidate?.[metric.key],
  }));

  const contextItems = [
    { key: 'datasetVersion', label: '数据集版本', children: context?.datasetVersion ?? '—' },
    {
      key: 'bootstrap',
      label: 'Bootstrap',
      children: context?.bootstrap === true ? '是（仅绝对门槛）' : '否',
    },
    {
      key: 'samples',
      label: '固定样本数',
      children: context?.samples?.length ?? 0,
    },
    { key: 'environmentHash', label: '模型环境哈希', children: context?.environmentHash ?? '—' },
    { key: 'manifestHash', label: 'Manifest 哈希', children: context?.manifestHash ?? '—' },
  ];

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Row gutter={[12, 12]}>
        {[
          { label: '金标样本数', value: gold.sampleCount ?? 0 },
          { label: '通过类 approve', value: gold.approveCount ?? 0 },
          { label: '打回类 return/revise', value: gold.rejectCount ?? 0 },
          { label: 'Bootstrap', value: gold.bootstrap ? '是' : '否' },
        ].map((metric) => (
          <Col xs={12} md={6} key={metric.label}>
            <div className="eval-metric">
              <span className="eval-metric-value">{metric.value}</span>
              <span className="eval-metric-label">{metric.label}</span>
            </div>
          </Col>
        ))}
      </Row>

      {isBootstrap && (
        <Alert
          type="info"
          showIcon
          message="首次发布 Bootstrap：基线 = 候选，只验证绝对门槛，不表示相对已发布版本有提升。"
        />
      )}

      <Table
        rowKey="key"
        size="small"
        pagination={false}
        scroll={{ x: 'max-content' }}
        dataSource={rows}
        columns={[
          { title: '指标', dataIndex: 'label', width: 160, fixed: 'left' },
          {
            title: `基线 v${baselineVersion}`,
            width: 140,
            render: (_, row) => formatGoldMetric(row.baseline, row.format),
          },
          {
            title: `候选 v${candidateVersion}`,
            width: 140,
            render: (_, row) => formatGoldMetric(row.candidate, row.format),
          },
        ]}
      />

      {!isBootstrap && (
        <ConfidenceBucketsTable title="基线置信度分桶" buckets={baseline?.confidenceBuckets ?? null} />
      )}
      <ConfidenceBucketsTable title="候选置信度分桶" buckets={candidate?.confidenceBuckets ?? null} />

      <Collapse
        items={[
          {
            key: 'context',
            label: '评估上下文（固定样本数 / 哈希）',
            children: (
              <Descriptions size="small" column={1} items={contextItems} />
            ),
          },
        ]}
      />
    </Space>
  );
}

export function RuleEvaluationPanel({
  rule,
  versions,
  onLatestGoldRunChange,
}: {
  rule: AiReviewRule;
  versions: AiReviewRuleVersionSummary[];
  onLatestGoldRunChange?: (run: AiReviewEvalRun | null) => void;
}) {
  const { message, modal } = AntdApp.useApp();
  const [tasks, setTasks] = useState<OwnerTask[]>([]);
  const [taskLoading, setTaskLoading] = useState(false);
  const [taskId, setTaskId] = useState('');
  const [dataset, setDataset] = useState<AiReviewEvalDataset>('live');
  const [sampleIdsText, setSampleIdsText] = useState('');
  const [baselineVersion, setBaselineVersion] = useState<number | undefined>();
  const [candidateVersion, setCandidateVersion] = useState<number | undefined>();
  const [sampleLimit, setSampleLimit] = useState(20);
  const [reason, setReason] = useState('');
  const [creating, setCreating] = useState(false);
  const [detail, setDetail] = useState<AiReviewEvalDetail | null>(null);
  const [pollError, setPollError] = useState<string | null>(null);

  const publishedVersion = rule.publishedVersion ?? null;

  useEffect(() => {
    setTaskId(rule.scopeTaskId ?? '');
    setDetail(null);
    setPollError(null);
    setDataset('live');
    setSampleIdsText('');
    setReason('');
    setCandidateVersion(rule.version);
    if (publishedVersion != null) {
      setBaselineVersion(publishedVersion);
    } else if (versions.length >= 2) {
      setBaselineVersion(versions[1].version);
    } else {
      setBaselineVersion(rule.version);
    }
  }, [publishedVersion, rule.ruleId, rule.scopeTaskId, rule.version, versions]);

  useEffect(() => {
    let cancelled = false;
    setTaskLoading(true);
    ownerApi
      .listTasks()
      .then((response) => {
        if (!cancelled) setTasks(response.items ?? []);
      })
      .catch((error) => {
        if (!cancelled) message.error(getApiErrorMessage(error, '任务列表加载失败'));
      })
      .finally(() => {
        if (!cancelled) setTaskLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [message]);

  const pollRun = useCallback(
    async (runId: string) => {
      const next = await aiReviewApi.getRuleEvaluation(rule.ruleId, runId);
      return next;
    },
    [rule.ruleId],
  );

  useEffect(() => {
    const run = detail?.run;
    if (!run || (run.status !== 'pending' && run.status !== 'running')) {
      return;
    }
    let cancelled = false;
    let timer: number | undefined;
    const tick = async () => {
      try {
        const next = await pollRun(run.runId);
        if (cancelled) return;
        setDetail(next);
        setPollError(null);
        if (next.run.status === 'pending' || next.run.status === 'running') {
          timer = window.setTimeout(tick, 2000);
        }
      } catch (error) {
        if (cancelled) return;
        setPollError(getApiErrorMessage(error, '评估进度刷新失败'));
        timer = window.setTimeout(tick, 4000);
      }
    };
    timer = window.setTimeout(tick, 1500);
    return () => {
      cancelled = true;
      if (timer) window.clearTimeout(timer);
    };
  }, [detail?.run.runId, detail?.run.status, pollRun]);

  const context = resolveContext(detail);
  const isGoldRun = useMemo(
    () => context?.samples != null || context?.bootstrap === true || detail?.run.summary?.gold != null,
    [context, detail?.run.summary?.gold],
  );

  useEffect(() => {
    const run = detail?.run;
    if (!run) return;
    if (run.status === 'completed' && isGoldRun) {
      onLatestGoldRunChange?.(run);
    }
  }, [detail?.run, isGoldRun, onLatestGoldRunChange]);

  const compareRows = useMemo(() => {
    if (!detail) return [];
    const grouped = new Map<
      string,
      {
        annotationId: string;
        baseline?: AiReviewEvalItem;
        candidate?: AiReviewEvalItem;
        humanDecision?: string;
      }
    >();
    for (const item of detail.items) {
      const row = grouped.get(item.annotationId) ?? { annotationId: item.annotationId };
      if (item.ruleVersion === detail.run.baselineVersion) row.baseline = item;
      if (item.ruleVersion === detail.run.candidateVersion) row.candidate = item;
      if (item.humanDecision) row.humanDecision = item.humanDecision;
      grouped.set(item.annotationId, row);
    }
    return Array.from(grouped.values()).sort((a, b) =>
      a.annotationId.localeCompare(b.annotationId, undefined, { numeric: true }));
  }, [detail]);

  const goldExpectedByAnnotation = useMemo(() => {
    const map = new Map<string, string>();
    for (const sample of context?.samples ?? []) {
      if (sample.annotationId && sample.expectedDecision) {
        map.set(sample.annotationId, sample.expectedDecision);
      }
    }
    return map;
  }, [context]);

  function parseSampleIds() {
    if (!sampleIdsText.trim()) return [];
    return sampleIdsText
      .split(/[,，\s]+/)
      .map((id) => id.trim())
      .filter(Boolean);
  }

  function handleDatasetChange(next: AiReviewEvalDataset) {
    setDataset(next);
    if (next === 'gold') {
      if (publishedVersion == null) {
        setBaselineVersion(rule.version);
        setCandidateVersion(rule.version);
      } else {
        setBaselineVersion(publishedVersion);
        setCandidateVersion(rule.version);
      }
    } else if (publishedVersion != null) {
      setBaselineVersion(publishedVersion);
      setCandidateVersion(rule.version);
    } else if (versions.length >= 2) {
      setBaselineVersion(versions[1].version);
      setCandidateVersion(rule.version);
    } else {
      setBaselineVersion(undefined);
      setCandidateVersion(rule.version);
    }
  }

  function confirmCreate() {
    if (baselineVersion == null || candidateVersion == null) {
      message.warning('请选择基线和候选版本');
      return;
    }
    if (baselineVersion === candidateVersion && !(dataset === 'gold' && publishedVersion == null)) {
      message.warning('基线版本和候选版本不能相同（仅首次发布 gold 可执行 bootstrap）');
      return;
    }
    if (!taskId) {
      message.warning('请选择评估任务');
      return;
    }
    const sampleIds = dataset === 'gold' ? parseSampleIds() : [];
    const isBootstrap = dataset === 'gold' && baselineVersion === candidateVersion;

    modal.confirm({
      title: dataset === 'gold' ? '发起金标评测' : '发起离线 A/B 评估',
      content: (
        <Space direction="vertical" size={4}>
          <Text>
            对比 v{baselineVersion} → v{candidateVersion}
            {isBootstrap ? '（Bootstrap：基线 = 候选，仅验证绝对门槛）' : ''}
            {dataset === 'gold' && sampleIds.length > 0
              ? `，固定样本 ${sampleIds.length} 条`
              : `，最多 ${sampleLimit} 条样本`}
            。
          </Text>
          {dataset === 'gold' && (
            <Text type="secondary">金标评测结果只写评估表，不影响生产任务和人工裁决。</Text>
          )}
          {dataset === 'live' && (
            <Text type="secondary">
              预计最多 {sampleLimit * 2} 次模型调用；结果只写评估表，不影响生产任务和人工裁决。
            </Text>
          )}
        </Space>
      ),
      okText: '开始评估',
      onOk: async () => {
        setCreating(true);
        setDetail(null);
        setPollError(null);
        try {
          const run = await aiReviewApi.createRuleEvaluation(rule.ruleId, {
            baselineVersion,
            candidateVersion,
            taskId,
            sampleLimit,
            reason: reason.trim() || undefined,
            dataset,
            sampleIds: dataset === 'gold' && sampleIds.length > 0 ? sampleIds : undefined,
          });
          setDetail({ run, items: [] });
        } catch (error) {
          message.error(getApiErrorMessage(error, '发起评估失败'));
        } finally {
          setCreating(false);
        }
      },
    });
  }

  const run = detail?.run;
  const progress = run && run.totalItems > 0
    ? Math.round((run.completedItems / run.totalItems) * 100)
    : 0;
  const isBootstrapRun = Boolean(
    run && (context?.bootstrap === true || run.baselineVersion === run.candidateVersion),
  );

  const versionOptions = versions.map((version) => ({
    value: version.version,
    label: `v${version.version} · ${version.changeReason || version.status}`,
  }));

  const liveStatsRows =
    run?.summary && !run.summary.gold && run.summary.baseline && run.summary.candidate
      ? [
          {
            key: 'baseline',
            version: `v${run.baselineVersion}`,
            ...run.summary.baseline,
          },
          {
            key: 'candidate',
            version: `v${run.candidateVersion}`,
            ...run.summary.candidate,
          },
        ]
      : [];

  const needsTwoVersionsForLive = dataset === 'live' && versions.length < 2;

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Alert
        type="info"
        showIcon
        message={
          dataset === 'gold'
            ? '金标评测：使用固定金标样本验证绝对门槛；首次发布可在 baseline = candidate 下执行 bootstrap。'
            : '离线评估与生产队列隔离：同一批样本分别用两个规则版本各跑一次。'
        }
      />
      <Card size="small" title="发起评估">
        <Space direction="vertical" size="middle" style={{ width: '100%' }}>
          <Row gutter={12}>
            <Col xs={24} md={12}>
              <Text type="secondary">数据集</Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                value={dataset}
                onChange={handleDatasetChange}
                options={[
                  { value: 'live', label: 'live · 生产样本' },
                  { value: 'gold', label: 'gold · 金标固定样本' },
                ]}
              />
            </Col>
            <Col xs={24} md={12}>
              <Text type="secondary">评估任务</Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                placeholder="选择任务"
                showSearch
                optionFilterProp="label"
                loading={taskLoading}
                value={taskId || undefined}
                onChange={setTaskId}
                options={tasks.map((task) => ({
                  value: task.taskId,
                  label: `${task.title}（ID: ${task.taskId}）`,
                }))}
                notFoundContent="暂无任务"
              />
            </Col>
          </Row>

          {dataset === 'gold' && (
            <div>
              <Text type="secondary">固定样本 ID（可选，逗号分隔）</Text>
              <Input
                style={{ marginTop: 4 }}
                placeholder="例如 ann-101, ann-102, ann-103"
                value={sampleIdsText}
                onChange={(event) => setSampleIdsText(event.target.value)}
              />
            </div>
          )}

          <Row gutter={12}>
            <Col xs={24} md={12}>
              <Text type="secondary">基线版本</Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                value={baselineVersion}
                onChange={setBaselineVersion}
                options={versionOptions}
              />
            </Col>
            <Col xs={24} md={12}>
              <Text type="secondary">候选版本（当前草稿）</Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                value={candidateVersion}
                onChange={setCandidateVersion}
                options={versionOptions}
              />
            </Col>
          </Row>

          {dataset === 'gold' && publishedVersion == null && (
            <Alert
              type="info"
              showIcon
              message="首次发布：可令基线 = 候选（bootstrap），只验证绝对门槛，不表示相对提升。"
            />
          )}
          {needsTwoVersionsForLive && (
            <Alert
              type="warning"
              showIcon
              message="live 评估至少需要两个规则版本；如需验证首次发布的绝对门槛，请改用 gold 数据集。"
            />
          )}

          <Row gutter={12}>
            <Col xs={24} md={12}>
              <Text type="secondary">样本上限</Text>
              <InputNumber
                style={{ width: '100%', marginTop: 4 }}
                min={1}
                max={50}
                precision={0}
                value={sampleLimit}
                onChange={(value) => setSampleLimit(value ?? 20)}
              />
            </Col>
            <Col xs={24} md={12}>
              <Text type="secondary">评估原因（可选）</Text>
              <Input
                style={{ marginTop: 4 }}
                placeholder="例如：候选草稿金标验证"
                value={reason}
                onChange={(event) => setReason(event.target.value)}
              />
            </Col>
          </Row>

          <Button
            type="primary"
            loading={creating}
            disabled={needsTwoVersionsForLive}
            onClick={confirmCreate}
          >
            发起评估（{dataset === 'gold' ? '金标' : `预计最多 ${sampleLimit * 2} 次调用`}）
          </Button>
        </Space>
      </Card>

      {pollError && <Alert type="warning" showIcon message={pollError} />}

      {run && (
        <Card
          size="small"
          title={
            <Space wrap>
              <span>评估结果</span>
              <Tag color={evalStatusMeta[run.status].color}>{evalStatusMeta[run.status].label}</Tag>
              <Tag color={isGoldRun ? 'gold' : 'blue'}>{isGoldRun ? 'gold' : 'live'}</Tag>
              <Text type="secondary">
                v{run.baselineVersion} → v{run.candidateVersion}
                {run.taskTitle ? ` · ${run.taskTitle}` : ''}
              </Text>
            </Space>
          }
        >
          <Space direction="vertical" size="middle" style={{ width: '100%' }}>
            <div>
              <Progress percent={progress} status={run.status === 'failed' ? 'exception' : undefined} />
              <Text type="secondary">
                已处理 {run.completedItems}/{run.totalItems} 条，失败 {run.failedItems} 条
                {run.createdAt ? ` · 创建于 ${run.createdAt}` : ''}
              </Text>
            </div>

            {run.errorSummary && <Alert type="error" showIcon message={run.errorSummary} />}

            {run.summary?.gold ? (
              <GoldSummaryView
                gold={run.summary.gold}
                baselineVersion={run.baselineVersion}
                candidateVersion={run.candidateVersion}
                isBootstrap={isBootstrapRun}
                context={context}
              />
            ) : run.summary ? (
              <LiveSummaryView run={run} statsRows={liveStatsRows} />
            ) : null}

            <EvalItemsTable
              rows={compareRows}
              run={run}
              isGold={isGoldRun}
              isBootstrap={isBootstrapRun}
              goldExpectedByAnnotation={goldExpectedByAnnotation}
            />
          </Space>
        </Card>
      )}
    </Space>
  );
}

function LiveSummaryView({
  run,
  statsRows,
}: {
  run: AiReviewEvalRun;
  statsRows: Array<Record<string, unknown>>;
}) {
  const summary = run.summary;
  if (!summary) return null;
  return (
    <>
      <Row gutter={[12, 12]}>
        {[
          { label: '对比样本', value: summary.sampleCount ?? 0 },
          { label: '决策变化', value: summary.decisionChangedCount ?? 0 },
          { label: '平均分差', value: summary.avgScoreDelta == null ? '—' : summary.avgScoreDelta.toFixed(2) },
          { label: '人工参考样本', value: summary.humanReviewedCount ?? 0 },
          {
            label: 'Token（基线/候选）',
            value: `${summary.baselineTokens ?? 0} / ${summary.candidateTokens ?? 0}`,
          },
        ].map((metric) => (
          <Col xs={12} md={8} key={metric.label}>
            <div className="eval-metric">
              <span className="eval-metric-value">{metric.value}</span>
              <span className="eval-metric-label">{metric.label}</span>
            </div>
          </Col>
        ))}
      </Row>

      <Table
        rowKey="key"
        size="small"
        pagination={false}
        scroll={{ x: 'max-content' }}
        dataSource={statsRows}
        columns={[
          { title: '版本', dataIndex: 'version', width: 80 },
          { title: '成功样本', dataIndex: 'successCount', width: 90 },
          { title: '严格一致率', render: (_, row) => percent(row.agreementRate as number | undefined) },
          { title: '误杀率', render: (_, row) => percent(row.falseReturnRate as number | undefined) },
          { title: '漏检率', render: (_, row) => percent(row.missRate as number | undefined) },
          { title: 'Token', dataIndex: 'totalTokens', width: 90 },
        ]}
      />
      <Text type="secondary">
        人工参考只统计 approve / return；正值分差、误杀差、漏检差表示候选版本更优。
      </Text>
    </>
  );
}

function EvalItemsTable({
  rows,
  run,
  isGold,
  isBootstrap,
  goldExpectedByAnnotation,
}: {
  rows: Array<{
    annotationId: string;
    baseline?: AiReviewEvalItem;
    candidate?: AiReviewEvalItem;
    humanDecision?: string;
  }>;
  run: AiReviewEvalRun;
  isGold: boolean;
  isBootstrap: boolean;
  goldExpectedByAnnotation: Map<string, string>;
}) {
  const columns: ColumnsType<(typeof rows)[number]> = [
    { title: '标注', dataIndex: 'annotationId', width: 110, fixed: 'left' },
  ];

  if (isGold) {
    columns.push({
      title: '金标期望',
      width: 110,
      render: (_, row) => {
        const expected = goldExpectedByAnnotation.get(row.annotationId);
        if (!expected) return <Text type="secondary">未标注</Text>;
        const meta =
          expected === 'approve'
            ? { label: '通过', color: 'success' }
            : expected === 'return' || expected === 'revise'
              ? { label: '打回', color: 'error' }
              : { label: expected, color: 'default' };
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    });
  }

  if (!isBootstrap) {
    columns.push({
      title: `基线 v${run.baselineVersion}`,
      width: 180,
      render: (_, row) => <EvalResultCell item={row.baseline} />,
    });
  }

  columns.push({
    title: `候选 v${run.candidateVersion}${isBootstrap ? '（Bootstrap）' : ''}`,
    width: 180,
    render: (_, row) => <EvalResultCell item={row.candidate ?? row.baseline} />,
  });

  if (!isBootstrap) {
    columns.push({
      title: '分数差',
      width: 90,
      render: (_, row) => {
        const before = row.baseline?.totalScore;
        const after = row.candidate?.totalScore;
        if (before == null || after == null) return '-';
        const delta = after - before;
        return (
          <Text type={delta > 0 ? 'success' : delta < 0 ? 'danger' : 'secondary'}>
            {delta > 0 ? '+' : ''}{delta.toFixed(2)}
          </Text>
        );
      },
    });
  }

  if (!isGold) {
    columns.push({
      title: '人工参考',
      width: 90,
      render: (_, row) => {
        const meta = row.humanDecision ? humanDecisionMeta[row.humanDecision] : undefined;
        return meta ? <Tag color={meta.color}>{meta.label}</Tag> : <Text type="secondary">未复核</Text>;
      },
    });
  }

  columns.push({
    title: '错误',
    render: (_, row) => {
      const errors = [row.baseline?.errorSummary, row.candidate?.errorSummary].filter(
        (value): value is string => Boolean(value),
      );
      return errors.length > 0 ? (
        <Text type="danger" style={{ fontSize: 12 }}>{errors.join(' / ')}</Text>
      ) : (
        '-'
      );
    },
  });

  return (
    <Table
      rowKey="annotationId"
      size="small"
      scroll={{ x: 'max-content' }}
      pagination={{ defaultPageSize: 10, showTotal: (total) => `共 ${total} 条样本` }}
      dataSource={rows}
      columns={columns}
    />
  );
}

export default RuleEvaluationPanel;
