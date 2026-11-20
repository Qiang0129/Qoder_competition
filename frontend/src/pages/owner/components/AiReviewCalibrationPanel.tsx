import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ReloadOutlined } from '@ant-design/icons';
import {
  App as AntdApp,
  Alert,
  Button,
  Card,
  Collapse,
  Col,
  Empty,
  InputNumber,
  Row,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import type { FormInstance } from 'antd';

import { aiReviewApi } from '../../../api/aiReview';
import { getApiErrorMessage } from '../../../api/client';
import { ownerApi } from '../../../api/owner';
import type { OwnerTask } from '../../../types/owner';
import type {
  AiReviewCalibrationConstraints,
  AiReviewCalibrationPoint,
  AiReviewCalibrationResult,
  AiReviewDimension,
  AiReviewRule,
  AiReviewRuleVersionSummary,
} from '../../../types/aiReview';

const { Text } = Typography;

interface AiReviewCalibrationPanelProps {
  /** 当前正在编辑的已保存规则（仅编辑态可用，创建态不挂载本面板）。 */
  rule: AiReviewRule;
  /** 复用规则编辑抽屉的同一份表单，仅回填阈值与同维度 key 的权重。 */
  form: FormInstance;
}

interface CalibrationRow {
  key: string;
  kind: 'baseline' | 'candidate' | 'recommendation';
  label: string;
  point: AiReviewCalibrationPoint;
}

const kindColor: Record<CalibrationRow['kind'], string> = {
  baseline: 'default',
  candidate: 'blue',
  recommendation: 'success',
};

function formatRate(value: number | null | undefined) {
  return value == null ? '-' : `${(value * 100).toFixed(2)}%`;
}

function formatThreshold(value: number | null | undefined) {
  return value == null ? '-' : String(value);
}

function formatWeight(value: number) {
  return Number.isFinite(value) ? value.toFixed(2) : String(value);
}

function constraintIssues(
  point: AiReviewCalibrationPoint,
  constraints: AiReviewCalibrationConstraints,
) {
  const issues: string[] = [];
  if (
    point.metrics?.falseRejectRate != null
    && point.metrics.falseRejectRate > constraints.maxFalseRejectRate
  ) {
    issues.push('误杀率超标');
  }
  if (point.metrics?.coverage != null && point.metrics.coverage < constraints.minCoverage) {
    issues.push('覆盖率不足');
  }
  return issues;
}

/**
 * 固定金标阈值校准面板。
 * 挂在规则编辑抽屉内、现有表单与“保存修改”按钮之间，只做离线计算：
 *   - 请求 POST /api/ai-review/rules/{ruleId}/calibration，不写后端、不启用规则；
 *   - “填入草稿”只回填当前表单已有的阈值和同维度 key 的权重，仍需用户手动保存。
 */
export default function AiReviewCalibrationPanel({ rule, form }: AiReviewCalibrationPanelProps) {
  return (
    <Collapse
      size="small"
      destroyInactivePanel
      items={[
        {
          key: 'calibration',
          label: '金标阈值校准',
          children: <CalibrationBody key={rule.ruleId} rule={rule} form={form} />,
        },
      ]}
    />
  );
}

function CalibrationBody({ rule, form }: AiReviewCalibrationPanelProps) {
  const { message } = AntdApp.useApp();
  const requestSeqRef = useRef(0);
  const loadSeqRef = useRef(0);
  const [tasks, setTasks] = useState<OwnerTask[]>([]);
  const [taskLoading, setTaskLoading] = useState(false);
  const [versions, setVersions] = useState<AiReviewRuleVersionSummary[]>([]);
  const [versionLoading, setVersionLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);

  const [taskId, setTaskId] = useState<string>(rule.scopeTaskId ?? '');
  const [version, setVersion] = useState<number>(rule.version);
  const [maxFalseRejectRate, setMaxFalseRejectRate] = useState(0.05);
  const [minCoverage, setMinCoverage] = useState(0.5);
  const [thresholdStep, setThresholdStep] = useState(5);

  const [running, setRunning] = useState(false);
  const [result, setResult] = useState<AiReviewCalibrationResult | null>(null);
  const [requestError, setRequestError] = useState<string | null>(null);

  const currentVersionSummary = useMemo<AiReviewRuleVersionSummary>(
    () => ({
      version: rule.version,
      name: rule.name,
      status: rule.status,
      createdAt: rule.updatedAt,
    }),
    [rule.version, rule.name, rule.status, rule.updatedAt],
  );

  const loadReference = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoadError(null);
    setTaskLoading(true);
    setVersionLoading(true);

    const [taskResult, versionResult] = await Promise.allSettled([
      ownerApi.listTasks(),
      aiReviewApi.listRuleVersions(rule.ruleId),
    ]);

    if (seq !== loadSeqRef.current) return;

    if (taskResult.status === 'fulfilled') {
      setTasks(taskResult.value.items ?? []);
    } else {
      setLoadError((prev) => {
        const next = getApiErrorMessage(taskResult.reason, '任务列表加载失败');
        return prev ? `${prev}; ${next}` : next;
      });
    }

    if (versionResult.status === 'fulfilled') {
      setVersions(
        versionResult.value.length > 0 ? versionResult.value : [currentVersionSummary],
      );
    } else {
      setVersions([currentVersionSummary]);
      setLoadError((prev) => {
        const next = getApiErrorMessage(versionResult.reason, '版本列表加载失败');
        return prev ? `${prev}; ${next}` : next;
      });
    }

    setTaskLoading(false);
    setVersionLoading(false);
  }, [rule.ruleId, currentVersionSummary]);

  useEffect(() => {
    void loadReference();
    return () => {
      loadSeqRef.current += 1;
    };
  }, [loadReference]);

  // 任何查询条件变化后，旧结论不再对应当前查询：递增序号使在途请求失效，并清空结果与运行状态。
  useEffect(() => {
    requestSeqRef.current += 1;
    setResult(null);
    setRequestError(null);
    setRunning(false);
  }, [rule.ruleId, taskId, version, maxFalseRejectRate, minCoverage, thresholdStep]);

  const versionOptions = useMemo(() => {
    const hasCurrent = versions.some((item) => item.version === rule.version);
    const merged = hasCurrent ? versions : [currentVersionSummary, ...versions];
    return merged.map((item) => ({
      value: item.version,
      label: `v${item.version} · ${item.changeReason || item.status}`,
    }));
  }, [versions, currentVersionSummary, rule.version]);

  async function runCalibration() {
    const nextTaskId = taskId.trim();
    if (!nextTaskId) {
      message.warning('请先选择校准任务');
      return;
    }
    if (!version) {
      message.warning('请选择已保存的规则版本');
      return;
    }
    if (maxFalseRejectRate < 0 || maxFalseRejectRate > 1) {
      message.warning('误杀率上限需在 [0, 1] 范围内');
      return;
    }
    if (minCoverage <= 0 || minCoverage > 1) {
      message.warning('最低覆盖率需在 (0, 1] 范围内');
      return;
    }
    if (!Number.isInteger(thresholdStep) || thresholdStep < 1 || thresholdStep > 10) {
      message.warning('阈值步长需为 1 到 10 的整数');
      return;
    }

    const seq = ++requestSeqRef.current;
    setRunning(true);
    setRequestError(null);
    setResult(null);
    try {
      const response = await aiReviewApi.calibrateRule(rule.ruleId, {
        taskId: nextTaskId,
        version,
        maxFalseRejectRate,
        minCoverage,
        thresholdStep,
      });
      if (seq !== requestSeqRef.current) return;
      setResult(response);
    } catch (error) {
      if (seq !== requestSeqRef.current) return;
      setRequestError(getApiErrorMessage(error, '阈值校准失败'));
    } finally {
      if (seq === requestSeqRef.current) {
        setRunning(false);
      }
    }
  }

  function fillDraft(point: AiReviewCalibrationPoint) {
    if (point.passThreshold == null || point.needHumanThreshold == null) {
      message.warning('该候选缺少阈值数据，无法回填草稿');
      return;
    }

    const currentDimensions = (form.getFieldValue('dimensions') ?? []) as AiReviewDimension[];
    const currentKeys = currentDimensions.map((dimension) => dimension.key).sort();
    const candidateKeys = Object.keys(point.weights ?? {}).sort();
    const dimensionSetMatches =
      currentKeys.length === candidateKeys.length
      && currentKeys.every((key, index) => key === candidateKeys[index]);

    if (!dimensionSetMatches) {
      const missing = candidateKeys.filter((key) => !currentKeys.includes(key));
      const extra = currentKeys.filter((key) => !candidateKeys.includes(key));
      const details = [
        missing.length > 0 ? `候选多出：${missing.join('、')}` : '',
        extra.length > 0 ? `表单多出：${extra.join('、')}` : '',
      ]
        .filter(Boolean)
        .join('；');
      message.warning(`当前表单维度集合与候选不一致，未回填。${details}`);
      return;
    }

    form.setFieldsValue({
      passThreshold: point.passThreshold,
      needHumanThreshold: point.needHumanThreshold,
      dimensions: currentDimensions.map((dimension) => ({
        ...dimension,
        weight:
          typeof point.weights?.[dimension.key] === 'number'
            ? (point.weights?.[dimension.key] as number)
            : dimension.weight,
      })),
    });
    message.success('已填入草稿：阈值与同维度权重已更新，请确认后保存');
  }

  const rows = useMemo<CalibrationRow[]>(() => {
    if (!result) return [];
    const next: CalibrationRow[] = [];
    if (result.baseline) {
      next.push({ key: 'baseline', kind: 'baseline', label: '基线', point: result.baseline });
    }
    result.candidates.slice(0, 10).forEach((point, index) => {
      next.push({
        key: `candidate-${index}`,
        kind: 'candidate',
        label: `候选 ${index + 1}`,
        point,
      });
    });
    if (result.recommendation) {
      next.push({
        key: 'recommendation',
        kind: 'recommendation',
        label: '推荐',
        point: result.recommendation,
      });
    }
    return next;
  }, [result]);

  const effectiveConstraints: AiReviewCalibrationConstraints =
    result?.constraints ?? {
      maxFalseRejectRate,
      minCoverage,
      thresholdStep,
    };

  const columns: ColumnsType<CalibrationRow> = [
    {
      title: '类型',
      dataIndex: 'label',
      width: 90,
      render: (label: string, row) => <Tag color={kindColor[row.kind]}>{label}</Tag>,
    },
    {
      title: '维度权重',
      width: 260,
      render: (_, row) => (
        <Space size={4} wrap>
          {Object.entries(row.point.weights ?? {}).map(([key, weight]) => (
            <Tag key={key} style={{ marginInlineEnd: 0 }}>
              {key}: {typeof weight === 'number' ? formatWeight(weight) : '-'}
            </Tag>
          ))}
        </Space>
      ),
    },
    {
      title: 'PASS 阈值',
      width: 100,
      render: (_, row) => <Text strong>{formatThreshold(row.point.passThreshold)}</Text>,
    },
    {
      title: 'NEED_HUMAN 阈值',
      width: 150,
      render: (_, row) => <Text>{formatThreshold(row.point.needHumanThreshold)}</Text>,
    },
    {
      title: '误杀率',
      width: 90,
      render: (_, row) => formatRate(row.point.metrics?.falseRejectRate),
    },
    {
      title: '误通过率',
      width: 90,
      render: (_, row) => formatRate(row.point.metrics?.falsePassRate),
    },
    {
      title: '严格一致率',
      width: 100,
      render: (_, row) => formatRate(row.point.metrics?.strictAgreementRate),
    },
    {
      title: '需人工率',
      width: 90,
      render: (_, row) => formatRate(row.point.metrics?.needHumanRate),
    },
    {
      title: '覆盖率',
      width: 90,
      render: (_, row) => formatRate(row.point.metrics?.coverage),
    },
    {
      title: '约束',
      width: 130,
      render: (_, row) => {
        if (row.kind === 'baseline') return <Text type="secondary">-</Text>;
        const issues = constraintIssues(row.point, effectiveConstraints);
        if (row.point.passThreshold == null || row.point.needHumanThreshold == null) {
          issues.push('阈值缺失');
        }
        return issues.length > 0 ? (
          <Tag color="error">{issues.join('、')}</Tag>
        ) : (
          <Tag color="success">满足约束</Tag>
        );
      },
    },
    {
      title: '操作',
      width: 100,
      render: (_, row) =>
        row.kind === 'baseline' ? (
          <Text type="secondary">-</Text>
        ) : (
          <Button size="small" onClick={() => fillDraft(row.point)}>
            填入草稿
          </Button>
        ),
    },
  ];

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Alert
        type="info"
        showIcon
        message="只读离线校准：结果不写入后端、不启用规则、不消耗模型调用，仅回填草稿，保存后仍需独立评测并发布。"
      />

      <Row gutter={[12, 12]}>
        <Col xs={24} md={12}>
          <Text type="secondary">校准任务</Text>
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
        <Col xs={24} md={12}>
          <Text type="secondary">已保存规则版本</Text>
          <Select
            style={{ width: '100%', marginTop: 4 }}
            loading={versionLoading}
            value={version}
            onChange={setVersion}
            options={versionOptions}
            notFoundContent="暂无版本"
          />
        </Col>
      </Row>

      <Row gutter={[12, 12]}>
        <Col xs={24} md={8}>
          <Text type="secondary">误杀率上限 [0,1]</Text>
          <InputNumber
            style={{ width: '100%', marginTop: 4 }}
            min={0}
            max={1}
            step={0.01}
            value={maxFalseRejectRate}
            onChange={(value) => setMaxFalseRejectRate(value ?? 0.05)}
          />
        </Col>
        <Col xs={24} md={8}>
          <Text type="secondary">最低覆盖率 (0,1]</Text>
          <InputNumber
            style={{ width: '100%', marginTop: 4 }}
            min={0}
            max={1}
            step={0.01}
            value={minCoverage}
            onChange={(value) => setMinCoverage(value ?? 0.5)}
          />
        </Col>
        <Col xs={24} md={8}>
          <Text type="secondary">阈值步长 [1,10]</Text>
          <InputNumber
            style={{ width: '100%', marginTop: 4 }}
            min={1}
            max={10}
            precision={0}
            value={thresholdStep}
            onChange={(value) => setThresholdStep(value ?? 5)}
          />
        </Col>
      </Row>

      <Button type="primary" block loading={running} onClick={() => void runCalibration()}>
        开始校准
      </Button>

      {loadError && (
        <Alert
          type="warning"
          showIcon
          message="校准配置加载失败"
          description={loadError}
          action={
            <Button size="small" icon={<ReloadOutlined />} onClick={() => void loadReference()}>
              重试
            </Button>
          }
        />
      )}

      {requestError && <Alert type="error" showIcon message={requestError} />}

      {!result && !requestError && !running && (
        <Text type="secondary">选择任务与版本后开始校准，结果仅展示在当前页面。</Text>
      )}

      {result && (
        <CalibrationResult
          result={result}
          constraints={effectiveConstraints}
          rows={rows}
          columns={columns}
        />
      )}
    </Space>
  );
}

function CalibrationResult({
  result,
  constraints,
  rows,
  columns,
}: {
  result: AiReviewCalibrationResult;
  constraints: AiReviewCalibrationConstraints;
  rows: CalibrationRow[];
  columns: ColumnsType<CalibrationRow>;
}) {
  const manifest = result.manifest;
  const exclusionEntries = Object.entries(manifest.exclusionReasons ?? {});
  const shownCandidates = result.candidates.slice(0, 10).length;

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Card size="small" title="校准样本清单">
        <Space direction="vertical" size={8} style={{ width: '100%' }}>
          <Space size={4} wrap>
            <Tag>合格样本 {manifest.eligibleCount}</Tag>
            <Tag>排除 {manifest.excludedCount}</Tag>
            <Tag color="success">approve {manifest.approveCount}</Tag>
            <Tag color="error">reject {manifest.rejectCount}</Tag>
            <Tag color="blue">候选 {result.candidateCount}</Tag>
            {result.searchTruncated && <Tag color="warning">搜索被截断</Tag>}
          </Space>

          <div>
            <Text type="secondary">样本哈希：</Text>
            <Text code copyable style={{ overflowWrap: 'anywhere' }}>
              {manifest.sampleHash}
            </Text>
          </div>
          <div>
            <Text type="secondary">规则哈希：</Text>
            <Text code copyable style={{ overflowWrap: 'anywhere' }}>
              {manifest.ruleHash}
            </Text>
            <Text type="secondary"> · 规则 v{manifest.ruleVersion}</Text>
          </div>

          {exclusionEntries.length > 0 && (
            <Space size={4} wrap>
              <Text type="secondary">排除原因：</Text>
              {exclusionEntries.map(([reason, count]) => (
                <Tag key={reason}>{reason} · {count}</Tag>
              ))}
            </Space>
          )}

          <Text type="secondary" style={{ fontSize: 12 }}>
            policy {manifest.policyVersion} · 生成于 {manifest.createdAt}
          </Text>
        </Space>
      </Card>

      {result.warnings.length > 0 && (
        <Alert
          type="warning"
          showIcon
          message="校准提示"
          description={result.warnings.map((warning, index) => (
            <div key={`${warning}-${index}`}>{warning}</div>
          ))}
        />
      )}

      <div style={{ width: '100%', overflowX: 'auto' }}>
        <Table<CalibrationRow>
          rowKey="key"
          size="small"
          pagination={false}
          columns={columns}
          dataSource={rows}
          scroll={{ x: 'max-content' }}
        />
      </div>

      {shownCandidates === 0 && !result.recommendation ? (
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="没有找到满足条件的候选阈值" />
      ) : null}

      <Text type="secondary" style={{ fontSize: 12 }}>
        约束：误杀率 ≤ {(constraints.maxFalseRejectRate * 100).toFixed(2)}%，覆盖率 ≥ {(constraints.minCoverage * 100).toFixed(2)}%，步长 {constraints.thresholdStep}。
        基线与至多 10 条候选，未知指标显示为 “-”。
      </Text>
    </Space>
  );
}
