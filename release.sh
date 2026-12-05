#!/bin/bash
# mytvbox 一条命令发版
#   ./release.sh 1.1.1
#   ./release.sh 1.1.1 "修了 A，改了 B"
set -euo pipefail

REPO="cubacupa/mytvbox-atv-releases"
VER="${1:-}"
NOTES="${2:-}"
SDK="${HOME}/Library/Android/sdk"
export JAVA_HOME=/Users/gangji/Library/Java/JavaVirtualMachines/jdk-17.0.21+9/Contents/Home
GRADLE="${HOME}/Library/Android/gradle/gradle-8.10.2/bin/gradle"
cd "$(dirname "$0")"

if ! [[ "${VER}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "用法: ./release.sh <主>.<次>.<修订> [\"更新说明\"]"
    echo "例:   ./release.sh 1.1.1 \"网盘分集、字幕列表\""
    exit 1
fi

TAG="v${VER}"
G="app/build.gradle.kts"

# 0. 前置检查
[ -f keystore.properties ] || { echo "缺少 keystore.properties，无法用正式密钥签名"; exit 1; }
if git rev-parse -q --verify "refs/tags/${TAG}" >/dev/null; then
    echo "本地已有 tag ${TAG}，换个版本号"
    exit 1
fi
if [ -z "${NOTES}" ]; then
    NOTES=$(git log -1 --pretty=%s 2>/dev/null || echo "mytvbox ${TAG}")
fi

# GPLv3 第 6 条(d)：分发二进制的同一地点要给出取源码的途径，
# 所以每条发布正文都附上源码仓库，别只在 README 里写。
SRC_URL="https://github.com/cubacupa/mytvbox-androidTV"
BODY_TEXT="${NOTES}

---

源码（GPLv3）：${SRC_URL}"

# 0.5 PAT 到期检查：fine-grained token 有有效期，过期后发版会在最后一步 401
TOKF="${HOME}/.mytvbox-release/token"
if [ -f "${TOKF}" ]; then
    EXP=$(curl -sI -m 15 -H "Authorization: Bearer $(cat "${TOKF}")" \
        -H "Accept: application/vnd.github+json" https://api.github.com/user \
        | tr -d '\r' | awk -F': ' 'tolower($1)=="github-authentication-token-expiration"{print $2}')
    if [ -n "${EXP}" ]; then
        LEFT=$(python3 -c "
import datetime, sys
try:
    d = datetime.datetime.strptime(sys.argv[1].strip(), '%Y-%m-%d %H:%M:%S %Z').replace(tzinfo=datetime.timezone.utc)
    print((d - datetime.datetime.now(datetime.timezone.utc)).days)
except Exception:
    print('?')
" "${EXP}")
        if [ "${LEFT}" = "?" ]; then
            echo "提示：读不到 token 到期时间，继续"
        elif [ "${LEFT}" -le 0 ]; then
            echo "PAT 已过期（${EXP}），去 https://github.com/settings/tokens 换一个再发"
            exit 1
        elif [ "${LEFT}" -le 14 ]; then
            echo "⚠ PAT 只剩 ${LEFT} 天（${EXP}），到期前记得换"
        else
            echo "[0/5] PAT 剩余 ${LEFT} 天"
        fi
    fi
fi

# 1. 升版本号
NEW_CODE=$(python3 - "${G}" "${VER}" <<'PY'
import re, sys
p, ver = sys.argv[1], sys.argv[2]
s = open(p, encoding='utf-8').read()
m = re.search(r'versionCode = (\d+)', s)
code = int(m.group(1)) + 1
s = re.sub(r'versionCode = \d+', f'versionCode = {code}', s, count=1)
s = re.sub(r'versionName = "[^"]*"', f'versionName = "{ver}"', s, count=1)
open(p, 'w', encoding='utf-8').write(s)
print(code)
PY
)
[ -n "${NEW_CODE}" ] || { echo "改版本号失败"; exit 1; }
echo "[1/5] 版本名 ${VER}，versionCode -> ${NEW_CODE}"

# 2. 构建
echo "[2/5] 编译 release…"
"${GRADLE}" assembleRelease --offline -q 2>&1 | grep -vE "^(Download|w: )" || true
APK_SRC="app/build/outputs/apk/release/app-release.apk"
[ -f "${APK_SRC}" ] || { echo "构建失败，没找到 ${APK_SRC}"; exit 1; }

# 3. 校验签名
APKSIGNER=$(ls -d "${SDK}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)
if [ -n "${APKSIGNER}" ]; then
    "${APKSIGNER}" verify --print-certs "${APK_SRC}" 2>/dev/null | grep -E "certificate SHA-256" | head -1 \
        || echo "警告：签名校验未通过"
fi

mkdir -p dist
APK="$(pwd)/dist/mytvbox-v${VER}.apk"
cp "${APK_SRC}" "${APK}"
SIZE=$(du -h "${APK}" | cut -f1)
echo "[3/5] 产物 ${APK}（${SIZE}）"

# 4. 提交版本号变更
git add "${G}"
git commit -q -m "发布 ${TAG}" || echo "提示：版本号无变化，跳过提交"
git tag -a "${TAG}" -m "${TAG}"
git push origin HEAD --quiet 2>/dev/null || echo "提示：源码仓库未推送（不影响发版）"
git push origin "${TAG}" --quiet 2>/dev/null || true
echo "[4/5] 源码仓库已打 tag ${TAG}"

# 5. 发布到分发仓库
echo "[5/5] 上传到 ${REPO}…"
if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
    gh release create "${TAG}" "${APK}#mytvbox-${TAG}.apk" --repo "${REPO}" \
        --title "mytvbox ${TAG}" --notes "${BODY_TEXT}"
elif [ -f "${HOME}/.mytvbox-release/token" ]; then
    TOKEN=$(tr -d '\n' < "${HOME}/.mytvbox-release/token")
    BODY=$(VER="${VER}" NOTES="${BODY_TEXT}" python3 -c '
import json, os
print(json.dumps({"tag_name": "v" + os.environ["VER"], "name": "mytvbox v" + os.environ["VER"],
                  "body": os.environ["NOTES"], "draft": False, "prerelease": False}))
')
    RESP=$(curl -sS -X POST -H "Authorization: Bearer ${TOKEN}" \
        -H "Accept: application/vnd.github+json" \
        -H "Content-Type: application/json" \
        "https://api.github.com/repos/${REPO}/releases" -d "${BODY}")
    UP=$(echo "${RESP}" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d.get("upload_url","").split("{")[0] or "ERR:"+str(d.get("message")))')
    case "${UP}" in
        ERR:*) echo "创建 Release 失败：${UP#ERR:}"; exit 1 ;;
    esac
    curl -sS -X POST -H "Authorization: Bearer ${TOKEN}" \
        -H "Content-Type: application/vnd.android.package-archive" \
        --data-binary @"${APK}" "${UP}?name=mytvbox-${TAG}.apk&label=mytvbox-${TAG}.apk" \
        | python3 -c 'import json,sys; d=json.load(sys.stdin); print("已上传:", d.get("browser_download_url") or d.get("message"))'
else
    # 无 gh、无 token：直接把 APK 推到分发仓库（走 SSH，无需额外凭据）
    DIST="${HOME}/.mytvbox-releases"
    if [ ! -d "${DIST}/.git" ]; then
        rm -rf "${DIST}"
        git clone -q "git@github-cubacupa:cubacupa/mytvbox-atv-releases.git" "${DIST}" \
            || { mkdir -p "${DIST}"; git -C "${DIST}" init -q; git -C "${DIST}" remote add origin "git@github-cubacupa:cubacupa/mytvbox-atv-releases.git"; }
    fi
    mkdir -p "${DIST}/apk"
    cp "${APK}" "${DIST}/apk/"
    cd "${DIST}"
    {
        echo "# mytvbox 安装包"
        echo
        echo "本仓库只放安装包，源码在 ${SRC_URL} 。下载后直接安装，覆盖升级不会丢配置。"
        echo
        echo "> 签名已固定，用本页的包覆盖升级即可；若之前装过其它签名的版本，需先卸载。"
        echo
        echo "## 版本"
        echo
        echo "| 版本 | 大小 | 下载 |"
        echo "|---|---|---|"
        for f in apk/*.apk; do
            [ -f "${f}" ] || continue
            n=$(basename "${f}")
            v=$(echo "${n}" | sed -E 's/^mytvbox-(v[0-9.]+)\.apk$/\1/')
            s=$(du -h "${f}" | cut -f1)
            echo "| ${v} | ${s} | [下载](https://github.com/${REPO}/raw/main/${f}) |"
        done
        echo
        echo "## 源码"
        echo
        echo "本应用以 GNU GPL v3 发布，完整源码（含构建脚本）：${SRC_URL}"
    } > README.md
    git add -A
    git commit -q -m "mytvbox ${TAG}" || true
    git checkout -q -B main 2>/dev/null || true
    if git push -q origin HEAD:main 2>/dev/null; then
        echo "已推到分发仓库 apk/ 目录"
    else
        echo "推送失败，检查 SSH 别名 github-cubacupa"
        exit 1
    fi
    cd - >/dev/null
fi

echo
echo "完成：https://github.com/${REPO}"
