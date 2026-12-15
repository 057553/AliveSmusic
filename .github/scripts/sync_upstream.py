#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aura+ 同步脚本: 把上游 1989930042-pixel/AliveSmusic 的新提交合并进 fork, 并重放全部 Aura+ 补丁。
流程(在 GitHub Actions runner 上运行):
1. 添加 upstream remote, fetch 上游 main;
2. 若 fork 已包含上游 HEAD 则 skip;
3. merge 上游 main (--no-edit), 冲突时按"上游优先"自动解决 (-X theirs 对非补丁文件; 补丁文件后由补丁脚本重放);
4. 运行全部 Aura+ 补丁脚本(base+v2+v3+v3b+v5+v6);
5. 提交补丁重放结果(若有变更)。
"""
import os
import subprocess
import sys

def sh(cmd: str) -> str:
    r = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    out = (r.stdout or "") + (r.stderr or "")
    print(f"$ {cmd}\n{out[-2000:] if len(out) > 2000 else out}")
    if r.returncode != 0 and "merge" not in cmd:
        raise RuntimeError(f"命令失败: {cmd}")
    return out

UPSTREAM = "https://github.com/1989930042-pixel/AliveSmusic.git"

sh("git config user.name '057553'")
sh("git config user.email '057553@users.noreply.github.com'")
sh(f"git remote add upstream {UPSTREAM} 2>/dev/null; git fetch upstream main --tags")

up_head = sh("git rev-parse upstream/main").strip()
contained = subprocess.run(f"git merge-base --is-ancestor {up_head} HEAD", shell=True).returncode == 0
if contained:
    print(f"SYNC_SKIP: upstream {up_head[:9]} already contained")
    sys.exit(0)

print(f"SYNCING upstream {up_head[:9]} ...")
# 上游对 fork 无路径冲突的文件直接覆盖式合并; .github 与 app/src 都可能被上游改动:
# 用 theirs 策略以上游为准, 因为补丁随后会重放把 Aura+ 功能打回去; 唯独 .github/scripts 与 aura workflow 保留 fork 版本.
r = subprocess.run("git merge upstream/main --no-edit -X theirs", shell=True, capture_output=True, text=True)
print((r.stdout or "") + (r.stderr or ""))
if r.returncode != 0:
    # 冲突仍存在(双方新增文件等): 全取上游, 然后恢复 fork 的 CI/补丁脚本
    sh("git checkout --theirs . 2>/dev/null || true")
    sh("git checkout HEAD -- .github/scripts .github/workflows/aura-patch.yml 2>/dev/null || true")
    sh("git add -A")
    sh("git commit --no-edit || git commit -m 'sync upstream' || true")

# 重放全部补丁
for script in [
    ".github/scripts/apply_aura_plus_patch.py",
    ".github/scripts/apply_aura_v2_async.py",
    ".github/scripts/apply_aura_v3_fix.py",
    ".github/scripts/apply_aura_v3b_fix.py",
    ".github/scripts/apply_aura_v5_cleanup.py",
    ".github/scripts/apply_aura_v6_probe.py",
]:
    if os.path.exists(script):
        sh(f"python3 {script}")
    else:
        print(f"WARN missing {script}")

sh("git add -A")
st = subprocess.run("git diff --cached --quiet", shell=True).returncode
if st != 0:
    sh("git commit -m 'Aura+: re-apply patches after upstream sync'")
    print("SYNC_DONE with patch re-apply")
else:
    print("SYNC_DONE no patch changes")
