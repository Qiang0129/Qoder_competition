import {
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type KeyboardEvent,
} from 'react';
import {
  ArrowLeftOutlined,
  ColumnWidthOutlined,
  DownloadOutlined,
  LeftOutlined,
  LoadingOutlined,
  MinusOutlined,
  PictureOutlined,
  PlusOutlined,
  ReloadOutlined,
  RightOutlined,
} from '@ant-design/icons';
import { buildPublicUrl } from '../api/client';
import { DEVELOPMENT_SCREENSHOTS, type DevelopmentScreenshot } from '../data/developmentProcess';
import {
  clampDevelopmentGalleryZoom,
  DEVELOPMENT_GALLERY_ZOOM_MAX,
  DEVELOPMENT_GALLERY_ZOOM_MIN,
  DEVELOPMENT_GALLERY_ZOOM_STEP,
  getDevelopmentGalleryImageWidth,
  getDevelopmentGalleryIndex,
} from '../utils/developmentProcessGallery';
import '../styles/development-process-gallery.css';

type DevelopmentProcessArchive = {
  id: string;
  label: string;
  fileUrl: string;
  downloadName: string;
};

type DevelopmentProcessGalleryProps = {
  archives: readonly DevelopmentProcessArchive[];
  onDownloadArchive: (id: string) => void;
};

export default function DevelopmentProcessGallery({
  archives,
  onDownloadArchive,
}: DevelopmentProcessGalleryProps) {
  const rootRef = useRef<HTMLElement | null>(null);
  const lastSelectedIdRef = useRef<string | null>(null);
  const [selectedIndex, setSelectedIndex] = useState<number | null>(null);
  const screenshots = DEVELOPMENT_SCREENSHOTS;
  const selectedScreenshot = selectedIndex === null ? undefined : screenshots[selectedIndex];

  useLayoutEffect(() => {
    const root = rootRef.current;
    if (selectedScreenshot) {
      const previewBody = root?.closest<HTMLElement>('.landing-docs-preview-body');
      if (previewBody) {
        previewBody.scrollTop = 0;
        previewBody.scrollLeft = 0;
      }
      // 小屏使用页面滚动；全屏只复位阅读容器，避免改变背景页面位置。
      if (!root?.closest('.landing-docs-preview.is-fullscreen, .landing-docs-preview:fullscreen')) {
        root?.scrollIntoView({ block: 'start', inline: 'nearest', behavior: 'instant' });
      }
      return;
    }
    if (!lastSelectedIdRef.current) {
      return;
    }

    const card = root?.querySelector<HTMLButtonElement>(
      `[data-screenshot-id="${lastSelectedIdRef.current}"]`,
    );
    card?.focus({ preventScroll: true });
    card?.scrollIntoView({ block: 'nearest' });
  }, [selectedScreenshot]);

  const selectScreenshot = (index: number) => {
    const screenshot = screenshots[index];
    if (!screenshot) {
      return;
    }

    lastSelectedIdRef.current = screenshot.id;
    setSelectedIndex(index);
  };

  const moveScreenshot = (offset: number) => {
    if (selectedIndex === null) {
      return;
    }

    const nextIndex = getDevelopmentGalleryIndex(selectedIndex, offset, screenshots.length);
    if (nextIndex !== null && nextIndex !== selectedIndex) {
      selectScreenshot(nextIndex);
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLElement>) => {
    if (!selectedScreenshot || event.altKey || event.ctrlKey || event.metaKey) {
      return;
    }
    const target = event.target;
    if (target instanceof HTMLElement && target.closest('input, textarea, select, [contenteditable="true"]')) {
      return;
    }
    if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
      event.preventDefault();
      moveScreenshot(event.key === 'ArrowLeft' ? -1 : 1);
    }
  };

  return (
    <section
      ref={rootRef}
      className={`development-process-gallery${selectedScreenshot ? ' is-reading' : ''}`}
      aria-label="开发过程截图图库"
      onKeyDown={handleKeyDown}
      data-gallery-mode={selectedScreenshot ? 'reader' : 'overview'}
    >
      {selectedScreenshot && selectedIndex !== null ? (
        <ScreenshotReader
          key={selectedScreenshot.id}
          screenshot={selectedScreenshot}
          index={selectedIndex}
          total={screenshots.length}
          onBack={() => setSelectedIndex(null)}
          onPrevious={() => moveScreenshot(-1)}
          onNext={() => moveScreenshot(1)}
        />
      ) : (
        <>
          <div className="development-process-gallery-summary">
            <div>
              <h3>开发过程截图</h3>
              <p>{screenshots.length} 张记录，xq 截图在前，其后按原主题与编号顺序展示。点击截图查看完整原图。</p>
              <p>截图记录历史开发过程，界面与配置以当前系统为准。</p>
              <p>两份原 ZIP 包含原有 31 张记录；新增 4 张 xq 截图可在大图中下载原图。</p>
            </div>
            <span className="development-process-gallery-count">{screenshots.length} 张</span>
          </div>
          <div className="development-process-gallery-archives" aria-label="原始开发记录压缩包">
            {archives.map((archive) => (
              <button
                key={archive.id}
                type="button"
                className="development-process-gallery-button"
                title={archive.downloadName}
                onClick={() => onDownloadArchive(archive.id)}
              >
                <DownloadOutlined />
                下载 {archive.label} 原 ZIP
              </button>
            ))}
          </div>
          <div className="development-process-gallery-grid">
            {screenshots.map((screenshot, index) => (
              <button
                key={screenshot.id}
                type="button"
                className="development-process-gallery-card"
                data-screenshot-id={screenshot.id}
                aria-label={`预览第 ${index + 1} 张：${screenshot.authorLabel}，${screenshot.title}`}
                onClick={() => selectScreenshot(index)}
              >
                <ScreenshotThumbnail screenshot={screenshot} />
                <span className="development-process-gallery-card-content">
                  <span className="development-process-gallery-card-meta">
                    <span className={`development-process-gallery-author is-${screenshot.author}`}>
                      {screenshot.authorLabel}
                    </span>
                    <span>{String(index + 1).padStart(2, '0')}</span>
                  </span>
                  <strong>{screenshot.title}</strong>
                  <span className="development-process-gallery-topic">
                    {screenshot.topic ?? '开发过程记录'}
                  </span>
                  {screenshot.height / screenshot.width >= 4 ? (
                    <span className="development-process-gallery-long-image">长图 · 完整滚动预览</span>
                  ) : null}
                </span>
              </button>
            ))}
          </div>
          <p className="development-process-gallery-hint">长图保留完整内容，打开后可纵向滚动、缩放或下载原图。</p>
        </>
      )}
    </section>
  );
}

function ScreenshotThumbnail({ screenshot }: { screenshot: DevelopmentScreenshot }) {
  const [failed, setFailed] = useState(false);

  return (
    <span className="development-process-gallery-thumbnail">
      {failed ? (
        <span className="development-process-gallery-thumbnail-fallback">
          <PictureOutlined />
          缩略图暂不可用，点击查看原图
        </span>
      ) : (
        <img
          src={buildPublicUrl(screenshot.thumbnailPath)}
          alt=""
          width={640}
          height={400}
          loading="lazy"
          decoding="async"
          onError={() => setFailed(true)}
        />
      )}
    </span>
  );
}

function ScreenshotReader({
  screenshot,
  index,
  total,
  onBack,
  onPrevious,
  onNext,
}: {
  screenshot: DevelopmentScreenshot;
  index: number;
  total: number;
  onBack: () => void;
  onPrevious: () => void;
  onNext: () => void;
}) {
  const backRef = useRef<HTMLButtonElement | null>(null);
  const viewportRef = useRef<HTMLDivElement | null>(null);
  const pendingScrollRef = useRef<{ left: number; top: number } | null>(null);
  const downloadAbortRef = useRef<AbortController | null>(null);
  const [viewportWidth, setViewportWidth] = useState(0);
  const [zoom, setZoom] = useState(1);
  const [attempt, setAttempt] = useState(0);
  const [isDownloading, setIsDownloading] = useState(false);
  const [downloadError, setDownloadError] = useState<string | null>(null);
  const imageUrl = buildPublicUrl(screenshot.imagePath);
  const imageWidth = getDevelopmentGalleryImageWidth(screenshot.width, viewportWidth, zoom);
  const canvasWidth = Math.max(viewportWidth, imageWidth + 32);

  useEffect(() => {
    backRef.current?.focus({ preventScroll: true });
    return () => downloadAbortRef.current?.abort();
  }, []);

  useLayoutEffect(() => {
    const viewport = viewportRef.current;
    if (!viewport) {
      return;
    }

    const measure = () => setViewportWidth(viewport.clientWidth);
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(viewport);
    return () => observer.disconnect();
  }, []);

  useLayoutEffect(() => {
    const viewport = viewportRef.current;
    const pendingScroll = pendingScrollRef.current;
    if (!viewport || !pendingScroll) {
      return;
    }

    viewport.scrollLeft = Math.max(0, pendingScroll.left);
    viewport.scrollTop = Math.max(0, pendingScroll.top);
    pendingScrollRef.current = null;
  }, [imageWidth]);

  const changeZoom = (nextValue: number) => {
    const nextZoom = clampDevelopmentGalleryZoom(nextValue);
    const viewport = viewportRef.current;
    if (nextZoom === zoom) {
      return;
    }

    if (viewport && imageWidth > 0) {
      // 缩放保留当前阅读位置；长图读到中部时不会跳回顶部。
      const nextWidth = getDevelopmentGalleryImageWidth(screenshot.width, viewportWidth, nextZoom);
      const nextCanvasWidth = Math.max(viewportWidth, nextWidth + 32);
      const oldImageLeft = (canvasWidth - imageWidth) / 2;
      const nextImageLeft = (nextCanvasWidth - nextWidth) / 2;
      const ratio = nextWidth / imageWidth;
      pendingScrollRef.current = {
        left: nextImageLeft + (viewport.scrollLeft + viewport.clientWidth / 2 - oldImageLeft) * ratio - viewport.clientWidth / 2,
        top: 16 + (viewport.scrollTop + viewport.clientHeight / 2 - 16) * ratio - viewport.clientHeight / 2,
      };
    }
    setZoom(nextZoom);
  };

  const downloadScreenshot = async () => {
    if (downloadAbortRef.current) {
      return;
    }

    const controller = new AbortController();
    downloadAbortRef.current = controller;
    setIsDownloading(true);
    setDownloadError(null);
    try {
      const response = await fetch(imageUrl, { signal: controller.signal });
      if (!response.ok) {
        throw new Error('原图下载失败，请重试。');
      }
      const blob = await response.blob();
      if (controller.signal.aborted) {
        return;
      }
      const link = document.createElement('a');
      const objectUrl = URL.createObjectURL(blob);
      link.href = objectUrl;
      link.download = screenshot.downloadName;
      document.body.appendChild(link);
      link.click();
      link.remove();
      window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
    } catch (error) {
      if (!controller.signal.aborted) {
        setDownloadError(error instanceof Error ? error.message : '原图下载失败，请重试。');
      }
    } finally {
      if (!controller.signal.aborted) {
        setIsDownloading(false);
        downloadAbortRef.current = null;
      }
    }
  };

  return (
    <div className="development-process-gallery-reader">
      <div className="development-process-gallery-reader-navigation">
        <button ref={backRef} type="button" className="development-process-gallery-button" onClick={onBack}>
          <ArrowLeftOutlined />
          返回图库
        </button>
        <div className="development-process-gallery-pagination" aria-label="截图翻页">
          <button
            type="button"
            className="development-process-gallery-icon-button"
            aria-label="上一张截图"
            disabled={index === 0}
            onClick={onPrevious}
          >
            <LeftOutlined />
          </button>
          <span aria-live="polite">第 {index + 1} / {total} 张</span>
          <button
            type="button"
            className="development-process-gallery-icon-button"
            aria-label="下一张截图"
            disabled={index === total - 1}
            onClick={onNext}
          >
            <RightOutlined />
          </button>
        </div>
      </div>
      <div className="development-process-gallery-reader-heading">
        <span className={`development-process-gallery-author is-${screenshot.author}`}>{screenshot.authorLabel}</span>
        <h3>{screenshot.title}</h3>
        {screenshot.topic ? <p>{screenshot.topic}</p> : null}
      </div>
      <div className="development-process-gallery-reader-tools" aria-label="截图阅读工具">
        <div className="development-process-gallery-zoom">
          <button
            type="button"
            className="development-process-gallery-icon-button"
            aria-label="缩小截图"
            disabled={zoom <= DEVELOPMENT_GALLERY_ZOOM_MIN}
            onClick={() => changeZoom(zoom - DEVELOPMENT_GALLERY_ZOOM_STEP)}
          >
            <MinusOutlined />
          </button>
          <output aria-label="截图缩放比例">{Math.round(zoom * 100)}%</output>
          <button
            type="button"
            className="development-process-gallery-icon-button"
            aria-label="放大截图"
            disabled={zoom >= DEVELOPMENT_GALLERY_ZOOM_MAX}
            onClick={() => changeZoom(zoom + DEVELOPMENT_GALLERY_ZOOM_STEP)}
          >
            <PlusOutlined />
          </button>
          <button type="button" className="development-process-gallery-button" onClick={() => changeZoom(1)}>
            <ColumnWidthOutlined />
            适配宽度
          </button>
        </div>
        <button
          type="button"
          className="development-process-gallery-button"
          disabled={isDownloading}
          onClick={() => void downloadScreenshot()}
        >
          {isDownloading ? <LoadingOutlined spin /> : <DownloadOutlined />}
          {isDownloading ? '正在下载' : '下载原图'}
        </button>
      </div>
      {downloadError ? <p className="development-process-gallery-error" role="alert">{downloadError}</p> : null}
      <div
        ref={viewportRef}
        className="development-process-gallery-viewport"
        tabIndex={0}
        aria-label={`${screenshot.title} 原图阅读区域，可滚动查看完整内容`}
      >
        <ScreenshotImage
          key={`${screenshot.id}-${attempt}`}
          screenshot={screenshot}
          imageUrl={attempt === 0 ? imageUrl : `${imageUrl}?retry=${attempt}`}
          imageWidth={imageWidth}
          canvasWidth={canvasWidth}
          onRetry={() => setAttempt((value) => value + 1)}
        />
      </div>
      <p className="development-process-gallery-hint">完整原图可纵向滚动阅读，放大后可横向滚动；左右方向键可切换截图。</p>
    </div>
  );
}

function ScreenshotImage({
  screenshot,
  imageUrl,
  imageWidth,
  canvasWidth,
  onRetry,
}: {
  screenshot: DevelopmentScreenshot;
  imageUrl: string;
  imageWidth: number;
  canvasWidth: number;
  onRetry: () => void;
}) {
  const [status, setStatus] = useState<'loading' | 'success' | 'error'>('loading');

  return (
    <>
      {status !== 'success' ? (
        <div className="development-process-gallery-image-state" role={status === 'error' ? 'alert' : 'status'}>
          {status === 'error' ? (
            <>
              <PictureOutlined />
              <p>原图暂时无法加载，请重试。</p>
              <button type="button" className="development-process-gallery-button" onClick={onRetry}>
                <ReloadOutlined />
                重新加载原图
              </button>
            </>
          ) : (
            <><LoadingOutlined spin /><span>正在加载原图</span></>
          )}
        </div>
      ) : null}
      <div
        className="development-process-gallery-image-canvas"
        style={{ width: canvasWidth, display: status === 'success' ? undefined : 'none' }}
      >
        <img
          src={imageUrl}
          alt={`${screenshot.authorLabel}：${screenshot.title}`}
          width={screenshot.width}
          height={screenshot.height}
          style={{ width: imageWidth, height: 'auto' }}
          draggable={false}
          decoding="async"
          onLoad={() => setStatus('success')}
          onError={() => setStatus('error')}
        />
      </div>
    </>
  );
}
