#!/system/bin/sh
# =============================================================================
# LauncherLayoutBackup 一键诊断（只读，不改任何东西）
#
# 用法 A（电脑，推荐）：
#     adb push scripts/llb_diag.sh /data/local/tmp/
#     adb shell su -c "sh /data/local/tmp/llb_diag.sh"
#
# 用法 B（手机上的终端 App，如 Termux / KernelSU 的 shell，已有 root）：
#     su -c "sh /sdcard/Download/llb_diag.sh"
#
# 结果会写到 /sdcard/Download/llb_diag_<型号>_<时间>.txt，
# 脚本最后会打印这个路径；把那个文件发回来即可（里面没有任何隐私内容：
# 不含账号、联系人、短信、照片，只有系统版本、桌面包名、数据库表结构、
# LSPosed 的模块/作用域配置和本模块自己的日志）。
# =============================================================================

PROP_MODEL=$(getprop ro.product.model 2>/dev/null)
[ -z "$PROP_MODEL" ] && PROP_MODEL=$(getprop ro.product.device 2>/dev/null)
[ -z "$PROP_MODEL" ] && PROP_MODEL="device"
TS=$(date +%Y%m%d_%H%M%S)
OUT="/sdcard/Download/llb_diag_${PROP_MODEL}_${TS}.txt"

# 没 root 就先试着自己提权（root 才能读 /data/data 与 /data/adb）
if [ "$(id -u)" != "0" ]; then
  if command -v su >/dev/null 2>&1; then
    exec su -c "sh $0"
  fi
fi

: > "$OUT" 2>/dev/null || OUT="/data/local/tmp/llb_diag_${PROP_MODEL}_${TS}.txt"
: > "$OUT"

say() { echo "$*" >> "$OUT"; }
run() { echo "\$ $*" >> "$OUT"; ( $@ ) >> "$OUT" 2>&1; echo >> "$OUT"; }

say "== LauncherLayoutBackup 诊断报告 =="
say "生成时间: $(date)"
say

say "---- 1. 设备 ----"
run getprop ro.product.manufacturer
run getprop ro.product.model
run getprop ro.product.device
run getprop ro.build.version.release
run getprop ro.build.version.sdk
run getprop ro.build.display.id
run getprop ro.build.fingerprint
run getprop ro.build.date
run uname -a
run getenforce
say

say "---- 2. Root 环境 ----"
run id
run which su
for p in /data/adb/ksu/bin/su /data/adb/ap/bin/su /data/adb/magisk/su /system/bin/su; do
  [ -e "$p" ] && say "存在: $p"
done
run getprop ro.kernelsu.version
run cat /proc/version
say

say "---- 3. 桌面包名 ----"
run sh -c "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1"
run sh -c "pm list packages | grep -i -E 'launcher|home' | sort"
for p in com.android.launcher com.oplus.launcher com.coloros.launcher com.realme.launcher \
         com.android.launcher3 com.bbk.launcher2 net.oneplus.launcher com.oneplus.launcher com.oppo.launcher; do
  if pm list packages 2>/dev/null | grep -q "^package:$p$"; then
    say "已安装桌面候选: $p  $(dumpsys package $p 2>/dev/null | grep -m1 versionName)"
    say "  进程: $(pidof $p)"
  fi
done
say "全部桌面相关进程:"
run sh -c "ps -A | grep -i -E 'launcher|\.home' | head -30"
say

say "---- 4. 桌面数据库 ----"
USER_ID=$(id -u | cut -d= -f2)
[ -z "$USER_ID" ] && USER_ID=0
UIDIR=$((USER_ID == 0 ? 0 : USER_ID / 100000))
for pkg in com.android.launcher com.oplus.launcher com.coloros.launcher com.realme.launcher; do
  for base in "/data/user_de/0/$pkg/databases" "/data/user/0/$pkg/databases" "/data/data/$pkg/databases"; do
    if [ -d "$base" ]; then
      say "[目录] $base"
      run ls -l "$base"
      for db in "$base"/*.db; do
        [ -f "$db" ] || continue
        say "---- $db ----"
        if command -v sqlite3 >/dev/null 2>&1; then
          run sqlite3 "$db" ".tables"
          say "  [每张表的列]"
          for t in $(sqlite3 "$db" "select name from sqlite_master where type='table' and name not like 'sqlite_%'"); do
            say "    $t"
            sqlite3 "$db" "pragma table_info('$t')" | sed 's/^/      /' >> "$OUT"
            say "      rows=$(sqlite3 "$db" "select count(*) from '$t'")"
          done
        else
          say "  (没有 sqlite3，跳过表结构；请改用 App 内「设置 → 设备与注入信息 → 导出完整诊断文件」)"
        fi
        say
      done
    fi
  done
done
say

say "---- 5. LSPosed 配置 ----"
run ls -l /data/adb/lspd
run ls -l /data/adb/lspd/config
CFG=/data/adb/lspd/config/modules_config.db
if [ -f "$CFG" ]; then
  if command -v sqlite3 >/dev/null 2>&1; then
    say "[modules 表]"
    run sqlite3 "$CFG" "select * from modules"
    say "[scope 表]（作用域：模块 mid 勾了哪些包）"
    run sqlite3 "$CFG" "select * from scope"
  else
    say "(没有 sqlite3；App 内「导出完整诊断文件」会用 App 自己的 SQLite 读这两张表)"
  fi
else
  say "(没有 $CFG)"
fi
run ls -l /data/adb/modules
say

say "---- 6. 本模块安装信息 ----"
run sh -c "pm path com.su.launcherlayout"
run sh -c "dumpsys package com.su.launcherlayout | grep -E 'versionName|versionCode|targetSdk|firstInstallTime|lastUpdateTime'"
run sh -c "cmd appops get com.su.launcherlayout 2>/dev/null | head -30"
say

say "---- 7. 本模块日志（最近 200 行）----"
run sh -c "logcat -d -t 800 -s LLB:V LSPosed:V LSPosed-Bridge:V | tail -200"
run sh -c "logcat -d -t 800 | grep -i -E 'LauncherLayout|launcherlayout' | tail -80"
say

say "---- 8. 崩溃 / ANR 痕迹 ----"
run sh -c "logcat -d -b crash -t 200 | tail -80"
run sh -c "ls -l /data/anr 2>/dev/null | tail -5"
say

say "== 报告结束 =="

echo
echo "=============================================="
echo " 诊断文件已生成："
echo "   $OUT"
echo
echo " 把它（或用 App 里的「导出完整诊断文件」）发回即可。"
echo "=============================================="
