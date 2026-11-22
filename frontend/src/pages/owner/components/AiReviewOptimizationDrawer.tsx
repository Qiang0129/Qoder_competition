import { useEffect, useState } from 'react';
import {
  Alert, App, Button, Card, Col, Drawer, Progress, Row, Select, Space, Table, Tabs, Tag, Typography, Steps,
} from 'antd';
import { aiReviewApi } from '../../../api/aiReview';
import { getApiErrorMessage } from '../../../api/client';
import { ownerApi } from '../../../api/owner';
import type { AiReviewEvalDetail, AiReviewFeedbackSampleList, AiReviewOptimization, AiReviewOptimizationProposal, AiReviewOptimizationStep, AiReviewRule } from '../../../types/aiReview';
import type { OwnerTask } from '../../../types/owner';
import { GoldSummaryView } from './AiReviewRuleEvaluationPanel';
import { getPublishInvalidItems } from './AiReviewRuleVersionDrawer';

const { Text, Paragraph } = Typography;
const verdict: Record<string, string> = {
  PASS: '通过',
  REJECT: '打回',
  NEED_HUMAN_REVIEW: '转人工',
  approve: '通过',
  return: '打回',
  revise: '修订',
};

export default function AiReviewOptimizationDrawer({ rule, onClose, onChanged }: {
  rule: AiReviewRule;
  onClose: () => void;
  onChanged: () => void;
}) {
  const { modal, message } = App.useApp();
  const [tasks, setTasks] = useState<OwnerTask[]>([]);
  const [taskId, setTaskId] = useState(rule.scopeTaskId ?? '');
  const [version, setVersion] = useState(rule.version);
  const [optimization, setOptimization] = useState<AiReviewOptimization>();
  const [proposal, setProposal] = useState<AiReviewOptimizationProposal>();
  const [progressSteps, setProgressSteps] = useState<AiReviewOptimizationStep[]>([]);
  const [optimizing, setOptimizing] = useState(false);
  const [runId, setRunId] = useState<string>();
  const [detail, setDetail] = useState<AiReviewEvalDetail>();
  const [selected, setSelected] = useState<string[]>([]);
  const [busy, setBusy] = useState<'load' | 'optimize' | 'decide' | 'evaluate' | 'publish' | null>('load');
  const [error, setError] = useState<string>();
  const [pollError, setPollError] = useState<string>();

  useEffect(() => {
    let active = true;
    async function load() {
      try {
        const [saved, taskList] = await Promise.all([
          aiReviewApi.getRuleOptimization(rule.ruleId),
          rule.scopeTaskId ? Promise.resolve(null) : ownerApi.listTasks(),
        ]);
        if (!active) return;
        setTasks(taskList?.items ?? []);
        setOptimizing(saved.status === 'running');
        setProgressSteps(saved.steps ?? []);
        setProposal(saved.proposal ?? undefined);
        if (saved.error) setError(saved.error);
        if (saved.result) {
          setOptimization(saved.result);
          setVersion(saved.result.candidate.version);
          setTaskId(saved.result.taskId);
          setRunId(saved.result.evaluationRunId ?? undefined);
        }
      } catch (cause) {
        if (active) setError(getApiErrorMessage(cause, '读取优化状态失败'));
      } finally {
        if (active) setBusy(null);
      }
    }
    void load();
    return () => { active = false; };
  }, [rule.ruleId, rule.scopeTaskId]);

  useEffect(() => {
    if (!optimizing) return;
    let active = true;
    let timer: number | undefined;
    async function pollOptimization() {
      try {
        const next = await aiReviewApi.getRuleOptimization(rule.ruleId);
        if (!active) return;
        setPollError(undefined);
        setProgressSteps(next.steps ?? []);
        if (next.status === 'running') {
          timer = window.setTimeout(() => void pollOptimization(), 2000);
          return;
        }
        setOptimizing(false);
        if (next.error) setError(next.error);
        if (next.proposal) {
          setProposal(next.proposal);
          setSelected([]);
        } else if (next.result) {
          setOptimization(next.result);
          setVersion(next.result.candidate.version);
          setTaskId(next.result.taskId);
          setRunId(next.result.evaluationRunId ?? undefined);
          setSelected([]);
        } else if (!next.error) {
          setError('本次优化已结束，当前没有待选方案');
        }
      } catch (cause) {
        if (!active) return;
        setPollError(getApiErrorMessage(cause, '读取优化进度失败'));
        timer = window.setTimeout(() => void pollOptimization(), 4000);
      }
    }
    void pollOptimization();
    return () => {
      active = false;
      if (timer) window.clearTimeout(timer);
    };
  }, [optimizing, rule.ruleId]);

  useEffect(() => {
    if (!runId) return;
    let active = true;
    let timer: number | undefined;
    async function poll(id: string) {
      try {
        const next = await aiReviewApi.getRuleEvaluation(rule.ruleId, id);
        if (!active) return;
        setDetail(next);
        setPollError(undefined);
        if (['pending', 'running'].includes(next.run.status)) {
          timer = window.setTimeout(() => void poll(id), 2000);
        }
      } catch (cause) {
        if (!active) return;
        setPollError(getApiErrorMessage(cause, '读取评测进度失败'));
        timer = window.setTimeout(() => void poll(id), 4000);
      }
    }
    void poll(runId);
    return () => {
      active = false;
      if (timer) window.clearTimeout(timer);
    };
  }, [rule.ruleId, runId]);

  async function generate() {
    setBusy('optimize');
    setError(undefined);
    try {
      const queued = await aiReviewApi.optimizeRule(rule.ruleId, {
        expectedVersion: version, taskId, sampleIds: selected,
      });
      setProgressSteps(queued.steps ?? []);
      setOptimizing(true);
    } catch (cause) {
      setError(getApiErrorMessage(cause, '生成候选失败'));
    } finally {
      setBusy(null);
    }
  }

  async function decide(choiceId: number) {
    if (!proposal) return;
    setBusy('decide');
    setError(undefined);
    try {
      await aiReviewApi.decideRuleOptimization(rule.ruleId, proposal.id, choiceId);
      setProposal(undefined);
      if (choiceId === 0) {
        resetSelection();
        return;
      }
      onChanged();
      const saved = await aiReviewApi.getRuleOptimization(rule.ruleId);
      if (!saved.result) {
        setError('方案已采用，请重新打开抽屉查看规则草稿');
        return;
      }
      setOptimization(saved.result);
      setVersion(saved.result.candidate.version);
      setTaskId(saved.result.taskId);
      setRunId(saved.result.evaluationRunId ?? undefined);
      setSelected([]);
      message.success(`已生成草稿 v${saved.result.candidate.version}`);
    } catch (cause) {
      setError(getApiErrorMessage(cause, '处理优化方案失败'));
    } finally {
      setBusy(null);
    }
  }

  async function evaluate() {
    if (!optimization) return;
    setBusy('evaluate');
    setError(undefined);
    try {
      const run = await aiReviewApi.createRuleEvaluation(rule.ruleId, {
        dataset: 'gold',
        taskId: optimization.taskId,
        baselineVersion: optimization.baselineVersion,
        candidateVersion: optimization.candidate.version,
        sampleIds: selected,
      });
      setDetail(undefined);
      setRunId(run.runId);
    } catch (cause) {
      setError(getApiErrorMessage(cause, '发起金标验证失败'));
    } finally {
      setBusy(null);
    }
  }

  async function publish() {
    if (!optimization || !detail) return;
    setBusy('publish');
    setError(undefined);
    try {
      const result = await aiReviewApi.publishRule(rule.ruleId, {
        evaluationRunId: detail.run.runId,
        expectedVersion: optimization.candidate.version,
      });
      setOptimization({
        ...optimization,
        candidate: { ...optimization.candidate, publishedVersion: result.publishedVersion },
      });
      message.success(`已发布 v${result.publishedVersion}`);
      onChanged();
    } catch (cause) {
      const reasons = getPublishInvalidItems(cause);
      setError(reasons.length ? reasons.join('\n') : getApiErrorMessage(cause, '发布失败'));
    } finally {
      setBusy(null);
    }
  }

  function resetSelection() {
    setSelected([]);
    setProposal(undefined);
    setProgressSteps([]);
    setOptimization(undefined);
    setRunId(undefined);
    setDetail(undefined);
    setPollError(undefined);
    setError(undefined);
  }

  const published = optimization != null
    && optimization.candidate.version === optimization.candidate.publishedVersion;
  const evaluating = runId != null && (!detail || ['pending', 'running'].includes(detail.run.status));
  const locked = busy != null;
  return (
    <Drawer
      title={`从反馈优化 · ${rule.name}`}
      open
      width="min(1040px, 100vw)"
      closable={!locked}
      maskClosable={false}
      keyboard={!locked}
      onClose={onClose}
    >
      <Space vertical size="large" style={{ width: '100%' }}>
        {error && <Alert type="error" showIcon message={<span style={{ whiteSpace: 'pre-wrap' }}>{error}</span>} />}
        {pollError && <Alert type="warning" showIcon message={pollError} />}
        {progressSteps.length > 0 && (
          <Card title="优化过程">
            <OptimizationSteps steps={progressSteps} running={optimizing} failed={Boolean(error && !proposal && !optimization)} />
          </Card>
        )}
        {busy === 'load' ? <Card loading /> : optimizing ? null : proposal ? (
          <OptimizationChoices proposal={proposal} busy={locked} onDecide={(id) => void decide(id)} />
        ) : !optimization ? (
          <Card title="选择用于改进的人工反馈">
            <Space vertical style={{ width: '100%' }}>
              {!rule.scopeTaskId && (
                <Select
                  style={{ width: '100%' }}
                  placeholder="选择任务"
                  value={taskId || undefined}
                  disabled={locked}
                  options={tasks.map((task) => ({ value: task.taskId, label: task.title }))}
                  onChange={(value) => { setTaskId(value); setSelected([]); }}
                />
              )}
              <Text type="secondary">
                选择 2–8 道不同原题的训练反馈。Agent 会生成并回放多个方案，由你决定是否采用。
                {rule.hasUnpublishedChanges && ' 采用的方案会成为当前草稿，以已发布版本为基线。旧草稿可在版本历史查看。'}
              </Text>
              {taskId && (
                <OptimizationSamples key={taskId} taskId={taskId} role="training"
                  selected={selected} onSelect={setSelected} disabled={locked} />
              )}
              <Button type="primary" loading={busy === 'optimize'}
                disabled={locked || selected.length < 2 || !taskId} onClick={() => void generate()}>
                生成候选（已选 {selected.length} 条）
              </Button>
            </Space>
          </Card>
        ) : (
          <>
            <Card title="候选规则差异" extra={published && <Tag color="success">已发布</Tag>}>
              <Paragraph style={{ whiteSpace: 'pre-wrap' }}>{optimization.reason}</Paragraph>
              <PromptDiff before={optimization.baselinePrompt} after={optimization.candidate.promptTemplate}
                baseline={optimization.baselineVersion} candidateLabel={`候选 v${optimization.candidate.version}`} />
              <Text type="secondary">
                筛选回放 #{optimization.screening.sampleId} · 人工期望 {verdict[optimization.screening.expectedDecision]}
                {' · '}基线 {verdict[optimization.screening.baselineDecision]}
                {' → '}候选 {verdict[optimization.screening.candidateDecision]}
                {' · '}对比 {optimization.screening.candidateCount} 份候选
              </Text>
            </Card>
            {!published && (
              <Card title="选择独立金标验证集">
                <Space vertical style={{ width: '100%' }}>
                  <Text type="secondary">选择本任务的金标，已用于本规则优化的原题无法选入。发布要求至少 20 道，且通过和打回各至少 5 道。</Text>
                  <OptimizationSamples taskId={optimization.taskId} role="gold" selected={selected}
                    onSelect={setSelected} disabled={locked || evaluating} excluded={optimization.excludedItemIds} />
                  <Space wrap>
                    <Button type="primary" disabled={locked || evaluating || selected.length === 0}
                      loading={busy === 'evaluate'} onClick={() => void evaluate()}>
                      开始验证（已选 {selected.length} 条）
                    </Button>
                    <Button disabled={locked || evaluating} onClick={resetSelection}>
                      重新选错例
                    </Button>
                  </Space>
                </Space>
              </Card>
            )}
            {published && <Button onClick={resetSelection}>重新选错例</Button>}
            {runId && (
              <Card title="金标验证结果">
                {!detail ? <Text>正在读取验证结果…</Text> : <OptimizationEvaluation detail={detail} />}
                {!published && detail?.run.status === 'completed' && (
                  <Button type="primary" loading={busy === 'publish'} disabled={locked || evaluating}
                    onClick={() => {
                      modal.confirm({
                        title: `发布候选 v${optimization.candidate.version}？`,
                        content: '后端门禁通过后，该版本将成为规则的已发布版本。',
                        okText: '确认发布',
                        cancelText: '取消',
                        onOk: publish,
                      });
                    }}>
                    发布当前候选
                  </Button>
                )}
              </Card>
            )}
          </>
        )}
      </Space>
    </Drawer>
  );
}

function OptimizationSamples({ taskId, role, selected, onSelect, disabled, excluded }: {
  taskId: string;
  role: 'training' | 'gold';
  selected: string[];
  onSelect: (keys: string[]) => void;
  disabled: boolean;
  excluded?: string[];
}) {
  const { modal, message } = App.useApp();
  const [items, setItems] = useState<AiReviewFeedbackSampleList[]>([]);
  const [page, setPage] = useState(1);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  const limit = role === 'training' ? 8 : 50;
  useEffect(() => {
    let active = true;
    setLoading(true);
    setError(undefined);
    aiReviewApi.listFeedbackSamples({ taskId, role, page, pageSize: 10 })
      .then((result) => {
        if (!active) return;
        setItems(result.items);
        setTotal(result.total);
      })
      .catch((cause) => {
        if (active) setError(getApiErrorMessage(cause, '样本加载失败'));
      })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [taskId, role, page]);

  async function showSample(sampleId: string) {
    try {
      const sample = await aiReviewApi.getFeedbackSample(sampleId);
      modal.info({
        title: `反馈样本 #${sampleId}`,
        width: 720,
        content: (
          <Space vertical style={{ width: '100%' }}>
            <Text>人工裁决 {verdict[sample.humanDecision ?? ''] ?? '—'}</Text>
            <Paragraph style={{ whiteSpace: 'pre-wrap' }}>{sample.reason || '暂无人工意见'}</Paragraph>
            {[
              { title: '审核输入', value: sample.inputSnapshot },
              { title: 'AI 预审结果', value: sample.aiResultSnapshot },
              { title: '人工修订答案', value: sample.correctedAnswer },
            ].filter(({ value }) => value != null).map(({ title, value }) => (
              <details key={title}>
                <summary>{title}</summary>
                <pre style={{ maxHeight: 220, overflow: 'auto', whiteSpace: 'pre-wrap' }}>
                  {JSON.stringify(value, null, 2)}
                </pre>
              </details>
            ))}
          </Space>
        ),
      });
    } catch (cause) {
      message.error(getApiErrorMessage(cause, '反馈详情加载失败'));
    }
  }

  return (
    <Space vertical style={{ width: '100%' }}>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<AiReviewFeedbackSampleList>
        size="small"
        rowKey="sampleId"
        dataSource={items}
        loading={loading}
        scroll={{ x: 480 }}
        pagination={{ current: page, pageSize: 10, total, onChange: setPage, showSizeChanger: false }}
        rowSelection={{
          selectedRowKeys: selected,
          preserveSelectedRowKeys: true,
          getCheckboxProps: (sample) => ({
            disabled: disabled || Boolean(sample.itemId && excluded?.includes(sample.itemId))
              || (role === 'training' && !sample.sourceJobId)
              || (selected.length >= limit && !selected.includes(sample.sampleId)),
          }),
          onChange: (keys) => { if (!disabled) onSelect(keys.map(String).slice(0, limit)); },
        }}
        columns={[
          { title: '样本', dataIndex: 'sampleId', width: 90, render: (id) => (
            <Button type="link" size="small" onClick={() => void showSample(id)}>#{id}</Button>
          ) },
          { title: '原题', dataIndex: 'itemId', width: 75 },
          { title: 'AI 判定', dataIndex: 'aiDecision', width: 90, render: (value) => verdict[value] ?? '—' },
          { title: '人工裁决', dataIndex: 'humanDecision', width: 90, render: (value) => verdict[value] ?? '—' },
          { title: '人工意见', dataIndex: 'reasonSummary', ellipsis: true, render: (value) => value || '—' },
        ]}
      />
    </Space>
  );
}

function OptimizationSteps({ steps, running, failed }: {
  steps: AiReviewOptimizationStep[]; running: boolean; failed: boolean;
}) {
  const items = steps.map((step) => {
    switch (step.stage) {
      case 'queued': return { title: '等待执行' };
      case 'preparing': return { title: '准备样本与模型' };
      case 'generating': return {
        title: '分析人工反馈并生成方案',
        description: `使用 ${step.sampleCount} 条反馈，保留样本 #${step.sampleId} 用于回放`,
      };
      case 'baseline': return {
        title: '回放当前基线',
        description: `样本 #${step.sampleId}，生成了 ${step.candidateCount} 份可回放方案`,
      };
      case 'replay': return { title: `回放方案 ${step.index} / ${step.candidateCount}` };
    }
  });
  return <Steps direction="vertical" size="small"
    current={running || failed ? items.length - 1 : items.length}
    status={failed ? 'error' : 'process'} items={items} />;
}

function OptimizationChoices({ proposal, busy, onDecide }: {
  proposal: AiReviewOptimizationProposal; busy: boolean; onDecide: (id: number) => void;
}) {
  return (
    <Card title="选择是否采用优化方案">
      <Space vertical style={{ width: '100%' }}>
        <Text type="secondary">回放结果来自一条训练样本。采用后可用独立金标验证，再决定是否发布。</Text>
        {proposal.recommendedId === 0 && (
          <Alert type="warning" showIcon message="所有方案在这条回放样本上均低于基线，建议保留现有规则。" />
        )}
        <Tabs items={proposal.choices.map((choice) => ({
          key: String(choice.id),
          label: `方案 ${choice.id}`,
          children: (
            <Space vertical style={{ width: '100%' }}>
              {choice.id === proposal.recommendedId && <Tag color="blue">Agent 推荐</Tag>}
              {choice.screening.regression && <Tag color="warning">单样本回放低于基线</Tag>}
              <Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>{choice.reason}</Paragraph>
              <PromptDiff before={proposal.baselinePrompt} after={choice.promptTemplate}
                baseline={proposal.baselineVersion} candidateLabel={`方案 ${choice.id}`} />
              <Text>
                回放 #{choice.screening.sampleId} · 人工期望 {verdict[choice.screening.expectedDecision]}
                {' · '}基线 {verdict[choice.screening.baselineDecision]}
                {' → '}方案 {verdict[choice.screening.candidateDecision]}
              </Text>
              <Space wrap>
                <Button type="primary" disabled={busy} onClick={() => onDecide(choice.id)}>采用为规则草稿</Button>
                <Button disabled={busy} onClick={() => onDecide(0)}>保留现有规则</Button>
              </Space>
            </Space>
          ),
        }))} />
      </Space>
    </Card>
  );
}

function PromptDiff({ before, after, baseline, candidateLabel }: {
  before: string; after: string; baseline: number; candidateLabel: string;
}) {
  const oldLines = before.split('\n');
  const newLines = after.split('\n');
  const oldSet = new Set(oldLines);
  const newSet = new Set(newLines);
  return (
    <Row gutter={[12, 12]} style={{ marginBottom: 12 }}>
      {[
        { title: `基线 v${baseline}`, lines: oldLines, other: newSet, color: 'danger' as const },
        { title: candidateLabel, lines: newLines, other: oldSet, color: 'success' as const },
      ].map(({ title, lines, other, color }) => (
        <Col key={title} xs={24} md={12}>
          <Card size="small" title={title}>
            <div style={{ maxHeight: 330, overflow: 'auto', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>
              {lines.map((line, index) => (
                <div key={index}>
                  <Text type={other.has(line) ? undefined : color}>{line || ' '}</Text>
                </div>
              ))}
            </div>
          </Card>
        </Col>
      ))}
    </Row>
  );
}

function OptimizationEvaluation({ detail }: { detail: AiReviewEvalDetail }) {
  const { run, items } = detail;
  const context = detail.evaluationContext ?? run.evaluationContext ?? null;
  const decisionsByAnnotation = new Map(items.map((item) => [
    `${item.annotationId}:${item.ruleVersion}`, item.decision,
  ]));
  const comparisons = (context?.samples ?? []).map((sample) => {
    const expected = sample.expectedDecision === 'approve' ? 'PASS' : 'REJECT';
    const before = decisionsByAnnotation.get(`${sample.annotationId}:${run.baselineVersion}`);
    const after = decisionsByAnnotation.get(`${sample.annotationId}:${run.candidateVersion}`);
    const change = !before || !after || before === after ? '—'
      : after === expected ? '改正' : before === expected ? '退化' : '裁决变化';
    return { id: sample.sampleId ?? sample.annotationId ?? '', expected, before, after, change };
  }).filter((row) => row.change !== '—');

  return (
    <Space vertical style={{ width: '100%', marginBottom: 12 }}>
      <Progress percent={run.totalItems ? Math.floor(100 * run.completedItems / run.totalItems) : 0}
        status={run.status === 'failed' ? 'exception' : undefined} />
      <Text>已完成 {run.completedItems}/{run.totalItems}，失败 {run.failedItems}</Text>
      {run.errorSummary && <Alert type="error" showIcon message={run.errorSummary} />}
      {run.summary?.gold && (
        <GoldSummaryView gold={run.summary.gold} baselineVersion={run.baselineVersion}
          candidateVersion={run.candidateVersion} isBootstrap={false} context={context} />
      )}
      {comparisons.length > 0 && <Table
        size="small" rowKey="id" dataSource={comparisons} scroll={{ x: 450 }}
        pagination={{ pageSize: 8, showSizeChanger: false }}
        columns={[
          { title: '样本', dataIndex: 'id' },
          { title: '人工期望', dataIndex: 'expected', render: (value) => verdict[value] },
          { title: '基线', dataIndex: 'before', render: (value) => verdict[value] },
          { title: '候选', dataIndex: 'after', render: (value) => verdict[value] },
          { title: '变化', dataIndex: 'change', render: (value) =>
            <Tag color={value === '改正' ? 'success' : value === '退化' ? 'error' : 'default'}>{value}</Tag> },
        ]}
      />}
    </Space>
  );
}
