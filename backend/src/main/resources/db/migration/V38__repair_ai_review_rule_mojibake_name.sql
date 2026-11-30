-- 修复历史上按 Latin-1/Windows-1252 误写入的 AI 预审规则名称乱码（如「默认质量预审规则」）。
-- 仅在原文不含正常中文、且按 latin1 字节重新以 utf8mb4 解码后能还原出合法中文字符时执行，保证幂等安全。

USE labelhub;

UPDATE ai_review_rules
SET name = CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4)
WHERE name IS NOT NULL
  AND name NOT REGEXP '[\\x{4E00}-\\x{9FFF}]'
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) IS NOT NULL
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) <> ''
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) <> name
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) REGEXP '[\\x{4E00}-\\x{9FFF}]';

UPDATE ai_review_rule_versions
SET name = CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4)
WHERE name IS NOT NULL
  AND name NOT REGEXP '[\\x{4E00}-\\x{9FFF}]'
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) IS NOT NULL
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) <> ''
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) <> name
  AND CONVERT(CAST(CONVERT(name USING latin1) AS BINARY) USING utf8mb4) REGEXP '[\\x{4E00}-\\x{9FFF}]';
