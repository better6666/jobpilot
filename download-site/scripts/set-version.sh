#!/usr/bin/env bash
#
# 把下载站切到指定版本。用法：
#   ./scripts/set-version.sh 1.0.37
#
# 前提：GitHub 上已经有这个 tag 和三个产物（dmg / windows.zip / windows-lite.zip）。
# 脚本会按 Release 上的真实字节数和 sha256 重写 updates.json，
# 并改掉 index.html 里的下载链接、体积和版本文案，不需要手工算。

set -euo pipefail

REPO="better6666/jobpilot"
VERSION="${1:-}"
if [[ ! "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "用法: $0 <版本号>，例如 $0 1.0.37" >&2
  exit 1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

command -v gh >/dev/null || { echo "需要 gh（GitHub CLI）" >&2; exit 1; }

echo "读取 GitHub Release v$VERSION 的产物信息..."
ASSETS_JSON="$(gh release view "v$VERSION" --repo "$REPO" --json assets -q '.assets')"
if [[ -z "$ASSETS_JSON" || "$ASSETS_JSON" == "[]" ]]; then
  echo "v$VERSION 没有产物，先等 CI 跑完" >&2
  exit 1
fi

# 用 python 一次性完成：取尺寸和 sha256、改 index.html、重写 updates.json
ASSETS_JSON="$ASSETS_JSON" VERSION="$VERSION" python3 - <<'PY'
import json, os, re, sys

version = os.environ['VERSION']
assets = json.loads(os.environ['ASSETS_JSON'])

def find(name):
    for a in assets:
        if a['name'] == name:
            return a
    return None

# Release 里的资产名 → 下载站对外的文件名
mapping = {
    'macos-arm64':       (f'JobPilot-{version}.dmg',               f'JobPilot-{version}.dmg'),
    'windows-x64':       ('JobPilot-windows.zip',                  f'JobPilot-{version}-windows.zip'),
    'windows-x64-lite':  (f'JobPilot-{version}-windows-lite.zip',  f'JobPilot-{version}-windows-lite.zip'),
}

entries = {}
for key, (release_name, public_name) in mapping.items():
    a = find(release_name)
    if a is None:
        sys.exit(f'Release 里找不到 {release_name}')
    digest = (a.get('digest') or '').removeprefix('sha256:')
    if len(digest) != 64:
        sys.exit(f'{release_name} 没有 sha256 digest，gh 版本可能太旧')
    entries[key] = {
        'url': f'https://jobpilot-getjobs.pages.dev/download/{public_name}',
        'sha256': digest,
        'size': a['size'],
    }
    print(f"  {key:18s} {public_name:40s} {a['size']:>12,} 字节")

# ---- 重写 updates.json ----
manifest_path = 'public/updates.json'
old = json.load(open(manifest_path, encoding='utf-8'))
manifest = {
    'version': version,
    'publishedAt': __import__('datetime').date.today().isoformat(),
    # 更新说明每次发版人工改；这里沿用上一次的文案，避免脚本把说明清空
    'notes': old.get('notes', []),
    'assets': entries,
}
json.dump(manifest, open(manifest_path, 'w', encoding='utf-8'),
          ensure_ascii=False, indent=2)
open(manifest_path, 'a', encoding='utf-8').write('\n')
print(f'已更新 {manifest_path}')

# ---- 改 index.html ----
html_path = 'public/index.html'
html = open(html_path, encoding='utf-8').read()

old_version = old['version']
if old_version != version:
    html = html.replace(f'JobPilot-{old_version}', f'JobPilot-{version}')
    html = html.replace(f'releases/download/v{old_version}', f'releases/download/v{version}')
    html = html.replace(f'v{old_version}', f'v{version}')

def mb(size):
    return f'{size / 1_000_000:.1f} MB'

# 体积文案按真实字节数刷新（下载站用十进制 MB，和原来的 323.9 MB 口径一致）
html = re.sub(r'\d+\.\d+ MB <span>·</span> v[0-9.]+',
              f'{mb(entries["macos-arm64"]["size"])} <span>·</span> v{version}', html)
html = re.sub(r'(\d+\.\d+ MB)( <span>·</span> 使用已安装的 Edge 或 Chrome)',
              f'{mb(entries["windows-x64-lite"]["size"])}\\2', html)
html = re.sub(r'下载 Windows 完整版（\d+\.\d+ MB）',
              f'下载 Windows 完整版（{mb(entries["windows-x64"]["size"])}）', html)

open(html_path, 'w', encoding='utf-8').write(html)
print(f'已更新 {html_path}')

# 只有在真的换了版本时才检查残留；新旧相同时这个检查必然命中，是误报
if old_version != version:
    leftover = re.findall(rf'v?{re.escape(old_version)}', html)
    if leftover:
        print(f'⚠️  html 里还有 {len(leftover)} 处旧版本号，检查一下是不是漏改', file=sys.stderr)
PY

echo
echo "改完了。检查一下 public/index.html 和 public/updates.json，然后："
echo "  npm run dev              # 本地预览"
echo "  npm run deploy:preview   # 先发测试项目"
echo "  npm run deploy           # 确认无误再发正式站"
