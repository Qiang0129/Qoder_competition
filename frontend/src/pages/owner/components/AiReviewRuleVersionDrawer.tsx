import { useCallback, useEffect, useRef, useState } from 'react';
import {
  App as AntdApp,
  Alert,
  Button,
  Card,
  Col,
  Drawer,
  Input,
  Modal,
  Row,
  Space,
  Table,
  Tabs,
  Tag,
  Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { SendOutlined } from '@ant-design/icons';

import { aiReviewApi } from '../../../api/aiReview';
import { ApiError, getApiErrorMessage } from '../../../api/client';
import type {
  AiReviewEvalRun,
  AiReviewRule,
  AiReviewRuleStatus,
  AiReviewRuleVersionDetail,
  AiReviewRuleVersionSummary,
} from '../../../types/aiReview';
import { RuleEvaluationPanel } from './AiReviewRuleEvaluationPanel';

const { Text } = Typography;

/** 从 409 响应里取出发布门禁的安全拒绝原因（字符串数组）。 */
export function getPublishInvalidItems(error: unknown): string[] {
  if (!(error instanceof ApiError)) return [];
  if (!error.payload || typeof error.payload !== 'object') return [];
  const invalidItems = (error.payload as { invalidItems?: unknown }).invalidItems;
  if (!Array.isArray(invalidItems)) return [];
  return invalidItems.filter(
    (item): item is string => typeof item === 'string' && item.trim().length > 0,
  );
}

/** 版本历史抽屉：版本对比、复制为候选、金标评测与发布当前候选。 */
export function RuleVersionDrawer({
  rule,
  onClose,
  onChanged,
}: {
  rule: AiReviewRule | null;
  onClose: () => void;
  onChanged: () => Promise<void> | void;
}) {
  const { message, modal } = AntdApp.useApp();
  const [versions, setVersions] = useState<AiReviewRuleVersionSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [selected, setSelected] = useState<AiReviewRuleVersionDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [copying, setCopying] = useState<number | null>(null);
  const [activeTab, setActiveTab] = useState<'history' | 'evaluation'>('history');
  const [latestGoldRun, setLatestGoldRun] = useState<AiReviewEvalRun | null>(null);
  const [publishOpen, setPublishOpen] = useState(false);
  const [publishRunId, setPublishRunId] = useState('');
  const [publishSubmitting, setPublishSubmitting] = useState(false);
  const [publishError, setPublishError] = useState<string | null>(null);
  const [publishRejectReasons, setPublishRejectReasons] = useState<string[]>([]);
  const activeRuleIdRef = useRef<string | null>(null);

  const loadVersions = useCallback(
    async (ruleId: string) => {
      setLoading(true);
      try {
        const next = await aiReviewApi.listRuleVersions(ruleId);
        if (activeRuleIdRef.current !== ruleId) return;
        setVersions(next);
      } catch (error) {
        if (activeRuleIdRef.current !== ruleId) return;
        message.error(getApiErrorMessage(error, '加载规则版本失败'));
        setVersions([]);
      } finally {
        if (activeRuleIdRef.current === ruleId) setLoading(false);
      }
    },
    [message],
  );

  useEffect(() => {
    activeRuleIdRef.current = rule?.ruleId ?? null;
    setSelected(null);
    setDetailLoading(false);
    setCopying(null);
    setPublishSubmitting(false);
    setActiveTab('history');
    setLatestGoldRun(null);
    setPublishOpen(false);
    setPublishRunId('');
    setPublishError(null);
    setPublishRejectReasons([]);
    if (rule) {
      void loadVersions(rule.ruleId);
    } else {
      setLoading(false);
      setVersions([]);
    }
  }, [loadVersions, rule]);

  async function compare(version: number) {
    if (!rule) return;
    const ruleId = rule.ruleId;
    setDetailLoading(true);
    try {
      const detail = await aiReviewApi.getRuleVersion(ruleId, version);
      if (activeRuleIdRef.current !== ruleId) return;
      setSelected(detail);
    } catch (error) {
      if (activeRuleIdRef.current !== ruleId) return;
      message.error(getApiErrorMessage(error, '加载版本详情失败'));
    } finally {
      if (activeRuleIdRef.current === ruleId) setDetailLoading(false);
    }
  }

  function copyAsCandidate(version: number) {
    if (!rule) return;
    const ruleId = rule.ruleId;
    modal.confirm({
      title: `复制 v${version} 为候选草稿?`,
      content:
        '会以该版本内容生成一个新的候选草稿版本，不会修改历史版本，也不会立刻切回生产版本。复制后仍须完成 gold 评测并通过发布门禁。',
      okText: '复制为候选',
      onOk: async () => {
        setCopying(version);
        try {
          await aiReviewApi.rollbackRule(ruleId, version, '从版本历史复制为候选');
          if (activeRuleIdRef.current !== ruleId) return;
          message.success(`已复制 v${version} 为候选草稿，仍需 gold 评测后发布`);
          await loadVersions(ruleId);
          await onChanged();
        } catch (error) {
          if (activeRuleIdRef.current !== ruleId) return;
          message.error(getApiErrorMessage(error, '复制为候选失败'));
        } finally {
          if (activeRuleIdRef.current === ruleId) setCopying(null);
        }
      },
    });
  }

  function openPublish() {
    setPublishError(null);
    setPublishRejectReasons([]);
    setPublishRunId(latestGoldRun?.runId ?? '');
    setPublishOpen(true);
  }

  async function submitPublish() {
    if (!rule) return;
    const ruleId = rule.ruleId;
    const runId = publishRunId.trim();
    if (!runId) {
      setPublishError('请输入已完成的金标评估 run ID');
      return;
    }
    setPublishSubmitting(true);
    setPublishError(null);
    setPublishRejectReasons([]);
    try {
      await aiReviewApi.publishRule(ruleId, {
        evaluationRunId: runId,
        expectedVersion: rule.version,
      });
      if (activeRuleIdRef.current !== ruleId) return;
      message.success(`已发布当前候选 v${rule.version}`);
      setPublishOpen(false);
      await loadVersions(ruleId);
      await onChanged();
    } catch (error) {
      if (activeRuleIdRef.current !== ruleId) return;
      const text = getApiErrorMessage(error, '发布失败');
      setPublishError(text);
      setPublishRejectReasons(getPublishInvalidItems(error));
      message.error(text);
    } finally {
      if (activeRuleIdRef.current === ruleId) setPublishSubmitting(false);
    }
  }

  const columns: ColumnsType<AiReviewRuleVersionSummary> = [
    {
      title: '版本',
      dataIndex: 'version',
      width: 90,
      render: (version: number, record) => (
        <Space direction="vertical" size={0}>
          <Text strong>v{version}</Text>
          {rule?.version === version && <Tag color="processing">草稿</Tag>}
          {rule?.publishedVersion != null && rule.publishedVersion === version && (
            <Tag color="success">已发布</Tag>
          )}
        </Space>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 80,
      render: (status: AiReviewRuleStatus) => (
        <Tag color={status === 'enabled' ? 'success' : 'default'}>
          {status === 'enabled' ? '启用' : '停用'}
        </Tag>
      ),
    },
    {
      title: '变更人',
      dataIndex: 'changedBy',
      width: 110,
      render: (value?: string) => <Text type="secondary">{value || '-'}</Text>,
    },
    {
      title: '时间',
      dataIndex: 'createdAt',
      width: 150,
      render: (value: string) => <Text type="secondary" style={{ fontSize: 12 }}>{value}</Text>,
    },
    {
      title: '说明',
      dataIndex: 'changeReason',
      ellipsis: true,
      render: (value?: string) => <Text type="secondary">{value || '-'}</Text>,
    },
    {
      title: '操作',
      width: 170,
      render: (_, record) => (
        <Space size={4} wrap>
          <Button
            size="small"
            loading={detailLoading && selected?.version === record.version}
            onClick={() => void compare(record.version)}
          >
            对比当前
          </Button>
          <Button
            size="small"
            loading={copying === record.version}
            disabled={rule?.version === record.version}
            onClick={() => copyAsCandidate(record.version)}
          >
            复制为候选
          </Button>
        </Space>
      ),
    },
  ];

  return (
    <>
      <Drawer
        title={rule ? `版本历史 · ${rule.name}` : '版本历史'}
        open={rule !== null}
        onClose={onClose}
        width="min(920px, 100vw)"
        extra={
          rule ? (
            <Button type="primary" icon={<SendOutlined />} onClick={openPublish}>
              发布当前候选
            </Button>
          ) : null
        }
        footer={<div style={{ textAlign: 'right' }}><Button onClick={onClose}>关闭</Button></div>}
      >
        <Tabs
          activeKey={activeTab}
          onChange={(key) => setActiveTab(key as 'history' | 'evaluation')}
          items={[
            {
              key: 'history',
              label: '版本历史',
              children: (
                <Space direction="vertical" size="middle" style={{ width: '100%' }}>
                  {rule && (
                    <Space size={4} wrap>
                      <Tag color="processing">草稿 v{rule.version}</Tag>
                      {rule.publishedVersion != null ? (
                        <Tag color="success">已发布 v{rule.publishedVersion}</Tag>
                      ) : (
                        <Tag>未发布</Tag>
                      )}
                      {rule.hasUnpublishedChanges ? <Tag color="gold">未发布变化</Tag> : null}
                    </Space>
                  )}
                  <Alert
                    type="info"
                    showIcon
                    message="每次保存或启停规则都会生成一个不可变版本；「复制为候选」生成新草稿版本，不会立刻切回生产，仍需 gold 评测后发布。"
                  />
                  <Table<AiReviewRuleVersionSummary>
                    rowKey="version"
                    size="small"
                    loading={loading}
                    columns={columns}
                    dataSource={versions}
                    scroll={{ x: 'max-content' }}
                    pagination={false}
                  />
                  {selected && rule && (
                    <RuleVersionDiff
                      selected={selected}
                      current={rule}
                      loading={detailLoading}
                    />
                  )}
                </Space>
              ),
            },
            {
              key: 'evaluation',
              label: '版本评估',
              children: rule ? (
                <RuleEvaluationPanel
                  rule={rule}
                  versions={versions}
                  onLatestGoldRunChange={setLatestGoldRun}
                />
              ) : null,
            },
          ]}
        />
      </Drawer>

      <Modal
        title={`发布当前候选 · ${rule?.name ?? ''}`}
        open={publishOpen}
        onCancel={() => setPublishOpen(false)}
        onOk={() => void submitPublish()}
        okText="发布"
        confirmLoading={publishSubmitting}
        okButtonProps={{ disabled: !rule }}
        destroyOnClose
      >
        <Space direction="vertical" size="middle" style={{ width: '100%' }}>
          <Alert
            type="info"
            showIcon
            message={`候选必须为当前草稿 v${rule?.version ?? '-'}，发布使用 expectedVersion=${rule?.version ?? '-'}。`}
            description="已发布的生产版本不会因后续编辑草稿而改变；发布门禁由后端校验，前端不做达标假判。"
          />
          <div>
            <Text type="secondary">已完成的金标评估 run ID</Text>
            <Space.Compact style={{ width: '100%', marginTop: 4 }}>
              <Input
                placeholder="例如 42"
                value={publishRunId}
                onChange={(event) => setPublishRunId(event.target.value)}
              />
              <Button
                disabled={!latestGoldRun}
                onClick={() => setPublishRunId(latestGoldRun?.runId ?? '')}
              >
                复用最新评估
              </Button>
            </Space.Compact>
          </div>
          {latestGoldRun ? (
            <Alert
              type="success"
              showIcon
              message={
                <Space size={4} wrap>
                  <Text>最近完成金标评估</Text>
                  <Tag color="gold">gold</Tag>
                  <Text code>{latestGoldRun.runId}</Text>
                  <Text type="secondary">v{latestGoldRun.baselineVersion} → v{latestGoldRun.candidateVersion}</Text>
                </Space>
              }
            />
          ) : (
            <Text type="secondary">暂无最近完成的金标评估，可手动输入 run ID。</Text>
          )}
          {publishRejectReasons.length > 0 ? (
            <Alert
              type="error"
              showIcon
              message={publishError || '发布门禁未通过'}
              description={
                <ul style={{ margin: 0, paddingLeft: 20 }}>
                  {publishRejectReasons.map((reason) => (
                    <li key={reason}>
                      <Text>{reason}</Text>
                    </li>
                  ))}
                </ul>
              }
            />
          ) : publishError ? (
            <Alert type="error" showIcon message={publishError} />
          ) : null}
        </Space>
      </Modal>
    </>
  );
}

function RuleVersionDiff({
  selected,
  current,
  loading,
}: {
  selected: AiReviewRuleVersionDetail;
  current: AiReviewRule;
  loading: boolean;
}) {
  const promptChanged = selected.promptTemplate !== current.promptTemplate;
  const dimensionsChanged =
    JSON.stringify(selected.dimensions) !== JSON.stringify(current.dimensions);
  const thresholdChanged =
    selected.passThreshold !== current.passThreshold
    || selected.needHumanThreshold !== current.needHumanThreshold;
  const retryChanged =
    selected.maxRetry !== current.maxRetry
    || selected.retryBackoffSec !== current.retryBackoffSec;

  return (
    <Card
      size="small"
      title={`v${selected.version} 与当前 v${current.version}`}
      loading={loading}
      extra={
        <Space size={4} wrap>
          <Tag color={promptChanged ? 'warning' : 'default'}>
            Prompt {promptChanged ? '有变化' : '无变化'}
          </Tag>
          <Tag color={dimensionsChanged ? 'warning' : 'default'}>
            维度 {dimensionsChanged ? '有变化' : '无变化'}
          </Tag>
          <Tag color={thresholdChanged || retryChanged ? 'warning' : 'default'}>
            阈值/重试 {thresholdChanged || retryChanged ? '有变化' : '无变化'}
          </Tag>
        </Space>
      }
    >
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Row gutter={12}>
          <Col xs={24} md={12}>
            <Text strong>历史 v{selected.version}</Text>
            <Input.TextArea
              readOnly
              value={selected.promptTemplate}
              autoSize={{ minRows: 4, maxRows: 10 }}
              style={{ marginTop: 6 }}
            />
          </Col>
          <Col xs={24} md={12}>
            <Text strong>当前 v{current.version}</Text>
            <Input.TextArea
              readOnly
              value={current.promptTemplate}
              autoSize={{ minRows: 4, maxRows: 10 }}
              style={{ marginTop: 6 }}
            />
          </Col>
        </Row>

        <Row gutter={12}>
          <Col xs={24} md={12}>
            <Text strong>历史维度</Text>
            <pre style={{ whiteSpace: 'pre-wrap', fontSize: 12 }}>
              {JSON.stringify(selected.dimensions, null, 2)}
            </pre>
          </Col>
          <Col xs={24} md={12}>
            <Text strong>当前维度</Text>
            <pre style={{ whiteSpace: 'pre-wrap', fontSize: 12 }}>
              {JSON.stringify(current.dimensions, null, 2)}
            </pre>
          </Col>
        </Row>

        <Space direction="vertical" size={4}>
          <Text>
            阈值：PASS ≥ {selected.passThreshold} / NEED_HUMAN ≥ {selected.needHumanThreshold}
            {'  '}→{'  '}
            PASS ≥ {current.passThreshold} / NEED_HUMAN ≥ {current.needHumanThreshold}
          </Text>
          <Text>
            重试：{selected.maxRetry} 次 / {selected.retryBackoffSec}s
            {'  '}→{'  '}
            {current.maxRetry} 次 / {current.retryBackoffSec}s
          </Text>
          <Text type="secondary">
            变更人 {selected.changedBy || '-'} · {selected.createdAt}
            {selected.changeReason ? ` · ${selected.changeReason}` : ''}
          </Text>
        </Space>
      </Space>
    </Card>
  );
}

export default RuleVersionDrawer;
