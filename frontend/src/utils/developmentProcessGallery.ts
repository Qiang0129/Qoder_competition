export const DEVELOPMENT_GALLERY_ZOOM_MIN = 0.5;
export const DEVELOPMENT_GALLERY_ZOOM_MAX = 3;
export const DEVELOPMENT_GALLERY_ZOOM_STEP = 0.25;

export function clampDevelopmentGalleryZoom(value: number) {
  if (!Number.isFinite(value)) {
    return 1;
  }

  return Math.min(DEVELOPMENT_GALLERY_ZOOM_MAX, Math.max(DEVELOPMENT_GALLERY_ZOOM_MIN, value));
}

/** 首尾停留在当前截图，不循环到另一位开发人员的记录。 */
export function getDevelopmentGalleryIndex(currentIndex: number, offset: number, screenshotCount: number) {
  if (!Number.isFinite(screenshotCount) || screenshotCount <= 0) {
    return null;
  }

  const lastIndex = Math.max(0, Math.trunc(screenshotCount) - 1);
  const safeCurrentIndex = Number.isFinite(currentIndex) ? Math.trunc(currentIndex) : 0;
  const safeOffset = Number.isFinite(offset) ? Math.trunc(offset) : 0;
  return Math.min(lastIndex, Math.max(0, safeCurrentIndex + safeOffset));
}

/** 只按可读宽度适配；超长截图的高度始终随原始比例完整展开。 */
export function getDevelopmentGalleryImageWidth(imageWidth: number, viewportWidth: number, zoom: number) {
  const availableWidth = Math.max(1, viewportWidth - 32);
  return Math.max(1, Math.min(imageWidth, availableWidth)) * clampDevelopmentGalleryZoom(zoom);
}
