import { QuestionCircleOutlined } from '@ant-design/icons';
import { Tooltip } from 'antd';

/**
 * 卡片含义悬浮提示:标题旁的小问号,悬浮显示该卡片的统计口径说明。
 *
 * 供各角色概览/看板页共用(AI 审核后台、审核员工作台、Owner 看板),
 * 帮助首次使用的用户理解每张卡片在统计什么。样式见 global.css 的 .card-hint。
 */
export function CardHint({ text }: { text: string }) {
  return (
    <Tooltip title={text}>
      <QuestionCircleOutlined className="card-hint" />
    </Tooltip>
  );
}
