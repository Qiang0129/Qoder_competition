import { useCallback, useEffect, useRef, useState } from 'react';
import { EyeOutlined, ReloadOutlined } from '@ant-design/icons';
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Descriptions,
  Drawer,
  Empty,
  Segmented,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';

import { aiReviewApi } from '../../api/aiReview';
import { getApiErrorMessage } from '../../api/client';
import { ownerApi } from '../../api/owner';
import { AiReviewGoldLabelsEditor } from '../owner/components/AiReviewGoldLabelsEditor';
import type { OwnerTask } from '../../types/owner';
import type {
  AiReviewFeedbackSampleDetail,
  AiReviewFeedbackErrorType,
  AiReviewFeedbackRole,
  AiReviewFeedbackSampleList,
} from '../../types/aiReview';

/**
 * Owner 端 AI 预审「反馈样本」面板（AI 预审第5项人工反馈样本库前端）。
 *   - 列表：GET /api/ai-review/feedback-samples（任务/错误类型/用途筛选 + 分页）
 *   - 详情：GET /api/ai-review/feedback-samples/{id}（只读快照与 provenance）
 *   - 用途标记：POST /api/ai-review/feedback-samples/{id}/role（gold 不可回到 training）
 * 可变 JSON 字段（originalAnswer / correctedAnswer / fieldChanges /
 * inputSnapshot / aiResultSnapshot）统一按 unknown 处理，序列化后作为纯文本展示，
 * 不做任何 HTML 渲染。
 */

const { Text } = Typography;

const FEEDBACK_PAGE_SIZE = 10;

const errorTypeMeta: Record<AiReviewFeedbackErrorType, { label: string; color: string }> = {
  FALSE_REJECT: { label: '误拒', color: 'error' },
  FALSE_PASS: { label: '误放', color: 'warning' },
  FIELD_CORRECTION: { label: '字段修正', color: 'processing' },
  AGREEMENT: { label: '人机一致', color: 'success' },
  NO_AI_REFERENCE: { label: '无 AI 参考', color: 'default' },
  UNCLASSIFIED: { label: '未归类', color: 'default' },
};

const roleMeta: Record<AiReviewFeedbackRole, { label: string; color: string }> = {
  training: { label: '训练', color: 'processing' },
  gold: { label: '金标', color: 'gold' },
  excluded: { label: '排除', color: 'default' },
};

const ERROR_TYPE_OPTIONS: { label: string; value: AiReviewFeedbackErrorType }[] = (
  Object.keys(errorTypeMeta) as AiReviewFeedbackErrorType[]
).map((value) => ({ value, label: errorTypeMeta[value].label }));

const ROLE_OPTIONS: { label: string; value: AiReviewFeedbackRole }[] = (
  Object.keys(roleMeta) as AiReviewFeedbackRole[]
).map((value) => ({ value, label: roleMeta[value].label }));

function safeStringify(value: unknown): string {
  if (value === undefined || value === null) return '';
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2) ?? '';
  } catch {
    return String(value);
  }
}

function isRole(value: unknown): value is AiReviewFeedbackRole {
  return value === 'training' || value === 'gold' || value === 'excluded';
}

function renderErrorTypeTags(errorTypes: string[] | undefined) {
  if (!errorTypes || errorTypes.length === 0) {
    return <Text type="secondary">未归类</Text>;
  }
  return (
    <Space size={4} wrap>
      {errorTypes.map((type) => {
        const meta = errorTypeMeta[type as AiReviewFeedbackErrorType];
        return (
          <Tag key={type} color={meta?.color ?? 'default'}>
            {meta?.label ?? type}
          </Tag>
        );
      })}
    </Space>
  );
}

function renderRoleTag(role: string | undefined) {
  if (!isRole(role)) return <Text type="secondary">未标记</Text>;
  const meta = roleMeta[role];
  return <Tag color={meta.color}>{meta.label}</Tag>;
}

const humanDecisionMeta: Record<string, { label: string; color: string }> = {
  approve: { label: '通过', color: 'success' },
  return: { label: '退回', color: 'warning' },
  revise: { label: '修订', color: 'processing' },
};

function renderHumanDecision(decision: string | undefined) {
  const meta = decision ? humanDecisionMeta[decision] : undefined;
  return <Tag color={meta?.color ?? 'default'}>{meta?.label ?? decision ?? '未知'}</Tag>;
}

export function AiReviewFeedbackPanel() {
  const { message, modal } = AntdApp.useApp();

  const [tasks, setTasks] = useState<OwnerTask[]>([]);
  const [taskLoading, setTaskLoading] = useState(false);

  const [taskId, setTaskId] = useState<string>();
  const [errorType, setErrorType] = useState<AiReviewFeedbackErrorType>();
  const [role, setRole] = useState<AiReviewFeedbackRole>();

  const [samples, setSamples] = useState<AiReviewFeedbackSampleList[]>([]);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(FEEDBACK_PAGE_SIZE);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);

  const [detail, setDetail] = useState<AiReviewFeedbackSampleDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [roleUpdating, setRoleUpdating] = useState(false);
  // 手动刷新计数：用途变更成功后触发列表重载，使用最新筛选/分页而非旧闭包
  const [refreshCounter, setRefreshCounter] = useState(0);

  // 列表请求竞态防护：仅最后一次请求允许落地
  const listRequestIdRef = useRef(0);
  // 详情请求竞态防护：快速切换样本时丢弃过期响应
  const detailRequestIdRef = useRef(0);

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

  const loadSamples = useCallback(
    async (nextPage: number, nextPageSize: number) => {
      const requestId = ++listRequestIdRef.current;
      setLoading(true);
      try {
        const result = await aiReviewApi.listFeedbackSamples({
          taskId,
          errorType,
          role,
          page: nextPage,
          pageSize: nextPageSize,
        });
        if (requestId !== listRequestIdRef.current) return;
        setSamples(result.items);
        setTotal(result.total);
        setLoadError(null);
      } catch (error) {
        if (requestId !== listRequestIdRef.current) return;
        setSamples([]);
        setTotal(0);
        setLoadError(getApiErrorMessage(error, '反馈样本加载失败'));
      } finally {
        if (requestId === listRequestIdRef.current) setLoading(false);
      }
    },
    [taskId, errorType, role],
  );

  useEffect(() => {
    void loadSamples(page, pageSize);
  }, [loadSamples, page, pageSize, refreshCounter]);

  const openDetail = useCallback(async (sampleId: string) => {
    const requestId = ++detailRequestIdRef.current;
    setDetailLoading(true);
    setDetailError(null);
    setDetail(null);
    try {
      const result = await aiReviewApi.getFeedbackSample(sampleId);
      if (requestId !== detailRequestIdRef.current) return;
      setDetail(result);
    } catch (error) {
      if (requestId !== detailRequestIdRef.current) return;
      setDetailError(getApiErrorMessage(error, '样本详情加载失败'));
    } finally {
      if (requestId === detailRequestIdRef.current) setDetailLoading(false);
    }
  }, []);

  const closeDetail = () => {
    detailRequestIdRef.current += 1;
    setDetail(null);
    setDetailError(null);
    setDetailLoading(false);
  };

  const confirmRoleChange = (nextRole: AiReviewFeedbackRole) => {
    const current = detail;
    if (!current) return;
    if (current.datasetRole === nextRole) return;
    const currentRole = isRole(current.datasetRole) ? current.datasetRole : undefined;
    modal.confirm({
      title: '确认变更样本用途',
      content: (
        <Space direction="vertical" size={4}>
          <Text>
            样本 #{current.sampleId} 用途：
            {currentRole ? roleMeta[currentRole].label : '未标记'} → {roleMeta[nextRole].label}。
          </Text>
          {nextRole === 'gold' && (
            <Text type="warning">
              转为金标后用途将永久固定，不能再变更用途。
            </Text>
          )}
          {nextRole === 'excluded' && <Text type="secondary">该样本将不参与训练与评测。</Text>}
        </Space>
      ),
      okText: '确认变更',
      cancelText: '取消',
      onOk: async () => {
        const detailRequestId = detailRequestIdRef.current;
        setRoleUpdating(true);
        try {
          const updated = await aiReviewApi.updateFeedbackSampleRole(current.sampleId, nextRole);
          if (detailRequestId === detailRequestIdRef.current) {
            setDetail(updated);
          }
          message.success(`样本 #${current.sampleId} 用途已更新`);
          // 重新加载当前筛选/分页列表，避免旧用途页残留行与总数错误
          setRefreshCounter((counter) => counter + 1);
        } catch (error) {
          message.error(getApiErrorMessage(error, '样本用途更新失败'));
        } finally {
          setRoleUpdating(false);
        }
      },
    });
  };

  const columns: ColumnsType<AiReviewFeedbackSampleList> = [
    {
      title: '样本',
      dataIndex: 'sampleId',
      key: 'sampleId',
      width: 90,
      render: (id: string) => <Text code>#{id}</Text>,
    },
    {
      title: '任务',
      dataIndex: 'taskTitle',
      key: 'taskTitle',
      ellipsis: true,
      render: (title: string | undefined, row) => (
        <Space direction="vertical" size={0}>
          <Text strong ellipsis style={{ maxWidth: 220 }}>{title ?? '未知任务'}</Text>
          {row.itemId && <Text type="secondary" style={{ fontSize: 12 }}>题目 {row.itemId}</Text>}
        </Space>
      ),
    },
    {
      title: '人工裁决',
      dataIndex: 'humanDecision',
      key: 'humanDecision',
      width: 110,
      render: (decision: string | undefined) => renderHumanDecision(decision),
    },
    {
      title: 'AI 判断',
      key: 'ai',
      width: 120,
      render: (_, row) => (
        <Space direction="vertical" size={0}>
          <Text style={{ fontSize: 12 }}>{row.aiDecision ?? '无 AI 结果'}</Text>
          {row.aiTotalScore !== undefined && row.aiTotalScore !== null && (
            <Text type="secondary" style={{ fontSize: 12 }}>
              总分 {row.aiTotalScore}
            </Text>
          )}
        </Space>
      ),
    },
    {
      title: '错误类型',
      dataIndex: 'errorTypes',
      key: 'errorTypes',
      width: 150,
      render: (types: string[] | undefined) => renderErrorTypeTags(types),
    },
    {
      title: '用途',
      dataIndex: 'datasetRole',
      key: 'datasetRole',
      width: 90,
      render: (value: string | undefined) => renderRoleTag(value),
    },
    {
      title: '理由摘要',
      dataIndex: 'reasonSummary',
      key: 'reasonSummary',
      ellipsis: true,
      render: (reason: string | undefined) => reason || <Text type="secondary">—</Text>,
    },
    {
      title: '创建时间',
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 170,
      render: (value: string | undefined) =>
        value ? value : <Text type="secondary">—</Text>,
    },
    {
      title: '操作',
      key: 'actions',
      width: 90,
      render: (_, row) => (
        <Button
          type="link"
          size="small"
          icon={<EyeOutlined />}
          onClick={() => void openDetail(row.sampleId)}
        >
          详情
        </Button>
      ),
    },
  ];

  return (
    <Space direction="vertical" size={16} className="ai-review-feedback-panel" style={{ width: '100%' }}>
      <Card className="owner-toolbar ai-review-feedback-toolbar">
        <Space size={12} wrap className="ai-review-feedback-toolbar-inner">
          <Select
            className="ai-review-feedback-task-select"
            style={{ minWidth: 220 }}
            placeholder="筛选任务"
            showSearch
            allowClear
            optionFilterProp="label"
            loading={taskLoading}
            value={taskId}
            onChange={(value) => {
              setPage(1);
              setTaskId(value);
            }}
            options={tasks.map((task) => ({
              value: task.taskId,
              label: `${task.title}（ID: ${task.taskId}）`,
            }))}
            notFoundContent="暂无任务"
          />
          <Select
            className="ai-review-feedback-error-select"
            style={{ minWidth: 140 }}
            placeholder="错误类型"
            allowClear
            value={errorType}
            onChange={(value) => {
              setPage(1);
              setErrorType(value);
            }}
            options={ERROR_TYPE_OPTIONS}
          />
          <Select
            className="ai-review-feedback-role-select"
            style={{ minWidth: 120 }}
            placeholder="用途"
            allowClear
            value={role}
            onChange={(value) => {
              setPage(1);
              setRole(value);
            }}
            options={ROLE_OPTIONS}
          />
          <Button
            className="ai-review-feedback-refresh"
            icon={<ReloadOutlined />}
            onClick={() => setRefreshCounter((counter) => counter + 1)}
          >
            刷新
          </Button>
        </Space>
      </Card>

      {loadError && (
        <Alert
          type="error"
          showIcon
          message="反馈样本加载失败"
          description={loadError}
          action={
            <Button size="small" onClick={() => setRefreshCounter((counter) => counter + 1)}>
              重试
            </Button>
          }
        />
      )}

      <Card className="owner-table-card ai-review-feedback-table-card" loading={loading && samples.length === 0}>
        <Table<AiReviewFeedbackSampleList>
          rowKey="sampleId"
          columns={columns}
          dataSource={samples}
          locale={{
            emptyText: loadError ? <Empty description="加载失败，暂无样本数据" /> : <Empty description="暂无反馈样本" />,
          }}
          pagination={{
            current: page,
            pageSize,
            total,
            showSizeChanger: true,
            showTotal: (count) => `共 ${count} 条样本`,
            pageSizeOptions: ['10', '20', '50'],
            onChange: (nextPage, nextPageSize) => {
              setPage(nextPage);
              setPageSize(nextPageSize);
            },
          }}
        />
      </Card>

      <Drawer
        className="ai-review-feedback-drawer"
        title={detail ? `反馈样本 #${detail.sampleId}` : '反馈样本详情'}
        width="min(640px, 100vw)"
        open={detailLoading || detail !== null || detailError !== null}
        onClose={closeDetail}
        destroyOnClose
      >
        {detailError ? (
          <Alert type="error" showIcon message="样本详情加载失败" description={detailError} />
        ) : detailLoading ? (
          <Empty description="加载中…" />
        ) : detail ? (
          <Space direction="vertical" size={16} style={{ width: '100%' }}>
            {isRole(detail.datasetRole) && detail.datasetRole === 'gold' ? null : (
              <Segmented
                value={isRole(detail.datasetRole) ? detail.datasetRole : undefined}
                options={ROLE_OPTIONS}
                onChange={(value) => confirmRoleChange(value as AiReviewFeedbackRole)}
                disabled={roleUpdating}
              />
            )}
            <Alert
              type="info"
              showIcon
              message="样本内容为只读快照，仅用途标记可变更。"
            />

            <Descriptions
              column={1}
              size="small"
              bordered
              items={[
                { key: 'task', label: '任务', children: `${detail.taskTitle ?? '未知任务'}（ID: ${detail.taskId ?? '—'}）` },
                { key: 'item', label: '题目', children: detail.itemId ?? '—' },
                { key: 'round', label: '审核轮次', children: detail.roundNo !== undefined && detail.roundNo !== null ? `第 ${detail.roundNo} 轮` : '—' },
                { key: 'decision', label: '人工裁决', children: renderHumanDecision(detail.humanDecision) },
                { key: 'errorTypes', label: '错误类型', children: renderErrorTypeTags(detail.errorTypes) },
                {
                  key: 'role',
                  label: '用途',
                  children: isRole(detail.datasetRole) && detail.datasetRole === 'gold'
                    ? <Tag color="gold">金标（用途固定）</Tag>
                    : renderRoleTag(detail.datasetRole),
                },
                { key: 'people', label: '人员', children: `标注：${detail.labelerName ?? '—'} / 审核：${detail.reviewerName ?? '—'}` },
                { key: 'createdAt', label: '创建时间', children: detail.createdAt || '—' },
              ]}
            />

            <Card size="small" title="人工理由">
              <Text style={{ whiteSpace: 'pre-wrap' }}>{detail.reason?.trim() || '（未填写理由）'}</Text>
            </Card>

            <Card size="small" title="修改前答案">
              <Text code style={{ whiteSpace: 'pre-wrap', display: 'block' }}>
                {safeStringify(detail.originalAnswer) || '（无数据）'}
              </Text>
            </Card>

            <Card size="small" title="修改后答案">
              <Text code style={{ whiteSpace: 'pre-wrap', display: 'block' }}>
                {safeStringify(detail.correctedAnswer) || '（无数据）'}
              </Text>
            </Card>

            <Card size="small" title="字段变化">
              <Text code style={{ whiteSpace: 'pre-wrap', display: 'block' }}>
                {safeStringify(detail.fieldChanges) || '（无数据）'}
              </Text>
            </Card>

            <Card size="small" title="冻结 AI 判断">
              <Text code style={{ whiteSpace: 'pre-wrap', display: 'block' }}>
                {safeStringify(detail.aiResultSnapshot) || '（无 AI 结果）'}
              </Text>
            </Card>

            <Card size="small" title="输入快照">
              <Text code style={{ whiteSpace: 'pre-wrap', display: 'block' }}>
                {safeStringify(detail.inputSnapshot) || '（无数据）'}
              </Text>
            </Card>

            <Descriptions
              column={1}
              size="small"
              title="Provenance"
              items={[
                { key: 'rule', label: '规则', children: `${detail.ruleName ?? '—'}（v${detail.ruleVersion ?? '—'}，ID: ${detail.ruleId ?? '—'}）` },
                { key: 'source', label: '来源作业', children: detail.sourceJobId ?? '—' },
                { key: 'inputSource', label: '输入来源', children: detail.inputSource ?? '—' },
                {
                  key: 'ids',
                  label: '关联记录',
                  children: `审核：${detail.humanReviewId ?? '—'} / 标注：${detail.annotationId ?? '—'} / 分配：${detail.assignmentId ?? '—'}`,
                },
              ]}
            />

            {isRole(detail.datasetRole) && detail.datasetRole === 'gold' ? (
              <AiReviewGoldLabelsEditor key={detail.sampleId} sampleId={detail.sampleId} />
            ) : (
              <Alert
                type="info"
                showIcon
                message="金标标签编辑"
                description="该样本当前未标记为金标（gold）。如需编辑金标答案，请先在上方将用途改为「金标」；金标标签仅用于 gold 评测，不会覆盖样本的原始监督答案。"
              />
            )}
          </Space>
        ) : (
          <Empty description="暂无样本数据" />
        )}
      </Drawer>
    </Space>
  );
}
