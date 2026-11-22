-- 奖励口径从「元」迁移为「贡献分」(2026 Qoder 高校创造力大赛适配):
--   1) assignments.reward_amount 与 tasks.reward_rule.$.rewardPerItem 一次性 ×10,
--      使数值变为整数友好的贡献分(¥0.30/条 -> 3 分/条);
--   2) $.reward 自由文本按新格式重写(「n 分 / 条 · 月度上限 m 分」/「无上限」),
--      后端解析仍取文本中的数字,格式兼容。
-- 列名与 JSON 键保留 legacy 命名,语义已改为贡献分;迁移可逆(÷10)。

USE labelhub;

UPDATE assignments
SET reward_amount = reward_amount * 10;

UPDATE tasks
SET reward_rule = JSON_SET(
  reward_rule,
  '$.rewardPerItem', CAST(JSON_EXTRACT(reward_rule, '$.rewardPerItem') * 10 AS DECIMAL(12, 4)),
  '$.reward', CASE
    WHEN JSON_EXTRACT(reward_rule, '$.reward') IS NULL
      OR CAST(JSON_UNQUOTE(JSON_EXTRACT(reward_rule, '$.reward')) AS CHAR) REGEXP '^[[:space:]]*$' THEN NULL
    WHEN JSON_UNQUOTE(JSON_EXTRACT(reward_rule, '$.reward')) LIKE '%无封顶%'
      OR REGEXP_SUBSTR(JSON_UNQUOTE(JSON_EXTRACT(reward_rule, '$.reward')), '[0-9]+(\\.[0-9]+)?', 1, 2) IS NULL
      THEN
      CONCAT(TRIM(TRAILING '.' FROM TRIM(TRAILING '0' FROM CAST(
        JSON_EXTRACT(reward_rule, '$.rewardPerItem') * 10 AS DECIMAL(12, 2)))), ' 分 / 条 · 无上限')
    ELSE
      CONCAT(TRIM(TRAILING '.' FROM TRIM(TRAILING '0' FROM CAST(
        JSON_EXTRACT(reward_rule, '$.rewardPerItem') * 10 AS DECIMAL(12, 2)))),
      ' 分 / 条 · 月度上限 ',
      TRIM(TRAILING '.' FROM TRIM(TRAILING '0' FROM CAST(
        REGEXP_SUBSTR(JSON_UNQUOTE(JSON_EXTRACT(reward_rule, '$.reward')), '[0-9]+(\\.[0-9]+)?', 1, 2) * 10 AS DECIMAL(12, 2)))),
      ' 分')
  END
)
WHERE reward_rule IS NOT NULL
  AND JSON_EXTRACT(reward_rule, '$.rewardPerItem') IS NOT NULL;
