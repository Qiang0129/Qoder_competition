import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  StopOutlined,
  CheckCircleFilled,
  CloseCircleFilled,
  DeleteOutlined,
  EditOutlined,
  ExclamationCircleFilled,
  EyeOutlined,
  HistoryOutlined,
  PlusOutlined,
  RedoOutlined,
  ReloadOutlined,
  ThunderboltFilled,
} from '@ant-design/icons';
import {
  App as AntdApp,
  Alert,
  Button,
  Card,
  Checkbox,
  Col,
  Drawer,
  Form,
  Input,
  InputNumber,
  Popconfirm,
  Progress,
  Row,
  Segmented,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';

import { aiReviewApi } from '../../api/aiReview';
import { getApiErrorMessage } from '../../api/client';
import { ownerApi } from '../../api/owner';
import { ownerReviewApi } from '../../api/ownerReview';
import { AiAssistantIcon } from '../../components/icons';
import { AiReviewFeedbackPanel } from '../ai/AiReviewFeedbackPanel';
import AiReviewCalibrationPanel from './components/AiReviewCalibrationPanel';
import AiReviewOptimizationDrawer from './components/AiReviewOptimizationDrawer';
import { RuleVersionDrawer } from './components/AiReviewRuleVersionDrawer';
import type { OwnerTask } from '../../types/owner';
import type { OwnerReviewAnnotation } from '../../types/ownerReview';
import type {
  AiReviewDimension,
  AiReviewJob,
  AiReviewJobStatus,
  AiReviewResult,
  AiReviewRule,
  AiReviewRulePreviewResult,
  AiReviewRuleRequest,
  AiReviewRuleStatus,
  AiDecision,
} from '../../types/aiReview';

/**
 * Owner 端 AI 预审规则管理页。
 * 对齐《项目实施计划书》4.4:
 *   - Owner 维护 Prompt 模板、评分维度、判定阈值、失败重试策略
 *   - 查看每条 annotation 的 AI 预审执行记录与 AIReviewResult
 * 本期前端 + 后端接口预留,Phase 5 实际实现 LLM Worker.
 */

const { Title, Paragraph, Text } = Typography;
const RUNNING_STUCK_MINUTES = 10;
const MOBILE_JOB_PAGE_SIZE = 10;
const DEFAULT_DIMENSION_MAX_SCORE = 100;
const DEFAULT_PASS_THRESHOLD = 80;
const DEFAULT_NEED_HUMAN_THRESHOLD = 70;

const decisionMeta: Record<AiDecision, { label: string; color: string }> = {
  PASS: { label: 'PASS', color: 'success' },
  NEED_HUMAN_REVIEW: { label: 'NEED_HUMAN_REVIEW', color: 'warning' },
  REJECT: { label: 'REJECT', color: 'error' },
};

const decisionScoreColor: Record<AiDecision, string> = {
  PASS: '#16a34a',
  NEED_HUMAN_REVIEW: '#f59e0b',
  REJECT: '#dc2626',
};

function getDecisionScoreColor(decision?: AiDecision) {
  return decision ? decisionScoreColor[decision] : undefined;
}

const jobStatusMeta: Record<AiReviewJobStatus, { label: string; color: string }> = {
  pending: { label: '排队中', color: 'default' },
  running: { label: '执行中', color: 'processing' },
  success: { label: '成功', color: 'success' },
  failed: { label: '失败', color: 'error' },
};

/** 规则编辑表单的字段类型 */
interface RuleFormValues extends Omit<AiReviewRuleRequest, 'dimensions' | 'status'> {
  dimensions: AiReviewDimension[];
  enabled: boolean;
}

/** 保存和试运行共用同一份草稿校验，避免两处规则不一致。 */
function validateRuleDraft(values: RuleFormValues): string | null {
  const weightSum = values.dimensions.reduce((sum, dimension) => sum + (dimension.weight ?? 0), 0);
  if (Math.abs(weightSum - 1) > 0.001) {
    return `评分维度权重之和需要等于 1,当前为 ${weightSum.toFixed(2)}`;
  }
  if (values.passThreshold <= values.needHumanThreshold) {
    return 'PASS 阈值必须大于 NEED_HUMAN_REVIEW 阈值';
  }
  return null;
}

function toRuleRequest(values: RuleFormValues, status: AiReviewRuleStatus): AiReviewRuleRequest {
  return {
    name: values.name,
    scopeTaskId: values.scopeTaskId,
    promptTemplate: values.promptTemplate,
    dimensions: values.dimensions.map((dimension) => ({
      ...dimension,
      maxScore: DEFAULT_DIMENSION_MAX_SCORE,
    })),
    passThreshold: values.passThreshold,
    needHumanThreshold: values.needHumanThreshold,
    maxRetry: values.maxRetry,
    retryBackoffSec: values.retryBackoffSec,
    status,
  };
}

export default function OwnerAiReview() {
  const [activeTab, setActiveTab] = useState<'rules' | 'jobs' | 'feedback'>('rules');

  return (
    <Space direction="vertical" size="large" className="page-stack ai-review-page">
      {/* 标题 + 阶段标识 */}
      <div className="page-title-row">
        <Space direction="vertical" size={4}>
          <Title level={3}>AI 预审规则</Title>
          <Paragraph type="secondary" style={{ marginBottom: 0 }}>
            维护 Prompt 模板、评分维度,定义 PASS / NEED_HUMAN_REVIEW / REJECT 判定阈值与失败重试策略。
          </Paragraph>
        </Space>
        <Tag color="processing" icon={<ThunderboltFilled />}>
          Phase 5 · AI 与人工审核
        </Tag>
      </div>

      <Tabs
        activeKey={activeTab}
        onChange={(key) => setActiveTab(key as 'rules' | 'jobs' | 'feedback')}
        items={[
          {
            key: 'rules',
            label: '规则管理',
            children: <RulesPanel />,
          },
          {
            key: 'jobs',
            label: '执行记录',
            children: <JobsPanel />,
          },
          {
            key: 'feedback',
            label: '反馈样本',
            children: <AiReviewFeedbackPanel />,
          },
        ]}
      />
    </Space>
  );
}

/* ================ 规则管理面板 ================ */

export function RulesPanel() {
  const { message } = AntdApp.useApp();
  const [rules, setRules] = useState<AiReviewRule[]>([]);
  const [loading, setLoading] = useState(false);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editing, setEditing] = useState<AiReviewRule | null>(null);
  const [versionRule, setVersionRule] = useState<AiReviewRule | null>(null);
  const [optimizationRule, setOptimizationRule] = useState<AiReviewRule | null>(null);
  const [form] = Form.useForm<RuleFormValues>();

  const loadRules = useCallback(async () => {
    setLoading(true);
    try {
      const result = await aiReviewApi.listRules({ page: 1, pageSize: 50 });
      setRules(result.items);
    } catch (error) {
      message.error(getApiErrorMessage(error, 'AI 预审规则加载失败'));
    } finally {
      setLoading(false);
    }
  }, [message]);

  useEffect(() => {
    void loadRules();
  }, [loadRules]);

  const openCreate = () => {
    setEditing(null);
    form.resetFields();
    form.setFieldsValue({
      name: '',
      promptTemplate: '',
      dimensions: [
        { key: 'relevance', label: '相关性', weight: 0.3, maxScore: DEFAULT_DIMENSION_MAX_SCORE },
        { key: 'accuracy', label: '准确性', weight: 0.4, maxScore: DEFAULT_DIMENSION_MAX_SCORE },
        { key: 'format_compliance', label: '格式合规', weight: 0.2, maxScore: DEFAULT_DIMENSION_MAX_SCORE },
        { key: 'safety', label: '安全性', weight: 0.1, maxScore: DEFAULT_DIMENSION_MAX_SCORE },
      ],
      passThreshold: DEFAULT_PASS_THRESHOLD,
      needHumanThreshold: DEFAULT_NEED_HUMAN_THRESHOLD,
      maxRetry: 2,
      retryBackoffSec: 30,
      enabled: false,
    });
    setDrawerOpen(true);
  };

  const openEdit = (rule: AiReviewRule) => {
    setEditing(rule);
    form.setFieldsValue({
      name: rule.name,
      scopeTaskId: rule.scopeTaskId,
      promptTemplate: rule.promptTemplate,
      dimensions: rule.dimensions.map((dimension) => ({
        ...dimension,
        maxScore: DEFAULT_DIMENSION_MAX_SCORE,
      })),
      passThreshold: rule.passThreshold,
      needHumanThreshold: rule.needHumanThreshold,
      maxRetry: rule.maxRetry,
      retryBackoffSec: rule.retryBackoffSec,
      enabled: rule.status === 'enabled',
    });
    setDrawerOpen(true);
  };

  const submit = async () => {
    const values = await form.validateFields();
    const draftError = validateRuleDraft(values);
    if (draftError) {
      message.error(draftError);
      return;
    }
    // 保存草稿不改变生产状态：创建默认停用，更新沿用当前状态。
    const payload = toRuleRequest(values, editing ? editing.status : 'disabled');

    try {
      if (editing) {
        await aiReviewApi.updateRule(editing.ruleId, payload);
        message.success(`规则「${payload.name}」草稿已保存`);
      } else {
        await aiReviewApi.createRule(payload);
        message.success(`规则「${payload.name}」已创建（默认停用，发布后可启用）`);
      }
      setDrawerOpen(false);
      await loadRules();
    } catch (error) {
      message.error(getApiErrorMessage(error, editing ? '保存规则草稿失败' : '创建规则失败'));
    }
  };

  const handleToggle = async (rule: AiReviewRule, checked: boolean) => {
    const next: AiReviewRuleStatus = checked ? 'enabled' : 'disabled';
    try {
      await aiReviewApi.toggleRule(rule.ruleId, next);
      await loadRules();
      message.success(`规则已${checked ? '启用' : '停用'}`);
    } catch (error) {
      message.error(getApiErrorMessage(error, '切换状态失败'));
    }
  };

  const handleDelete = async (rule: AiReviewRule) => {
    try {
      await aiReviewApi.deleteRule(rule.ruleId);
      message.success(`规则「${rule.name}」已删除`);
      await loadRules();
    } catch (error) {
      message.error(getApiErrorMessage(error, '删除规则失败'));
    }
  };

  const columns: ColumnsType<AiReviewRule> = [
    {
      title: '规则名称',
      dataIndex: 'name',
      width: 240,
      render: (_, rule) => (
        <Space direction="vertical" size={2}>
          <Text strong>{rule.name}</Text>
          <Space size={4} wrap>
            <Text type="secondary" style={{ fontSize: 12 }}>
              草稿 v{rule.version}
            </Text>
            {rule.publishedVersion != null ? (
              <Tag color="success" style={{ fontSize: 12 }}>已发布 v{rule.publishedVersion}</Tag>
            ) : (
              <Tag style={{ fontSize: 12 }}>未发布</Tag>
            )}
            {rule.hasUnpublishedChanges ? <Tag color="gold" style={{ fontSize: 12 }}>未发布变化</Tag> : null}
          </Space>
          <Text type="secondary" style={{ fontSize: 12 }}>
            {rule.createdBy}
          </Text>
        </Space>
      ),
    },
    {
      title: '作用范围',
      dataIndex: 'scopeTaskTitle',
      width: 180,
      render: (_, rule) =>
        rule.scopeTaskId ? (
          <Tag color="blue">{rule.scopeTaskTitle ?? rule.scopeTaskId}</Tag>
        ) : (
          <Tag>全局默认</Tag>
        ),
    },
    {
      title: 'Prompt 摘要',
      dataIndex: 'promptTemplate',
      ellipsis: true,
      render: (text: string) => (
        <Text type="secondary" ellipsis>
          {text.slice(0, 60)}
          {text.length > 60 ? '...' : ''}
        </Text>
      ),
    },
    {
      title: '阈值',
      width: 160,
      render: (_, rule) => (
        <Space direction="vertical" size={2}>
          <Text style={{ fontSize: 12 }}>
            PASS ≥ <Text strong>{rule.passThreshold}</Text>
          </Text>
          <Text style={{ fontSize: 12 }}>
            REJECT &lt; <Text strong>{rule.needHumanThreshold}</Text>
          </Text>
        </Space>
      ),
    },
    {
      title: '重试',
      width: 90,
      render: (_, rule) => (
        <Text type="secondary" style={{ fontSize: 12 }}>
          {rule.maxRetry} 次 / {rule.retryBackoffSec}s
        </Text>
      ),
    },
    {
      title: '状态',
      width: 100,
      render: (_, rule) => (
        <Tooltip
          title={
            rule.publishedVersion == null
              ? '未发布的规则不能直接启用，请先完成 gold 评测并发布'
              : rule.status === 'enabled'
                ? '停用该已发布规则'
                : '启用该已发布规则'
          }
        >
          <Switch
            checked={rule.status === 'enabled'}
            disabled={rule.publishedVersion == null}
            onChange={(checked) => void handleToggle(rule, checked)}
          />
        </Tooltip>
      ),
    },
    {
      title: '更新时间',
      dataIndex: 'updatedAt',
      width: 150,
      render: (text: string) => (
        <Text type="secondary" style={{ fontSize: 12 }}>
          {text}
        </Text>
      ),
    },
    {
      title: '操作',
      width: 140,
      align: 'center',
      render: (_, rule) => (
        <Space size={2}>
          <Tooltip title="从反馈优化">
            <Button type="text" size="small" icon={<ThunderboltFilled />}
              onClick={() => setOptimizationRule(rule)} aria-label="从反馈优化" />
          </Tooltip>
          <Tooltip title="版本历史">
            <Button
              type="text"
              size="small"
              icon={<HistoryOutlined />}
              onClick={() => setVersionRule(rule)}
              aria-label="版本历史"
            />
          </Tooltip>
          <Tooltip title="编辑">
            <Button
              type="text"
              size="small"
              icon={<EditOutlined />}
              onClick={() => openEdit(rule)}
              aria-label="编辑规则"
            />
          </Tooltip>
          <Popconfirm
            title="确认删除该规则?"
            description="删除后该规则不再参与新提交的 AI 预审。"
            okText="删除"
            okButtonProps={{ danger: true }}
            cancelText="取消"
            onConfirm={() => void handleDelete(rule)}
          >
            <Tooltip title="删除">
              <Button
                type="text"
                size="small"
                danger
                icon={<DeleteOutlined />}
                aria-label="删除规则"
              />
            </Tooltip>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      {/* KPI */}
      <RulesKpi rules={rules} />

      {/* 工具条 */}
      <Card className="owner-toolbar">
        <Space size={8} wrap>
          <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>
            新建规则
          </Button>
          <Button icon={<ReloadOutlined />} onClick={() => void loadRules()}>
            刷新
          </Button>
        </Space>
      </Card>

      <Card className="owner-table-card" loading={loading}>
        <Table<AiReviewRule>
          rowKey="ruleId"
          columns={columns}
          dataSource={rules}
          pagination={{
            defaultPageSize: 10,
            showSizeChanger: true,
            showTotal: (total) => `共 ${total} 条规则`,
            pageSizeOptions: ['10', '20', '50', '100'],
          }}
        />
      </Card>

      <RuleEditDrawer
        open={drawerOpen}
        editing={editing}
        form={form}
        demoMode={false}
        onSubmit={submit}
        onClose={() => setDrawerOpen(false)}
      />
      {optimizationRule && (
        <AiReviewOptimizationDrawer rule={optimizationRule}
          onClose={() => setOptimizationRule(null)} onChanged={loadRules} />
      )}
      <RuleVersionDrawer
        rule={versionRule}
        onClose={() => setVersionRule(null)}
        onChanged={async () => {
          await loadRules();
          setVersionRule(null);
        }}
      />
    </Space>
  );
}

function RulesKpi({ rules }: { rules: AiReviewRule[] }) {
  const total = rules.length;
  const enabled = rules.filter((r) => r.status === 'enabled').length;
  const globalRules = rules.filter((r) => !r.scopeTaskId).length;

  return (
    <Row gutter={16} className="row-equal ai-review-rule-kpi-row">
      <Col xs={24} md={8}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">规则总数</div>
          <div className="owner-stat-value owner-stat-primary">{total}</div>
          <Tag className="owner-stat-trend">含启用与停用</Tag>
        </Card>
      </Col>
      <Col xs={24} md={8}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">已启用</div>
          <div className="owner-stat-value">{enabled}</div>
          <Tag color="success">实际参与 AI 预审</Tag>
        </Card>
      </Col>
      <Col xs={24} md={8}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">全局默认规则</div>
          <div className="owner-stat-value">{globalRules}</div>
          <Tag color="processing">未绑定任务时使用</Tag>
        </Card>
      </Col>
    </Row>
  );
}

/* ================ 规则编辑 Drawer ================ */

function RuleEditDrawer({
  open,
  editing,
  form,
  demoMode,
  onSubmit,
  onClose,
}: {
  open: boolean;
  editing: AiReviewRule | null;
  form: ReturnType<typeof Form.useForm<RuleFormValues>>[0];
  demoMode?: boolean;
  onSubmit: () => void;
  onClose: () => void;
}) {
  const { message } = AntdApp.useApp();
  const [previewRule, setPreviewRule] = useState<AiReviewRuleRequest | null>(null);

  const openPreview = async () => {
    try {
      const values = await form.validateFields();
      const draftError = validateRuleDraft(values);
      if (draftError) {
        message.error(draftError);
        return;
      }
      setPreviewRule(toRuleRequest(values, editing ? editing.status : 'disabled'));
    } catch {
      // antd 表单校验已展示错误
    }
  };

  return (
    <Drawer
      title={editing ? `编辑规则:${editing.name}` : '新建 AI 预审规则'}
      open={open}
      onClose={onClose}
      width={680}
      destroyOnClose
      footer={
        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
          <Button icon={<AiAssistantIcon />} onClick={() => void openPreview()}>
            试运行
          </Button>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" onClick={onSubmit}>
            {editing ? '保存修改' : '创建规则'}
          </Button>
        </div>
      }
    >
      <Form form={form} layout="vertical">
        <Form.Item
          name="name"
          label="规则名称"
          rules={[{ required: true, message: '请输入规则名称' }]}
        >
          <Input placeholder="例如:QA 质量评估默认规则" maxLength={64} />
        </Form.Item>

        <Form.Item name="scopeTaskId" label="作用任务 (可选,留空表示全局默认)">
          <Input placeholder="任务 ID,例如 T-2041" />
        </Form.Item>

        <Form.Item
          name="promptTemplate"
          label="Prompt 模板"
          extra="评分对象应是“标注员提交的标注答案质量”。支持占位符 {{rawPayload}}、{{answer}}、{{schema}}、{{rule}},调用 LLM 前会被填充。"
          rules={[{ required: true, message: '请输入 Prompt 模板' }]}
        >
          <Input.TextArea rows={10} placeholder="你是严格的标注质检员……" />
        </Form.Item>

        {/* 评分维度动态列表 */}
        <Form.Item label="评分维度 (权重之和必须等于 1)">
          <Form.List name="dimensions">
            {(fields, { add, remove }) => (
              <Space direction="vertical" size={8} style={{ width: '100%' }}>
                {fields.map((field) => (
                  <Row gutter={8} key={field.key} align="middle">
                    <Col span={6}>
                      <Form.Item
                        name={[field.name, 'key']}
                        rules={[{ required: true, message: 'key' }]}
                        style={{ marginBottom: 0 }}
                      >
                        <Input placeholder="key" />
                      </Form.Item>
                    </Col>
                    <Col span={7}>
                      <Form.Item
                        name={[field.name, 'label']}
                        rules={[{ required: true, message: 'label' }]}
                        style={{ marginBottom: 0 }}
                      >
                        <Input placeholder="展示名" />
                      </Form.Item>
                    </Col>
                    <Col span={5}>
                      <Form.Item
                        name={[field.name, 'weight']}
                        rules={[{ required: true, message: '权重' }]}
                        style={{ marginBottom: 0 }}
                      >
                        <InputNumber
                          step={0.1}
                          min={0}
                          max={1}
                          placeholder="权重"
                          style={{ width: '100%' }}
                        />
                      </Form.Item>
                    </Col>
                    <Col span={4}>
                      <Form.Item
                        name={[field.name, 'maxScore']}
                        rules={[{ required: true, message: '满分' }]}
                        style={{ marginBottom: 0 }}
                      >
                        <InputNumber
                          step={1}
                          min={DEFAULT_DIMENSION_MAX_SCORE}
                          max={DEFAULT_DIMENSION_MAX_SCORE}
                          placeholder="满分"
                          style={{ width: '100%' }}
                        />
                      </Form.Item>
                    </Col>
                    <Col span={2} style={{ textAlign: 'right' }}>
                      <Button
                        type="text"
                        danger
                        icon={<DeleteOutlined />}
                        onClick={() => remove(field.name)}
                      />
                    </Col>
                  </Row>
                ))}
                <Button
                  type="dashed"
                  block
                  icon={<PlusOutlined />}
                  onClick={() =>
                    add({ key: '', label: '', weight: 0, maxScore: DEFAULT_DIMENSION_MAX_SCORE })
                  }
                >
                  添加维度
                </Button>
              </Space>
            )}
          </Form.List>
        </Form.Item>

        <Row gutter={12}>
          <Col span={12}>
            <Form.Item
              name="passThreshold"
              label="PASS 阈值"
              extra="综合分 ≥ 此值时,LLM 输出 decision 应为 PASS"
              rules={[{ required: true }]}
            >
              <InputNumber step={1} min={0} max={100} style={{ width: '100%' }} />
            </Form.Item>
          </Col>
          <Col span={12}>
            <Form.Item
              name="needHumanThreshold"
              label="NEED_HUMAN 阈值"
              extra="综合分 < PASS 且 ≥ 此值时应为 NEED_HUMAN_REVIEW;< 此值时应为 REJECT"
              rules={[{ required: true }]}
            >
              <InputNumber step={1} min={0} max={100} style={{ width: '100%' }} />
            </Form.Item>
          </Col>
        </Row>

        <Row gutter={12}>
          <Col span={12}>
            <Form.Item name="maxRetry" label="最大重试次数" rules={[{ required: true }]}>
              <InputNumber min={0} max={5} style={{ width: '100%' }} />
            </Form.Item>
          </Col>
          <Col span={12}>
            <Form.Item
              name="retryBackoffSec"
              label="重试退避秒数"
              rules={[{ required: true }]}
            >
              <InputNumber min={5} max={600} style={{ width: '100%' }} />
            </Form.Item>
          </Col>
        </Row>

        <Form.Item
          name="enabled"
          label="启用状态"
          valuePropName="checked"
          extra="新建规则默认停用；启用/停用请在规则列表通过开关操作（仅已发布规则可启用）。"
        >
          <Switch disabled checkedChildren="启用" unCheckedChildren="停用" />
        </Form.Item>
      </Form>

      {editing && !demoMode && <AiReviewCalibrationPanel rule={editing} form={form} />}

      <RulePreviewDrawer rule={previewRule} onClose={() => setPreviewRule(null)} />
    </Drawer>
  );
}

/* ================ 规则试运行抽屉 ================ */

function RulePreviewDrawer({
  rule,
  onClose,
}: {
  rule: AiReviewRuleRequest | null;
  onClose: () => void;
}) {
  const { message, modal } = AntdApp.useApp();
  const [taskId, setTaskId] = useState('');
  const [tasks, setTasks] = useState<OwnerTask[]>([]);
  const [taskLoading, setTaskLoading] = useState(false);
  const [samples, setSamples] = useState<OwnerReviewAnnotation[]>([]);
  const [sampleLoading, setSampleLoading] = useState(false);
  const [selectedAnnotationId, setSelectedAnnotationId] = useState<string | null>(null);
  const [loadingMode, setLoadingMode] = useState<'preview' | 'run' | null>(null);
  const [result, setResult] = useState<AiReviewRulePreviewResult | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setTaskId(rule?.scopeTaskId ?? '');
    setSamples([]);
    setSelectedAnnotationId(null);
    setResult(null);
    setError(null);
  }, [rule]);

  useEffect(() => {
    if (!rule) return;
    let cancelled = false;
    setTaskLoading(true);
    ownerApi
      .listTasks()
      .then((response) => {
        if (!cancelled) setTasks(response.items ?? []);
      })
      .catch((requestError) => {
        if (!cancelled) message.error(getApiErrorMessage(requestError, '任务列表加载失败'));
      })
      .finally(() => {
        if (!cancelled) setTaskLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [rule, message]);

  async function loadSamples(targetTaskId?: string) {
    const id = (targetTaskId ?? taskId).trim();
    if (!id) {
      message.warning('请先选择任务');
      return;
    }
    setSampleLoading(true);
    try {
      const response = await ownerReviewApi.listTaskAnnotations(id, { page: 1, pageSize: 50 });
      const items = response.items ?? [];
      setSamples(items);
      setSelectedAnnotationId(items[0]?.annotationId ?? null);
      if (items.length === 0) message.info('该任务暂无可选样本');
    } catch (requestError) {
      message.error(getApiErrorMessage(requestError, '加载样本失败'));
    } finally {
      setSampleLoading(false);
    }
  }

  async function run(mode: 'preview' | 'run') {
    if (!rule) return;
    if (!selectedAnnotationId) {
      message.warning('请先选择一条样本');
      return;
    }
    setLoadingMode(mode);
    setError(null);
    setResult(null);
    try {
      const response = await aiReviewApi.previewRule({
        ...rule,
        annotationId: selectedAnnotationId,
        mode,
      });
      setResult(response);
    } catch (requestError) {
      const text = getApiErrorMessage(requestError, mode === 'run' ? '试运行失败' : '预览失败');
      setError(text);
      message.error(text);
    } finally {
      setLoadingMode(null);
    }
  }

  function confirmRun() {
    modal.confirm({
      title: '调用模型试运行',
      content: '会真实消耗模型 token，结果只返回当前页面，不写 job / annotation / human_reviews。',
      okText: '开始试运行',
      onOk: () => run('run'),
    });
  }

  return (
    <Drawer
      title="规则试运行"
      open={rule !== null}
      onClose={onClose}
      width="min(760px, 100vw)"
      destroyOnClose
    >
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Alert
          type="info"
          showIcon
          message="沙箱模式：预览不调用模型；试运行结果不写业务表。"
        />

        <Space.Compact style={{ width: '100%' }}>
          <Select
            style={{ flex: 1, minWidth: 0 }}
            placeholder="选择任务"
            loading={taskLoading}
            showSearch
            optionFilterProp="label"
            value={taskId || undefined}
            onChange={(value) => {
              setTaskId(value);
              setSamples([]);
              setSelectedAnnotationId(null);
              setResult(null);
              setError(null);
              void loadSamples(value);
            }}
            options={tasks.map((task) => ({
              value: task.taskId,
              label: `${task.title}（ID: ${task.taskId}）`,
            }))}
            notFoundContent="暂无任务"
          />
          <Button loading={sampleLoading} onClick={() => void loadSamples()}>
            重新加载样本
          </Button>
        </Space.Compact>

        <Select
          style={{ width: '100%' }}
          placeholder="选择一条已有标注作为样本"
          loading={sampleLoading}
          value={selectedAnnotationId ?? undefined}
          onChange={(value) => setSelectedAnnotationId(value)}
          options={samples.map((sample) => ({
            value: sample.annotationId,
            label: `第 ${sample.itemIndex} 题 · ${sample.labelerName} · ${sample.annotationId}`,
          }))}
          notFoundContent="请先加载样本"
        />

        <Space>
          <Button loading={loadingMode === 'preview'} onClick={() => void run('preview')}>
            预览 Prompt
          </Button>
          <Button
            type="primary"
            loading={loadingMode === 'run'}
            onClick={confirmRun}
          >
            调用模型试运行
          </Button>
        </Space>

        {error && <Alert type="error" showIcon message={error} />}

        {result ? (
          <Space direction="vertical" size="middle" style={{ width: '100%' }}>
            <Typography.Text type="secondary">
              字符数 {result.promptChars} · 估算 token {result.estimatedTokens}（粗略估算）
            </Typography.Text>
            <div>
              <Typography.Title level={5}>System Prompt</Typography.Title>
              <Input.TextArea
                readOnly
                value={result.systemPrompt}
                autoSize={{ minRows: 4, maxRows: 12 }}
              />
            </div>
            <div>
              <Typography.Title level={5}>User Prompt</Typography.Title>
              <Input.TextArea
                readOnly
                value={result.userPrompt}
                autoSize={{ minRows: 6, maxRows: 16 }}
              />
            </div>

            {result.parsed ? (
              <Card size="small" title="模型结果">
                <Space direction="vertical" size="small" style={{ width: '100%' }}>
                  <Space wrap>
                    {result.parsed.decision && (
                      <Tag color={decisionMeta[result.parsed.decision].color}>
                        {decisionMeta[result.parsed.decision].label}
                      </Tag>
                    )}
                    {typeof result.parsed.totalScore === 'number' && (
                      <Typography.Text>总分 {result.parsed.totalScore}</Typography.Text>
                    )}
                    {result.modelName && <Typography.Text>模型 {result.modelName}</Typography.Text>}
                    <Typography.Text>耗时 {result.latencyMs} ms</Typography.Text>
                    {result.usage?.totalTokens != null && (
                      <Typography.Text>token {result.usage.totalTokens}</Typography.Text>
                    )}
                  </Space>
                  {result.parsed.scores && Object.keys(result.parsed.scores).length > 0 && (
                    <Space wrap>
                      {Object.entries(result.parsed.scores).map(([key, value]) => (
                        <Tag key={key}>{key}: {value}</Tag>
                      ))}
                    </Space>
                  )}
                  {result.parsed.comment && (
                    <Typography.Paragraph style={{ marginBottom: 0 }}>
                      {result.parsed.comment}
                    </Typography.Paragraph>
                  )}
                  {(result.parsed.riskFlags?.length ?? 0) > 0 && (
                    <Space wrap>
                      {result.parsed.riskFlags?.map((flag) => (
                        <Tag key={flag} color="error">{flag}</Tag>
                      ))}
                    </Space>
                  )}
                  {(result.parsed.evidence?.length ?? 0) > 0 && (
                    <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
                      证据：{result.parsed.evidence?.join('；')}
                    </Typography.Paragraph>
                  )}
                  {(result.parsed.fieldIssues?.length ?? 0) > 0 && (
                    <div className="ai-wb-field-issues">
                      <div className="ai-wb-field-issues-title">字段问题</div>
                      {result.parsed.fieldIssues?.map((issue, index) => (
                        <div
                          key={`${issue.fieldName}-${index}`}
                          className={`ai-wb-field-issue is-${issue.severity}`}
                        >
                          <div className="ai-wb-field-issue-head">
                            <Tag color={issue.severity === 'high' ? 'error' : issue.severity === 'medium' ? 'warning' : 'default'}>
                              {issue.severity === 'high' ? '高' : issue.severity === 'medium' ? '中' : '低'}
                            </Tag>
                            <Tag>{issue.fieldLabel || issue.fieldName}</Tag>
                            <span className="ai-wb-field-issue-message">{issue.message}</span>
                          </div>
                          {issue.suggestion && (
                            <div className="ai-wb-field-issue-sub">建议：{issue.suggestion}</div>
                          )}
                          {issue.evidence && (
                            <div className="ai-wb-field-issue-sub">证据：{issue.evidence}</div>
                          )}
                        </div>
                      ))}
                    </div>
                  )}
                </Space>
              </Card>
            ) : (
              <Alert type="warning" showIcon message="仅预览 Prompt，未调用模型。" />
            )}
          </Space>
        ) : (
          <Typography.Text type="secondary">
            选择样本后先预览 Prompt，或调用模型试运行。
          </Typography.Text>
        )}
      </Space>
    </Drawer>
  );
}

/* ================ 执行记录面板 ================ */

export function JobsPanel() {
  const { message, modal } = AntdApp.useApp();
  const [jobs, setJobs] = useState<AiReviewJob[]>([]);
  const [loading, setLoading] = useState(false);
  const [usingFallback, setUsingFallback] = useState(false);
  const [statusFilter, setStatusFilter] = useState<AiReviewJobStatus | 'all'>('all');
  const [mobileVisibleJobCount, setMobileVisibleJobCount] = useState(MOBILE_JOB_PAGE_SIZE);
  const [selectedRowKeys, setSelectedRowKeys] = useState<string[]>([]);
  const [deleting, setDeleting] = useState(false);
  const [resultDrawer, setResultDrawer] = useState<{
    open: boolean;
    job?: AiReviewJob;
    result?: AiReviewResult;
    loading?: boolean;
  }>({ open: false });

  const loadJobs = useCallback(async () => {
    setLoading(true);
    try {
      const result = await aiReviewApi.listJobs({
        status: statusFilter === 'all' ? undefined : statusFilter,
        page: 1,
        pageSize: 100,
      });
      setJobs(result.items);
      setUsingFallback(false);
    } catch {
      try {
        const res = await fetch('/sample-datasets/ai-review-jobs.json');
        const sample = (await res.json()) as { items: AiReviewJob[] };
        const items = statusFilter === 'all'
          ? sample.items
          : sample.items.filter((j) => j.status === statusFilter);
        setJobs(items);
        setUsingFallback(true);
      } catch {
        message.error('AI 预审作业加载失败');
      }
    } finally {
      setLoading(false);
    }
  }, [statusFilter, message]);

  useEffect(() => {
    void loadJobs();
  }, [loadJobs]);

  useEffect(() => {
    setMobileVisibleJobCount(MOBILE_JOB_PAGE_SIZE);
  }, [statusFilter]);

  const handleRetry = async (job: AiReviewJob) => {
    try {
      await aiReviewApi.retryJob(job.jobId);
      message.success(`已重新入队作业 ${job.jobId}`);
      await loadJobs();
    } catch {
      if (usingFallback) {
        setJobs((prev) =>
          prev.map((j) =>
            j.jobId === job.jobId
              ? {
                  ...j,
                  status: 'pending',
                  attempts: (j.attempts ?? j.retryCount ?? 0) + 1,
                  retryCount: (j.retryCount ?? j.attempts ?? 0) + 1,
                  lastError: undefined,
                  errorSummary: undefined,
                }
              : j,
          ),
        );
        message.warning('后端未就绪,改动仅保存在演示模式中');
      } else {
        message.error('重试失败');
      }
    }
  };

  const handleCancel = async (job: AiReviewJob) => {
    try {
      await aiReviewApi.cancelJob(job.jobId);
      message.success(`作业 ${job.jobId} 已取消并重新排队`);
      await loadJobs();
    } catch {
      if (usingFallback) {
        setJobs((prev) =>
          prev.map((j) =>
            j.jobId === job.jobId
              ? {
                  ...j,
                  status: 'pending',
                  lastError: undefined,
                  errorSummary: undefined,
                  startedAt: undefined,
                  finishedAt: undefined,
                }
              : j,
          ),
        );
        message.warning('后端未就绪,改动仅保存在演示模式中');
      } else {
        message.error('取消失败');
      }
    }
  };

  const openResult = async (job: AiReviewJob) => {
    setResultDrawer({ open: true, job, loading: true });
    try {
      const result = await aiReviewApi.getJobResult(job.annotationId);
      setResultDrawer({ open: true, job, result, loading: false });
    } catch {
      // 失败时构造演示 result(基于 job 已有数据)
      const fallback: AiReviewResult = {
        scores: {
          relevance: 86,
          accuracy: 82,
          format_compliance: 92,
          safety: 95,
        },
        total_score: job.totalScore ?? 88,
        decision: job.decision ?? 'NEED_HUMAN_REVIEW',
        comment: '后端未就绪,以下为演示评估理由。整体表达清晰,但部分字段格式略有偏差。',
        risk_flags: ['demo'],
        evidence: ['rawPayload.prompt', 'answer.preferred'],
      };
      setResultDrawer({ open: true, job, result: fallback, loading: false });
    }
  };

  /** 批量删除选中的作业 */
  const handleBatchDelete = () => {
    if (selectedRowKeys.length === 0) return;
    modal.confirm({
      title: '确认批量删除',
      content: `即将删除 ${selectedRowKeys.length} 条作业记录，此操作不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      onOk: async () => {
        setDeleting(true);
        try {
          await aiReviewApi.deleteJobs(selectedRowKeys as string[]);
          message.success(`已删除 ${selectedRowKeys.length} 条作业`);
          setSelectedRowKeys([]);
          await loadJobs();
        } catch (error) {
          if (usingFallback) {
            // 演示模式:本地移除
            setJobs((prev) => prev.filter((j) => !selectedRowKeys.includes(j.jobId)));
            setSelectedRowKeys([]);
            message.warning('后端未就绪,改动仅保存在演示模式中');
          } else {
            message.error(getApiErrorMessage(error, '批量删除失败'));
          }
        } finally {
          setDeleting(false);
        }
      },
    });
  };

  const selectedJobKeySet = useMemo(() => new Set(selectedRowKeys), [selectedRowKeys]);
  const visibleMobileJobs = useMemo(
    () => jobs.slice(0, mobileVisibleJobCount),
    [jobs, mobileVisibleJobCount],
  );
  const shownMobileJobCount = Math.min(mobileVisibleJobCount, jobs.length);
  const hasMoreMobileJobs = shownMobileJobCount < jobs.length;

  const toggleMobileJobSelection = (jobId: string, checked: boolean) => {
    setSelectedRowKeys((prev) => {
      if (checked) {
        return prev.includes(jobId) ? prev : [...prev, jobId];
      }
      return prev.filter((key) => key !== jobId);
    });
  };

  const renderMobileJobCard = (job: AiReviewJob) => {
    const statusMeta = jobStatusMeta[job.status];
    const decision = job.decision ? decisionMeta[job.decision] : null;
    const scoreColor = getDecisionScoreColor(job.decision);
    const attempts = job.retryCount ?? job.attempts ?? 0;
    const lastError = job.errorSummary ?? job.lastError;
    const stuck = isRunningStuck(job);
    const selected = selectedJobKeySet.has(job.jobId);

    return (
      <Card
        key={job.jobId}
        className={`ai-review-job-mobile-card${selected ? ' is-selected' : ''}`}
      >
        <div className="ai-review-job-mobile-head">
          <Checkbox
            checked={selected}
            aria-label={`选择作业 ${job.jobId}`}
            onChange={(event) => toggleMobileJobSelection(job.jobId, event.target.checked)}
          />
          <div className="ai-review-job-mobile-main">
            <div className="ai-review-job-mobile-title-line">
              <div className="ai-review-job-mobile-id-wrap">
                <Text code className="ai-review-job-mobile-id">
                  {job.jobId}
                </Text>
              </div>
              <div className="ai-review-job-mobile-status">
                <Tag color={statusMeta.color}>{statusMeta.label}</Tag>
                {stuck ? <Tag color="warning">疑似卡住</Tag> : null}
              </div>
            </div>
            <Text strong className="ai-review-job-mobile-task">
              {job.taskTitle}
            </Text>
            <Text type="secondary" className="ai-review-job-mobile-ann">
              ann:{job.annotationId}
            </Text>
          </div>
        </div>

        <div className="ai-review-job-mobile-metrics">
          <div className="ai-review-job-mobile-metric">
            <span>决策</span>
            {decision ? <Tag color={decision.color}>{decision.label}</Tag> : <strong>-</strong>}
          </div>
          <div className="ai-review-job-mobile-metric">
            <span>总分</span>
            <strong style={{ color: scoreColor }}>
              {job.totalScore == null ? '-' : job.totalScore.toFixed(2)}
            </strong>
          </div>
          <div className="ai-review-job-mobile-metric">
            <span>尝试</span>
            <strong>{attempts}</strong>
          </div>
        </div>

        <div className="ai-review-job-mobile-meta">
          <span>
            <span className="ai-review-job-mobile-meta-label">创建</span>
            {job.createdAt}
          </span>
          {job.finishedAt ? (
            <span>
              <span className="ai-review-job-mobile-meta-label">结束</span>
              {job.finishedAt}
            </span>
          ) : null}
        </div>

        {lastError ? <div className="ai-review-job-mobile-error">{lastError}</div> : null}

        <div className="ai-review-job-mobile-actions">
          <Button
            type="primary"
            className="ai-review-job-mobile-primary-action"
            icon={<EyeOutlined />}
            onClick={() => void openResult(job)}
          >
            查看结果
          </Button>
          {job.status === 'failed' && (
            <Button
              className="ai-review-job-mobile-secondary-action"
              icon={<RedoOutlined />}
              onClick={() => void handleRetry(job)}
            >
              重新执行
            </Button>
          )}
          {job.status === 'running' && (
            <Popconfirm
              title="取消并重新排队"
              description="旧 Agent 如果稍后回写，会因 runToken 失效被拒绝；该 Job 会重新进入 pending 队列。"
              okText="确认取消"
              cancelText="再等等"
              onConfirm={() => void handleCancel(job)}
            >
              <Button
                danger={stuck}
                className="ai-review-job-mobile-secondary-action"
                icon={<StopOutlined />}
              >
                取消并重新排队
              </Button>
            </Popconfirm>
          )}
        </div>
      </Card>
    );
  };

  const columns: ColumnsType<AiReviewJob> = [
    {
      title: 'Job ID',
      dataIndex: 'jobId',
      width: 200,
      render: (text: string) => <Text code>{text}</Text>,
    },
    {
      title: '关联任务',
      dataIndex: 'taskTitle',
      width: 180,
      render: (_, j) => (
        <Space direction="vertical" size={2}>
          <Text>{j.taskTitle}</Text>
          <Text type="secondary" style={{ fontSize: 12 }}>
            ann:{j.annotationId}
          </Text>
        </Space>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (status: AiReviewJobStatus, job) => {
        const meta = jobStatusMeta[status];
        return (
          <Space size={4} wrap>
            <Tag color={meta.color}>{meta.label}</Tag>
            {isRunningStuck(job) ? <Tag color="warning">疑似卡住</Tag> : null}
          </Space>
        );
      },
    },
    {
      title: '决策',
      dataIndex: 'decision',
      width: 160,
      render: (decision?: AiDecision) => {
        if (!decision) return <Text type="secondary">-</Text>;
        const meta = decisionMeta[decision];
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: '总分',
      dataIndex: 'totalScore',
      width: 80,
      render: (score: number | null | undefined, job: AiReviewJob) =>
        score == null ? (
          <Text type="secondary">-</Text>
        ) : (
          <Text strong style={{ color: getDecisionScoreColor(job.decision) }}>
            {score.toFixed(2)}
          </Text>
        ),
    },
    {
      title: '尝试',
      width: 70,
      render: (_, job) => job.retryCount ?? job.attempts ?? 0,
    },
    {
      title: '最后错误',
      ellipsis: true,
      render: (_, job) => {
        const err = job.errorSummary ?? job.lastError;
        return err ? (
          <Text type="danger" ellipsis style={{ fontSize: 12 }}>
            {err}
          </Text>
        ) : (
          <Text type="secondary">-</Text>
        );
      },
    },
    {
      title: '时间',
      width: 170,
      render: (_, j) => (
        <Space direction="vertical" size={0}>
          <Text style={{ fontSize: 12 }}>{j.createdAt}</Text>
          {j.finishedAt && (
            <Text type="secondary" style={{ fontSize: 12 }}>
              结束 {j.finishedAt}
            </Text>
          )}
        </Space>
      ),
    },
    {
      title: '操作',
      width: 120,
      align: 'center',
      render: (_, j) => (
        <Space size={2}>
          <Tooltip title="查看 AI 预审结果">
            <Button
              type="text"
              size="small"
              icon={<EyeOutlined />}
              aria-label="查看结果"
              onClick={() => void openResult(j)}
            />
          </Tooltip>
          {j.status === 'failed' && (
            <Tooltip title="重新执行">
              <Button
                type="text"
                size="small"
                icon={<RedoOutlined />}
                aria-label="重新执行"
                onClick={() => void handleRetry(j)}
              />
            </Tooltip>
          )}
          {j.status === 'running' && (
            <Popconfirm
              title="取消并重新排队"
              description="旧 Agent 如果稍后回写，会因 runToken 失效被拒绝；该 Job 会重新进入 pending 队列。"
              okText="确认取消"
              cancelText="再等等"
              onConfirm={() => void handleCancel(j)}
            >
              <Tooltip title={isRunningStuck(j) ? '疑似卡住，取消并重新排队' : '取消并重新排队'}>
                <Button
                  danger={isRunningStuck(j)}
                  type="text"
                  size="small"
                  icon={<StopOutlined />}
                  aria-label="取消并重新排队"
                />
              </Tooltip>
            </Popconfirm>
          )}
        </Space>
      ),
    },
  ];

  return (
    <Space direction="vertical" size={16} className="ai-review-jobs-panel" style={{ width: '100%' }}>
      <JobsKpi jobs={jobs} />

      <Card className="owner-toolbar ai-review-jobs-toolbar">
        <Space size={12} wrap className="ai-review-jobs-toolbar-inner">
          <Segmented
            className="ai-review-jobs-status-filter"
            value={statusFilter}
            onChange={(v) => setStatusFilter(v as typeof statusFilter)}
            options={[
              { label: '全部', value: 'all' },
              { label: '排队中', value: 'pending' },
              { label: '执行中', value: 'running' },
              { label: '成功', value: 'success' },
              { label: '失败', value: 'failed' },
            ]}
          />
          <Button
            className="ai-review-jobs-refresh"
            icon={<ReloadOutlined />}
            onClick={() => void loadJobs()}
          >
            刷新
          </Button>
          {selectedRowKeys.length > 0 && (
            <Button
              className="ai-review-jobs-delete-selected"
              danger
              icon={<DeleteOutlined />}
              loading={deleting}
              onClick={handleBatchDelete}
            >
              删除选中 ({selectedRowKeys.length})
            </Button>
          )}
          {usingFallback && (
            <Tag color="gold" className="ai-review-jobs-fallback-tag">
              演示模式 · 后端未就绪
            </Tag>
          )}
        </Space>
      </Card>

      <Card className="owner-table-card ai-review-jobs-table-card" loading={loading}>
        <Table<AiReviewJob>
          rowKey="jobId"
          columns={columns}
          dataSource={jobs}
          rowSelection={{
            selectedRowKeys,
            onChange: (keys) => setSelectedRowKeys(keys as string[]),
          }}
          pagination={{
            defaultPageSize: 10,
            showSizeChanger: true,
            showTotal: (total) => `共 ${total} 条作业`,
            pageSizeOptions: ['10', '20', '50', '100'],
          }}
        />
      </Card>

      <div className="ai-review-job-mobile-list">
        {loading && visibleMobileJobs.length === 0 ? (
          <Card className="ai-review-job-mobile-card" loading />
        ) : visibleMobileJobs.length > 0 ? (
          visibleMobileJobs.map(renderMobileJobCard)
        ) : (
          <div className="ai-review-job-mobile-empty">暂无执行记录</div>
        )}

        {jobs.length > 0 && (
          <div className="ai-review-job-mobile-footer">
            {hasMoreMobileJobs ? (
              <Button
                block
                className="ai-review-job-mobile-load-more"
                disabled={loading}
                onClick={() =>
                  setMobileVisibleJobCount((count) =>
                    Math.min(count + MOBILE_JOB_PAGE_SIZE, jobs.length),
                  )
                }
              >
                加载更多（已显示 {shownMobileJobCount} / {jobs.length}）
              </Button>
            ) : (
              <Text type="secondary">已显示全部（共 {jobs.length} 条）</Text>
            )}
          </div>
        )}
      </div>

      <JobResultDrawer
        open={resultDrawer.open}
        job={resultDrawer.job}
        result={resultDrawer.result}
        loading={resultDrawer.loading}
        onClose={() => setResultDrawer({ open: false })}
      />
    </Space>
  );
}

function isRunningStuck(job: AiReviewJob) {
  if (job.status !== 'running' || !job.startedAt) return false;
  const startedAt = parseDateTime(job.startedAt);
  if (!startedAt) return false;
  return Date.now() - startedAt.getTime() >= RUNNING_STUCK_MINUTES * 60 * 1000;
}

function parseDateTime(value: string) {
  const normalized = value.includes('T') ? value : value.replace(' ', 'T');
  const parsed = new Date(normalized);
  return Number.isNaN(parsed.getTime()) ? null : parsed;
}

export function JobsKpi({ jobs }: { jobs: AiReviewJob[] }) {
  const stats = useMemo(() => {
    const today = jobs.length;
    const success = jobs.filter((j) => j.status === 'success').length;
    const failed = jobs.filter((j) => j.status === 'failed').length;
    const needHuman = jobs.filter((j) => j.decision === 'NEED_HUMAN_REVIEW').length;
    return { today, success, failed, needHuman };
  }, [jobs]);

  return (
    <Row gutter={16} className="row-equal ai-review-job-kpi-row">
      <Col xs={12} md={6}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">作业总数</div>
          <div className="owner-stat-value owner-stat-primary">{stats.today}</div>
          <Tag>当前筛选范围</Tag>
        </Card>
      </Col>
      <Col xs={12} md={6}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">成功</div>
          <div className="owner-stat-value">{stats.success}</div>
          <Tag color="success" icon={<CheckCircleFilled />}>
            PASS / NEED_HUMAN / REJECT 已得出
          </Tag>
        </Card>
      </Col>
      <Col xs={12} md={6}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">需人工复核</div>
          <div className="owner-stat-value">{stats.needHuman}</div>
          <Tag color="warning" icon={<ExclamationCircleFilled />}>
            进入审核员队列
          </Tag>
        </Card>
      </Col>
      <Col xs={12} md={6}>
        <Card className="owner-stat-card">
          <div className="owner-stat-label">失败</div>
          <div className="owner-stat-value">{stats.failed}</div>
          <Tag color="error" icon={<CloseCircleFilled />}>
            可重试
          </Tag>
        </Card>
      </Col>
    </Row>
  );
}

/* ================ 执行结果详情 Drawer ================ */

function JobResultDrawer({
  open,
  job,
  result,
  loading,
  onClose,
}: {
  open: boolean;
  job?: AiReviewJob;
  result?: AiReviewResult;
  loading?: boolean;
  onClose: () => void;
}) {
  const [commentExpanded, setCommentExpanded] = useState(false);

  useEffect(() => {
    if (!open) {
      setCommentExpanded(false);
    }
  }, [open]);

  useEffect(() => {
    setCommentExpanded(false);
  }, [job?.jobId, result?.decision]);

  const comment = result?.comment?.trim() || '未提供。';
  const scoreEntries = Object.entries(result?.scores ?? {});
  const riskFlags = result?.risk_flags ?? [];
  const evidenceItems = result?.evidence ?? [];

  return (
    <Drawer
      title={
        <Space>
          <AiAssistantIcon />
          <span>AI 预审结果</span>
          {job && <Text type="secondary">{job.jobId}</Text>}
        </Space>
      }
      open={open}
      onClose={onClose}
      width={520}
      rootClassName="ai-review-result-drawer-root"
      className="ai-review-result-drawer"
    >
      {!result || loading ? (
        <Text type="secondary">{loading ? '加载中...' : '暂无结果'}</Text>
      ) : (
        <div className="ai-review-result-content">
          {/* 决策 + 总分 */}
          <Card className="ai-review-result-summary-card">
            <div className="ai-review-result-summary">
              <div className="ai-review-result-summary-item">
                <span className="ai-review-result-summary-label">AI 结论</span>
                <Tag color={decisionMeta[result.decision].color} className="ai-review-result-decision-tag">
                  {decisionMeta[result.decision].label}
                </Tag>
              </div>
              <div className="ai-review-result-summary-item">
                <span className="ai-review-result-summary-label">总分</span>
                <strong
                  className="ai-review-result-total-score"
                  style={{ color: getDecisionScoreColor(result.decision) }}
                >
                  {result.total_score == null ? '-' : result.total_score.toFixed(2)}
                </strong>
              </div>
            </div>
          </Card>

          {/* 各维度评分 */}
          <Card title="评分明细" className="ai-review-result-score-card">
            <div className="ai-review-result-score-list">
              {scoreEntries.length > 0 ? (
                scoreEntries.map(([key, value]) => (
                  <ScoreRow key={key} label={key} value={value ?? 0} />
                ))
              ) : (
                <Text type="secondary">暂无评分明细</Text>
              )}
            </div>
          </Card>

          {/* 评估理由 */}
          <Card title="评估理由" className="ai-review-result-comment-card">
            <Paragraph
              className={`ai-review-result-comment${commentExpanded ? ' is-expanded' : ''}`}
            >
              {comment}
            </Paragraph>
            {comment.length > 120 && (
              <Button
                type="link"
                className="ai-review-result-comment-toggle"
                onClick={() => setCommentExpanded((expanded) => !expanded)}
              >
                {commentExpanded ? '收起' : '展开全文'}
              </Button>
            )}
          </Card>

          {/* Risk flags */}
          {riskFlags.length > 0 && (
            <Card title="风险标记" className="ai-review-result-risk-card">
              <div className="ai-review-result-risk-list">
                {riskFlags.map((flag) => (
                  <Tag key={flag} color="error" className="ai-review-result-risk-tag">
                    {flag}
                  </Tag>
                ))}
              </div>
            </Card>
          )}

          {/* Evidence */}
          {evidenceItems.length > 0 && (
            <Card title="证据 / 引用字段" className="ai-review-evidence-card">
              <ol className="ai-review-result-evidence-list">
                {evidenceItems.map((ev, index) => (
                  <li key={`${ev}-${index}`} className="ai-review-result-evidence-item">
                    <span className="ai-review-result-evidence-index">{index + 1}</span>
                    <span className="ai-review-result-evidence-text">{ev}</span>
                  </li>
                ))}
              </ol>
            </Card>
          )}
        </div>
      )}
    </Drawer>
  );
}

function ScoreRow({ label, value }: { label: string; value: number }) {
  const ratio = Math.min(1, Math.max(0, value) / DEFAULT_DIMENSION_MAX_SCORE);
  return (
    <div className="ai-review-score-row">
      <Text className="ai-review-score-label">{label}</Text>
      <div className="ai-review-score-bar">
        <span style={{ width: `${ratio * 100}%` }} />
      </div>
      <Text strong className="ai-review-score-value">
        {value.toFixed(1)}
      </Text>
    </div>
  );
}
