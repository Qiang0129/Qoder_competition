import type { AiModelModelsRequest } from '../../types/aiReview';

interface ModelListForm {
  apiBaseUrl: string;
  useFullUrl: boolean;
  apiKey: string;
}

/** 只提交连接字段；新建、复制和旧接口占位 ID 不能借用已有配置的密钥。 */
export function buildModelListRequest(
  form: ModelListForm,
  editingConfigId?: string,
): AiModelModelsRequest {
  const normalizedId = editingConfigId?.trim();
  const configId = normalizedId && /^[1-9]\d*$/.test(normalizedId) ? normalizedId : undefined;

  return {
    apiBaseUrl: form.apiBaseUrl.trim(),
    useFullUrl: form.useFullUrl,
    apiKey: form.apiKey.trim() || undefined,
    ...(configId ? { configId } : {}),
  };
}
