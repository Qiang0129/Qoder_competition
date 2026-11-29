import test from 'node:test';
import assert from 'node:assert/strict';
import {
  clampDevelopmentGalleryZoom,
  getDevelopmentGalleryImageWidth,
  getDevelopmentGalleryIndex,
} from '../src/utils/developmentProcessGallery.ts';

test('过程截图：首尾不循环，单张记录保持在原位', () => {
  assert.equal(getDevelopmentGalleryIndex(0, -1, 31), 0);
  assert.equal(getDevelopmentGalleryIndex(30, 1, 31), 30);
  assert.equal(getDevelopmentGalleryIndex(27, 1, 31), 28);
  assert.equal(getDevelopmentGalleryIndex(28, -1, 31), 27);
  assert.equal(getDevelopmentGalleryIndex(0, 1, 1), 0);
  assert.equal(getDevelopmentGalleryIndex(0, -1, 1), 0);
});

test('过程截图：空集合及失效索引不会越界', () => {
  assert.equal(getDevelopmentGalleryIndex(0, 1, 0), null);
  assert.equal(getDevelopmentGalleryIndex(0, 1, Number.NaN), null);
  assert.equal(getDevelopmentGalleryIndex(100, 1, 31), 30);
  assert.equal(getDevelopmentGalleryIndex(-100, -1, 31), 0);
  assert.equal(getDevelopmentGalleryIndex(Number.NaN, 0, 31), 0);
});

test('过程截图：连续缩放限制在可读边界，无效值恢复适配宽度', () => {
  assert.equal(clampDevelopmentGalleryZoom(0.25), 0.5);
  assert.equal(clampDevelopmentGalleryZoom(4), 3);
  assert.equal(clampDevelopmentGalleryZoom(1.75), 1.75);
  assert.equal(clampDevelopmentGalleryZoom(Number.NaN), 1);
  assert.equal(clampDevelopmentGalleryZoom(Number.POSITIVE_INFINITY), 1);
});

test('过程截图：长图按宽度适配，放大保持原始比例并允许横向滚动', () => {
  const width = getDevelopmentGalleryImageWidth(991, 390, 1);
  assert.equal(width, 358);
  assert.ok((29108 / 991) * width > 10000);
  assert.equal(getDevelopmentGalleryImageWidth(991, 390, 2), 716);
  assert.equal(getDevelopmentGalleryImageWidth(991, 1400, 1), 991);
  assert.equal(getDevelopmentGalleryImageWidth(2160, 0, 1), 1);
});
