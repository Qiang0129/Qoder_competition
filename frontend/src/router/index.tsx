import { Navigate, Route, Routes } from 'react-router-dom';

import AppLayout from '../layouts/AppLayout';

import { AboutPlaceholder, DocsPlaceholder, Landing, Login, NotFound } from '../pages';
import {
  AnswerPage,
  Drafts,
  LabelerOverview,
  MyTasks,
  ReturnedItems,
  TaskMarket,
} from '../pages/labeler';
import {
  OwnerAiReview,
  OwnerDashboard,
  OwnerDatasets,
  OwnerExport,
  OwnerReview,
  OwnerTasks,
  OwnerTemplateDesigner,
  OwnerTemplates,
} from '../pages/owner';
import {
  ReviewerAi,
  ReviewerAiWorkbench,
  ReviewerDisputes,
  ReviewerOverview,
} from '../pages/reviewer';
import { AppearanceSettings } from '../pages/settings';
import ModelSettings from '../pages/aiReviewer/ModelSettings';
import AiReviewerDashboard from '../pages/aiReviewer/AiReviewerDashboard';
import AiPreReviewQueue from '../pages/aiReviewer/AiPreReviewQueue';

export function AppRoutes() {
  return (
    <Routes>
      <Route path="/" element={<Landing />} />
      <Route path="/docs" element={<DocsPlaceholder />} />
      <Route path="/about" element={<AboutPlaceholder />} />
      <Route path="/login" element={<Login />} />

      <Route element={<AppLayout />}>
        {/* Owner 端:计划书 4.1 / 4.2 / 4.4 / 4.5 / 4.6 */}
        <Route path="/owner" element={<Navigate to="/owner/tasks" replace />} />
        <Route path="/owner/tasks" element={<OwnerTasks />} />
        <Route path="/owner/templates" element={<OwnerTemplates />} />
        <Route path="/owner/templates/designer" element={<OwnerTemplateDesigner />} />
        <Route path="/owner/datasets" element={<OwnerDatasets />} />
        <Route path="/owner/ai-review" element={<OwnerAiReview />} />
        <Route path="/owner/review" element={<OwnerReview />} />
        <Route path="/owner/dashboard" element={<OwnerDashboard />} />
        <Route path="/owner/export" element={<OwnerExport />} />
        <Route path="/owner/settings/model" element={<ModelSettings />} />

        {/* Labeler 端:计划书 4.3 */}
        <Route path="/labeler" element={<LabelerOverview />} />
        <Route path="/labeler/market" element={<TaskMarket />} />
        <Route path="/labeler/my-tasks" element={<MyTasks />} />
        <Route path="/labeler/drafts" element={<Drafts />} />
        <Route path="/labeler/returned" element={<ReturnedItems />} />
        <Route path="/labeler/answer/:assignmentId" element={<AnswerPage />} />

        <Route path="/reviewer" element={<ReviewerOverview />} />
        <Route path="/reviewer/queue" element={<Navigate to="/reviewer/ai" replace />} />
        <Route path="/reviewer/ai" element={<ReviewerAi />} />
        <Route path="/reviewer/ai/:taskId" element={<ReviewerAiWorkbench />} />
        <Route path="/reviewer/disputes" element={<ReviewerDisputes />} />
        <Route path="/reviewer/reports" element={<Navigate to="/reviewer" replace />} />

        <Route path="/ai-reviewer" element={<AiReviewerDashboard />} />
        <Route path="/ai-reviewer/jobs" element={<AiReviewerDashboard />} />
        <Route path="/ai-reviewer/queue" element={<AiPreReviewQueue />} />

        {/* 系统设置:外观主题选择,所有角色共用同一个组件,
           但通过给每个角色挂独立路径,保留 URL 中的角色前缀,
           AppLayout 的 resolveSection 据此正确判断当前角色。 */}
        <Route path="/owner/settings" element={<Navigate to="/owner/settings/appearance" replace />} />
        <Route path="/labeler/settings" element={<Navigate to="/labeler/settings/appearance" replace />} />
        <Route path="/reviewer/settings" element={<Navigate to="/reviewer/settings/appearance" replace />} />
        <Route path="/ai-reviewer/settings" element={<Navigate to="/ai-reviewer/settings/appearance" replace />} />
        <Route path="/owner/settings/appearance" element={<AppearanceSettings />} />
        <Route path="/labeler/settings/appearance" element={<AppearanceSettings />} />
        <Route path="/reviewer/settings/appearance" element={<AppearanceSettings />} />
        <Route path="/ai-reviewer/settings/appearance" element={<AppearanceSettings />} />
        <Route path="/ai-reviewer/settings/model" element={<ModelSettings />} />
        {/* 旧路径兼容:已分发到老用户书签的 /settings/appearance,
           回落到 owner 端避免 404 */}
        <Route
          path="/settings/appearance"
          element={<Navigate to="/owner/settings/appearance" replace />}
        />
      </Route>

      <Route path="*" element={<NotFound />} />
    </Routes>
  );
}
