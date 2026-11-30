import { ApiError, apiRequest, buildApiUrl, getAuthToken } from './client';
import type {
  CreateExportRequest,
  ExportJob,
  ExportOverview,
  ExportTaskOptions,
} from '../types/export';

export type DownloadExportResult =
  | { kind: 'confirmed'; job: ExportJob }
  | { kind: 'browser-download-started' }
  | { kind: 'cancelled' };

function parseFilename(contentDisposition: string | null) {
  if (!contentDisposition) return null;

  const utf8Match = contentDisposition.match(/filename\*=UTF-8''([^;]+)/i);
  if (utf8Match?.[1]) {
    try {
      return decodeURIComponent(utf8Match[1].replace(/"/g, ''));
    } catch {
      return utf8Match[1].replace(/"/g, '');
    }
  }

  const plainMatch = contentDisposition.match(/filename="?([^";]+)"?/i);
  return plainMatch?.[1] ?? null;
}

async function throwDownloadError(response: Response): Promise<never> {
  const contentType = response.headers.get('content-type') ?? '';
  const payload = contentType.includes('application/json')
    ? await response.json()
    : await response.text();
  throw new ApiError(response.status, response.statusText, payload);
}

function triggerBrowserDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.rel = 'noopener';
  link.style.display = 'none';
  document.body.appendChild(link);
  link.click();
  link.remove();
  // 留足时间让浏览器下载管理器读取 Blob，避免过早释放导致下载失败。
  window.setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

export const exportApi = {
  listExports(): Promise<ExportJob[]> {
    return apiRequest<ExportJob[]>('/exports');
  },

  getOverview(): Promise<ExportOverview> {
    return apiRequest<ExportOverview>('/exports/overview');
  },

  getTaskOptions(taskId: string): Promise<ExportTaskOptions> {
    return apiRequest<ExportTaskOptions>(`/exports/tasks/${taskId}/options`);
  },

  createExport(payload: CreateExportRequest): Promise<ExportJob> {
    return apiRequest<ExportJob>('/exports', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  startExport(exportId: string): Promise<ExportJob> {
    return apiRequest<ExportJob>(`/exports/${exportId}/start`, {
      method: 'POST',
    });
  },

  completeExport(exportId: string): Promise<ExportJob> {
    return apiRequest<ExportJob>(`/exports/${exportId}/complete`, {
      method: 'POST',
    });
  },

  failExport(exportId: string, errorSummary?: string): Promise<ExportJob> {
    return apiRequest<ExportJob>(`/exports/${exportId}/fail`, {
      method: 'POST',
      body: JSON.stringify({ errorSummary }),
    });
  },

  async downloadExport(exportId: string, suggestedFilename?: string): Promise<DownloadExportResult> {
    const headers = new Headers();
    const token = getAuthToken();
    if (token) {
      headers.set('Authorization', `Bearer ${token}`);
    }

    const response = await fetch(buildApiUrl(`/exports/${exportId}/download`), { headers });
    if (!response.ok) {
      await throwDownloadError(response);
    }

    const blob = await response.blob();
    const filename =
      parseFilename(response.headers.get('content-disposition')) ??
      suggestedFilename ??
      `export-${exportId}`;

    // 默认走浏览器标准下载通道，避免异步 fetch 后 showSaveFilePicker 手势失效或绕过下载管理器。
    triggerBrowserDownload(blob, filename);

    try {
      const job = await apiRequest<ExportJob>(`/exports/${exportId}/download/confirm`, {
        method: 'POST',
      });
      return { kind: 'confirmed', job };
    } catch {
      return { kind: 'browser-download-started' };
    }
  },
};
