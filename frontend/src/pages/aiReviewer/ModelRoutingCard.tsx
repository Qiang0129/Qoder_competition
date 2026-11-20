import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { BranchesOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Select,
  Space,
  Spin,
  Switch,
  Typography,
} from 'antd';

import { aiReviewApi } from '../../api/aiReview';
import { ApiError, getApiErrorMessage } from '../../api/client';
import type { AiModelConfig, AiModelRoutingConfig } from '../../types/aiReview';

const { Text } = Typography;

interface ModelRoutingCardProps {
  configs: AiModelConfig[];
  loadingConfigs: boolean;
}

/**
 * 预审路由策略卡片(第 9 项):
 * - 从既有配置中选择一条「备用」配置(排除当前 active 主配置);
 * - 「主模型失败后切换备用」与「风险样本由备用核验」两个独立开关;
 * - 开关开启但未选备用时,保存前就地报表单错误;
 * - revision 照读回传,避免并发覆盖;加载/保存失败展示真实 API 错误;
 * - 依赖父级的配置列表,父级在配置删/激活后重新加载列表,本卡片随之重载路由。
 */
export default function ModelRoutingCard({ configs, loadingConfigs }: ModelRoutingCardProps) {
  const { message } = AntdApp.useApp();

  const [routing, setRouting] = useState<AiModelRoutingConfig | null>(null);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [saveConflict, setSaveConflict] = useState<string | null>(null);

  // 可编辑表单字段
  const [fallbackConfigId, setFallbackConfigId] = useState<string | null>(null);
  const [fallbackOnFailure, setFallbackOnFailure] = useState(false);
  const [verifyWithFallback, setVerifyWithFallback] = useState(false);
  const [revision, setRevision] = useState(1);
  const [updatedAt, setUpdatedAt] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);

  /** 统一数据应用序号:load/save/卸载/配置变化都会递增,旧请求结果不得再写入表单。 */
  const applySeqRef = useRef(0);
  /** 只控制加载 spinner,独立于数据应用序号,避免 save 抢占后 spinner 卡死。 */
  const loadSeqRef = useRef(0);
  /** 只控制保存 spinner,配置变化使旧 save 失效后仍需按时收尾,避免卡在保存态。 */
  const saveSeqRef = useRef(0);

  /** 备用候选:所有非 active 配置 */
  const fallbackOptions = useMemo(
    () => configs.filter((config) => config.status !== 'active'),
    [configs],
  );

  /** 配置列表内容签名:删除/激活等会改变 status 或集合,据此重载路由 */
  const configsSignature = useMemo(
    () =>
      configs
        .map((config) => `${config.configId}:${config.status}`)
        .sort()
        .join('|'),
    [configs],
  );

  /** 当前选中备用是否仍指向一条非 active 配置 */
  const fallbackInvalid = useMemo(() => {
    if (!fallbackConfigId) return false;
    return !fallbackOptions.some((config) => config.configId === fallbackConfigId);
  }, [fallbackConfigId, fallbackOptions]);

  const applyRouting = useCallback((data: AiModelRoutingConfig) => {
    setRouting(data);
    setFallbackConfigId(data.fallbackConfigId);
    setFallbackOnFailure(data.fallbackOnFailure);
    setVerifyWithFallback(data.verifyWithFallback);
    setRevision(data.revision);
    setUpdatedAt(data.updatedAt);
    setFormError(null);
    setSaveConflict(null);
  }, []);

  const loadRouting = useCallback(async () => {
    const applySeq = ++applySeqRef.current;
    const loadSeq = ++loadSeqRef.current;
    setLoading(true);
    setLoadError(null);
    setSaveConflict(null);
    try {
      const data = await aiReviewApi.getModelRouting();
      if (applySeq === applySeqRef.current) {
        applyRouting(data);
      }
    } catch (error) {
      if (applySeq === applySeqRef.current) {
        setLoadError(getApiErrorMessage(error, '加载预审路由配置失败'));
      }
    } finally {
      if (loadSeq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [applyRouting]);

  // 初次加载及配置列表变化(删/激活)后重载路由;组件卸载时递增序号使所有旧请求失效。
  useEffect(() => {
    if (loadingConfigs) return;
    void loadRouting();
  }, [configsSignature, loadingConfigs, loadRouting]);

  useEffect(() => {
    return () => {
      applySeqRef.current += 1;
      loadSeqRef.current += 1;
      saveSeqRef.current += 1;
    };
  }, []);

  async function handleSave() {
    const needFallback = fallbackOnFailure || verifyWithFallback;
    if (needFallback && !fallbackConfigId) {
      setFormError('已开启切换或核验开关，但尚未选择备用配置，请先选择备用配置。');
      return;
    }

    setFormError(null);
    setSaveConflict(null);
    // 保存同样递增数据应用序号,使保存期间仍可能在途的旧 load 结果失效。
    const applySeq = ++applySeqRef.current;
    const saveSeq = ++saveSeqRef.current;
    setSaving(true);
    try {
      const data = await aiReviewApi.updateModelRouting({
        fallbackConfigId,
        fallbackOnFailure,
        verifyWithFallback,
        expectedRevision: revision,
      });
      if (applySeq === applySeqRef.current) {
        applyRouting(data);
        message.success('预审路由已保存');
      }
    } catch (error) {
      if (applySeq === applySeqRef.current) {
        if (error instanceof ApiError && error.status === 409) {
          setSaveConflict(getApiErrorMessage(error, '保存失败：路由配置已被其他操作修改，请刷新后重试。'));
        } else {
          message.error(getApiErrorMessage(error, '保存预审路由失败'));
        }
      }
    } finally {
      if (saveSeq === saveSeqRef.current) {
        setSaving(false);
      }
    }
  }

  return (
    <Card
      className="model-routing-card"
      style={{ width: '100%' }}
      title={
        <Space size={8}>
          <BranchesOutlined />
          <span>预审路由</span>
        </Space>
      }
      extra={
        <Button
          type="text"
          icon={<ReloadOutlined />}
          loading={loading}
          disabled={saving}
          onClick={() => void loadRouting()}
        >
          刷新
        </Button>
      }
    >
      <Space direction="vertical" size={16} className="model-routing-card-body" style={{ width: '100%' }}>
        {loadError && (
          <Alert
            type="error"
            showIcon
            message="预审路由配置加载失败"
            description={loadError}
            action={
              <Button size="small" onClick={() => void loadRouting()}>
                重试
              </Button>
            }
          />
        )}

        {routing === null && !loadError ? (
          <div className="model-routing-loading">
            <Spin />
          </div>
        ) : routing === null ? null : (
          <>
            <Alert
              type="info"
              showIcon
              message="默认关闭。每个预审作业最多调用：初审主模型 2 轮 + 备用模型 2 轮 + 风险核验 2 轮，合计 6 次；历史任务仍保留原快照。"
            />

            {saveConflict && (
              <Alert
                type="warning"
                showIcon
                message="保存冲突"
                description={saveConflict}
                action={
                  <Button size="small" onClick={() => void loadRouting()}>
                    刷新最新配置
                  </Button>
                }
              />
            )}

            <div className="model-field">
              <label className="model-field-label">备用模型配置</label>
              <Select
                allowClear
                placeholder="未设置（关闭切换与核验时无需选择）"
                value={fallbackConfigId ?? undefined}
                loading={loading}
                disabled={saving}
                style={{ width: '100%' }}
                notFoundContent={
                  fallbackOptions.length === 0
                    ? '暂无可选备用配置，需先创建并保留至少一条非激活配置'
                    : undefined
                }
                options={fallbackOptions.map((config) => ({
                  value: config.configId,
                  label: `${config.providerName} · ${config.modelName}`,
                }))}
                onChange={(value) => {
                  setFallbackConfigId(typeof value === 'string' ? value : null);
                  setFormError(null);
                }}
              />
              {fallbackInvalid && (
                <Alert
                  type="warning"
                  showIcon
                  message={`当前备用配置${
                    routing.fallbackModelName ? `「${routing.fallbackModelName}」` : ''
                  }已失效（可能被删除或已切换为主配置），请重新选择，保存时后端会再次校验。`}
                />
              )}
            </div>

            <div className="model-routing-switch-row">
              <div className="model-routing-switch-text">
                <Text strong>主模型失败后切换备用</Text>
                <div className="model-routing-switch-desc">
                  初审主模型遇到可恢复错误、或非法输出修复一次仍失败时，切换到备用模型再尝试。
                </div>
              </div>
              <Switch
                checked={fallbackOnFailure}
                disabled={saving}
                onChange={(checked) => {
                  setFallbackOnFailure(checked);
                  setFormError(null);
                }}
              />
            </div>

            <div className="model-routing-switch-row">
              <div className="model-routing-switch-text">
                <Text strong>风险样本由备用核验</Text>
                <div className="model-routing-switch-desc">
                  高风险证据核验显式使用备用模型；核验失败时保留初审结论并转人工。
                </div>
              </div>
              <Switch
                checked={verifyWithFallback}
                disabled={saving}
                onChange={(checked) => {
                  setVerifyWithFallback(checked);
                  setFormError(null);
                }}
              />
            </div>

            {formError && <Alert type="error" showIcon message={formError} />}

            <div className="model-routing-footer">
              {updatedAt ? (
                <Text type="secondary" style={{ fontSize: 12 }}>
                  上次更新于 {updatedAt}
                </Text>
              ) : (
                <span />
              )}
              <Button
                type="primary"
                icon={<SaveOutlined />}
                loading={saving}
                disabled={saving}
                onClick={() => void handleSave()}
              >
                保存路由
              </Button>
            </div>
          </>
        )}
      </Space>
    </Card>
  );
}
