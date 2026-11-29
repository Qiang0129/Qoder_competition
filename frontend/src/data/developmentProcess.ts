/** 仅保存公开开发记录元数据；图片在进入图库或查看原图时按需请求。 */
export type DevelopmentScreenshot = {
  id: string;
  title: string;
  author: 'xq' | 'xhq' | 'zfr';
  authorLabel: string;
  topic?: string;
  imagePath: string;
  thumbnailPath: string;
  width: number;
  height: number;
  downloadName: string;
};

// 补充截图按 xq1 至 xq4 置顶，其后保留原压缩包的主题与编号顺序。
export const DEVELOPMENT_SCREENSHOTS: readonly DevelopmentScreenshot[] = [
  {
    "id": "xq-01",
    "title": "开发记录 1",
    "author": "xq",
    "authorLabel": "xq 开发过程",
    "imagePath": "development-process/images/xq-01.png",
    "thumbnailPath": "development-process/thumbnails/xq-01.webp",
    "width": 786,
    "height": 28065,
    "downloadName": "xq1.png"
  },
  {
    "id": "xq-02",
    "title": "开发记录 2",
    "author": "xq",
    "authorLabel": "xq 开发过程",
    "imagePath": "development-process/images/xq-02.png",
    "thumbnailPath": "development-process/thumbnails/xq-02.webp",
    "width": 776,
    "height": 28085,
    "downloadName": "xq2.png"
  },
  {
    "id": "xq-03",
    "title": "开发记录 3",
    "author": "xq",
    "authorLabel": "xq 开发过程",
    "imagePath": "development-process/images/xq-03.png",
    "thumbnailPath": "development-process/thumbnails/xq-03.webp",
    "width": 786,
    "height": 28092,
    "downloadName": "xq3.png"
  },
  {
    "id": "xq-04",
    "title": "开发记录 4",
    "author": "xq",
    "authorLabel": "xq 开发过程",
    "imagePath": "development-process/images/xq-04.png",
    "thumbnailPath": "development-process/thumbnails/xq-04.webp",
    "width": 778,
    "height": 5435,
    "downloadName": "xq4.png"
  },
  {
    "id": "xhq-01",
    "title": "项目历史会话列表与版本信息",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "会话总览",
    "imagePath": "development-process/images/xhq-01.png",
    "thumbnailPath": "development-process/thumbnails/xhq-01.webp",
    "width": 2160,
    "height": 1080,
    "downloadName": "xhq-01_项目历史会话列表与版本信息.png"
  },
  {
    "id": "xhq-02",
    "title": "QoderAgent架构方案与启动界面",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "QoderAgent架构替换与Runtime重构",
    "imagePath": "development-process/images/xhq-02.png",
    "thumbnailPath": "development-process/thumbnails/xhq-02.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-01_QoderAgent架构方案与启动界面.png"
  },
  {
    "id": "xhq-03",
    "title": "QoderAgent架构探讨与结论",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "QoderAgent架构替换与Runtime重构",
    "imagePath": "development-process/images/xhq-03.png",
    "thumbnailPath": "development-process/thumbnails/xhq-03.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-02_QoderAgent架构探讨与结论.png"
  },
  {
    "id": "xhq-04",
    "title": "Runtime重构编码启动与代码修改",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "QoderAgent架构替换与Runtime重构",
    "imagePath": "development-process/images/xhq-04.png",
    "thumbnailPath": "development-process/thumbnails/xhq-04.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-03_Runtime重构编码启动与代码修改.png"
  },
  {
    "id": "xhq-05",
    "title": "Runtime核心实现与工具调用",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "QoderAgent架构替换与Runtime重构",
    "imagePath": "development-process/images/xhq-05.png",
    "thumbnailPath": "development-process/thumbnails/xhq-05.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-04_Runtime核心实现与工具调用.png"
  },
  {
    "id": "xhq-06",
    "title": "Runtime联调验证与测试过程",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "QoderAgent架构替换与Runtime重构",
    "imagePath": "development-process/images/xhq-06.png",
    "thumbnailPath": "development-process/thumbnails/xhq-06.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-05_Runtime联调验证与测试过程.png"
  },
  {
    "id": "xhq-07",
    "title": "Runtime重构完成总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "QoderAgent架构替换与Runtime重构",
    "imagePath": "development-process/images/xhq-07.png",
    "thumbnailPath": "development-process/thumbnails/xhq-07.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-06_Runtime重构完成总结.png"
  },
  {
    "id": "xhq-08",
    "title": "租约心跳与Prompt防护优化启动",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "租约心跳与Prompt安全防护",
    "imagePath": "development-process/images/xhq-08.png",
    "thumbnailPath": "development-process/thumbnails/xhq-08.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-01_租约心跳与Prompt防护优化启动.png"
  },
  {
    "id": "xhq-09",
    "title": "租约心跳与安全参数实现细节",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "租约心跳与Prompt安全防护",
    "imagePath": "development-process/images/xhq-09.png",
    "thumbnailPath": "development-process/thumbnails/xhq-09.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-02_租约心跳与安全参数实现细节.png"
  },
  {
    "id": "xhq-10",
    "title": "租约心跳与安全防护验证总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "租约心跳与Prompt安全防护",
    "imagePath": "development-process/images/xhq-10.png",
    "thumbnailPath": "development-process/thumbnails/xhq-10.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-03_租约心跳与安全防护验证总结.png"
  },
  {
    "id": "xhq-11",
    "title": "AI审核核心任务设计与启动",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "租约心跳与Prompt安全防护",
    "imagePath": "development-process/images/xhq-11.png",
    "thumbnailPath": "development-process/thumbnails/xhq-11.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-04_AI审核核心任务设计与启动.png"
  },
  {
    "id": "xhq-12",
    "title": "AI审核核心模块编码过程",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "租约心跳与Prompt安全防护",
    "imagePath": "development-process/images/xhq-12.png",
    "thumbnailPath": "development-process/thumbnails/xhq-12.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-05_AI审核核心模块编码过程.png"
  },
  {
    "id": "xhq-13",
    "title": "AI审核核心任务完成总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "租约心跳与Prompt安全防护",
    "imagePath": "development-process/images/xhq-13.png",
    "thumbnailPath": "development-process/thumbnails/xhq-13.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-06_AI审核核心任务完成总结.png"
  },
  {
    "id": "xhq-14",
    "title": "离线AB规则评估编码启动",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "离线AB规则评估与演示功能增强",
    "imagePath": "development-process/images/xhq-14.png",
    "thumbnailPath": "development-process/thumbnails/xhq-14.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-01_离线AB规则评估编码启动.png"
  },
  {
    "id": "xhq-15",
    "title": "评估后端服务与规则对比实现",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "离线AB规则评估与演示功能增强",
    "imagePath": "development-process/images/xhq-15.png",
    "thumbnailPath": "development-process/thumbnails/xhq-15.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-02_评估后端服务与规则对比实现.png"
  },
  {
    "id": "xhq-16",
    "title": "单测运行与前端构建验证",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "离线AB规则评估与演示功能增强",
    "imagePath": "development-process/images/xhq-16.png",
    "thumbnailPath": "development-process/thumbnails/xhq-16.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-03_单测运行与前端构建验证.png"
  },
  {
    "id": "xhq-17",
    "title": "离线AB评估Git提交与总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "离线AB规则评估与演示功能增强",
    "imagePath": "development-process/images/xhq-17.png",
    "thumbnailPath": "development-process/thumbnails/xhq-17.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-04_离线AB评估Git提交与总结.png"
  },
  {
    "id": "xhq-18",
    "title": "AI审核优化与路线图启动",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "AI审核核心优化与预审快照",
    "imagePath": "development-process/images/xhq-18.png",
    "thumbnailPath": "development-process/thumbnails/xhq-18.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-01_AI审核优化与路线图启动.png"
  },
  {
    "id": "xhq-19",
    "title": "预审结果完整快照设计实现",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "AI审核核心优化与预审快照",
    "imagePath": "development-process/images/xhq-19.png",
    "thumbnailPath": "development-process/thumbnails/xhq-19.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-02_预审结果完整快照设计实现.png"
  },
  {
    "id": "xhq-20",
    "title": "代码改动与测试验证过程",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "AI审核核心优化与预审快照",
    "imagePath": "development-process/images/xhq-20.png",
    "thumbnailPath": "development-process/thumbnails/xhq-20.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-03_代码改动与测试验证过程.png"
  },
  {
    "id": "xhq-21",
    "title": "Git同步确认与阶段总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "AI审核核心优化与预审快照",
    "imagePath": "development-process/images/xhq-21.png",
    "thumbnailPath": "development-process/thumbnails/xhq-21.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-04_Git同步确认与阶段总结.png"
  },
  {
    "id": "xhq-22",
    "title": "续接开发任务与启动界面",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "三端工作台看板与口径提示优化",
    "imagePath": "development-process/images/xhq-22.png",
    "thumbnailPath": "development-process/thumbnails/xhq-22.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-01_续接开发任务与启动界面.png"
  },
  {
    "id": "xhq-23",
    "title": "三端看板CardHint组件编码",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "三端工作台看板与口径提示优化",
    "imagePath": "development-process/images/xhq-23.png",
    "thumbnailPath": "development-process/thumbnails/xhq-23.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-02_三端看板CardHint组件编码.png"
  },
  {
    "id": "xhq-24",
    "title": "前端构建与Vite热更新验证",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "三端工作台看板与口径提示优化",
    "imagePath": "development-process/images/xhq-24.png",
    "thumbnailPath": "development-process/thumbnails/xhq-24.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-03_前端构建与Vite热更新验证.png"
  },
  {
    "id": "xhq-25",
    "title": "三端看板口径提示交付总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "三端工作台看板与口径提示优化",
    "imagePath": "development-process/images/xhq-25.png",
    "thumbnailPath": "development-process/thumbnails/xhq-25.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-04_三端看板口径提示交付总结.png"
  },
  {
    "id": "xhq-26",
    "title": "文档定位与AGENTS规范梳理",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "项目文档体系与规范治理",
    "imagePath": "development-process/images/xhq-26.png",
    "thumbnailPath": "development-process/thumbnails/xhq-26.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-01_文档定位与AGENTS规范梳理.png"
  },
  {
    "id": "xhq-27",
    "title": "文档治理执行与归档改动",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "项目文档体系与规范治理",
    "imagePath": "development-process/images/xhq-27.png",
    "thumbnailPath": "development-process/thumbnails/xhq-27.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-02_文档治理执行与归档改动.png"
  },
  {
    "id": "xhq-28",
    "title": "文档修改提交与状态总结",
    "author": "xhq",
    "authorLabel": "xhq 开发过程",
    "topic": "项目文档体系与规范治理",
    "imagePath": "development-process/images/xhq-28.png",
    "thumbnailPath": "development-process/thumbnails/xhq-28.webp",
    "width": 2160,
    "height": 1620,
    "downloadName": "xhq-03_文档修改提交与状态总结.png"
  },
  {
    "id": "zfr-01",
    "title": "开发记录 1",
    "author": "zfr",
    "authorLabel": "zfr 开发过程",
    "imagePath": "development-process/images/zfr-01.png",
    "thumbnailPath": "development-process/thumbnails/zfr-01.webp",
    "width": 991,
    "height": 29040,
    "downloadName": "zfr-num1.png"
  },
  {
    "id": "zfr-02",
    "title": "开发记录 2",
    "author": "zfr",
    "authorLabel": "zfr 开发过程",
    "imagePath": "development-process/images/zfr-02.png",
    "thumbnailPath": "development-process/thumbnails/zfr-02.webp",
    "width": 995,
    "height": 29108,
    "downloadName": "zfr-num2.png"
  },
  {
    "id": "zfr-03",
    "title": "开发记录 3",
    "author": "zfr",
    "authorLabel": "zfr 开发过程",
    "imagePath": "development-process/images/zfr-03.png",
    "thumbnailPath": "development-process/thumbnails/zfr-03.webp",
    "width": 994,
    "height": 7936,
    "downloadName": "zfr-num3.png"
  }
];

export const DEVELOPMENT_SCREENSHOT_COUNT = DEVELOPMENT_SCREENSHOTS.length;
