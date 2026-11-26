#!/usr/bin/env bash
set -euo pipefail

fail() {
  printf '失败：%s\n' "$*" >&2
  exit 1
}

if (( $# < 1 || $# > 2 )); then
  fail '用法：bash infra/check-qoder-api.sh <网关来源地址> [允许的前端来源]'
fi

gateway=${1%/}
allowed_origin=${2:-https://labelhub-5qonwgo2h42.qoder.zone}
for origin in "$gateway" "$allowed_origin"; do
  [[ "$origin" =~ ^https?://[^/@?#[:space:]]+$ ]] || fail '来源地址必须为 HTTP 或 HTTPS 地址，且不能包含路径、凭据、查询参数或空白。'
done
command -v curl >/dev/null || fail '缺少 curl。'
command -v awk >/dev/null || fail '缺少 awk。'

request() {
  local method=$1 path=$2 code
  shift 2
  # 忽略用户 curl 配置，避免意外跟随重定向、关闭证书校验或携带登录凭据。
  # 响应只保留在内存，不创建临时文件，也不读取应用配置或秘密。
  if response=$(curl --disable --silent --proto '=http,https' \
    --connect-timeout 5 --max-time 15 --max-redirs 0 \
    --request "$method" --dump-header - --output /dev/null \
    --write-out $'\n%{http_code}' "$@" --url "${gateway}${path}" 2>/dev/null); then
    http_status=${response##*$'\n'}
  else
    code=$?
    fail "网络请求未完成（curl 退出码 ${code}）。"
  fi
}

header() {
  printf '%s\n' "$response" | awk -v name="$1" -v mode="${2:-value}" '
    { sub(/\r$/, "") }
    /^HTTP\// { value=""; found=0; next }
    index(tolower($0), tolower(name) ":") == 1 {
      found=1
      sub(/^[^:]*:[ \t]*/, ""); sub(/[ \t]+$/, "")
      value = value == "" ? $0 : value "," $0
    }
    END { print (mode == "present" ? found+0 : value) }
  '
}

contains_token() {
  local tokens=${1,,} expected=${2,,}
  tokens=${tokens//[[:space:]]/}
  [[ ",$tokens," == *",$expected,"* ]]
}

request GET /labelhub/api
[[ "$http_status" == 308 ]] || fail "API 根路径应返回 308，实际为 ${http_status}。"
[[ "$(header location)" == /labelhub/api/ ]] || fail 'API 根路径的重定向地址必须为相对路径 /labelhub/api/。'
printf '通过：API 根路径返回相对 308 重定向。\n'

request GET /labelhub/api/auth/me
[[ "$http_status" == 401 ]] || fail "未登录请求应返回 401，实际为 ${http_status}。"
printf '通过：未登录请求返回 401。\n'

request OPTIONS /labelhub/api/auth/me \
  --header "Origin: ${allowed_origin}" \
  --header 'Access-Control-Request-Method: GET' \
  --header 'Access-Control-Request-Headers: authorization,content-type'
[[ "$http_status" == 200 || "$http_status" == 204 ]] || fail "允许的前端来源预检失败（HTTP ${http_status}）。"
[[ "$(header access-control-allow-origin)" == "$allowed_origin" ]] || fail '预检未返回与前端来源完全一致的允许来源。'
contains_token "$(header access-control-allow-methods)" GET || fail '预检未允许 GET 方法。'
allowed_headers=$(header access-control-allow-headers)
contains_token "$allowed_headers" authorization || fail '预检未允许 authorization 请求头。'
contains_token "$allowed_headers" content-type || fail '预检未允许 content-type 请求头。'
printf '通过：前端来源、GET 方法及两个请求头均获允许。\n'

denied_origin=https://labelhub-cors-denied.invalid
[[ "$denied_origin" != "$allowed_origin" ]] || denied_origin=https://labelhub-cors-denied-2.invalid
request OPTIONS /labelhub/api/auth/me \
  --header "Origin: ${denied_origin}" \
  --header 'Access-Control-Request-Method: GET' \
  --header 'Access-Control-Request-Headers: authorization,content-type'
[[ "$http_status" == 403 ]] || fail "其它来源应被拒绝并返回 403，实际为 ${http_status}。"
[[ "$(header access-control-allow-origin present)" == 0 ]] || fail '拒绝的来源不应收到允许来源响应头。'
printf '通过：其它来源被拒绝，且未返回允许来源响应头。\n'
printf '验收通过：4 项网关契约均符合预期。\n'
