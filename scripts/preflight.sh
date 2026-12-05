#!/usr/bin/env bash
# 发布前自检：确认关键修复没有被回退（历史上踩过一次，整页代码被旧版本覆盖）。
# 用法：bash scripts/preflight.sh   —— 全部 OK 才继续 build + release
set -u
PROJ="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJ"
fail=0

need() { # need <描述> <文件> <关键字>
  if grep -q -- "$3" "$2"; then
    printf '  ✓ %s\n' "$1"
  else
    printf '  ✗ %s  (缺 %s in %s)\n' "$1" "$3" "$2"
    fail=1
  fi
}

forbid() { # forbid <描述> <关键字>  —— 全仓库不该再出现的旧文案/旧逻辑
  if grep -rq -- "$2" src/com/su/launcherlayout/; then
    printf '  ✗ %s  (仍出现 %s)\n' "$1" "$2"
    fail=1
  else
    printf '  ✓ %s\n' "$1"
  fi
}

echo "== 传输层 / 超时修复 =="
need "请求用前台广播队列"        src/com/su/launcherlayout/BaseActivity.java "FLAG_RECEIVER_FOREGROUND"
need "首次超时静默重发"          src/com/su/launcherlayout/BaseActivity.java "TIMEOUT_FIRST_MS"
need "回执也用前台队列"          src/com/su/launcherlayout/Bridge.java "FLAG_RECEIVER_FOREGROUND"
need "桥接注册 GROUPS"           src/com/su/launcherlayout/Bridge.java "ACTION_GROUPS"
need "桥接注册 SCHEMA"           src/com/su/launcherlayout/Bridge.java "ACTION_SCHEMA"

echo "== 桌面数据库兼容 =="
need "跨库识别条目表"            src/com/su/launcherlayout/BackupEngine.java "resolveItemSchema"
need "表结构导出"                src/com/su/launcherlayout/BackupEngine.java "schemaReport"
need "分组唯一键（同名文件夹区分）" src/com/su/launcherlayout/BackupEngine.java "分组唯一键"
need "接收端处理 SCHEMA"          src/com/su/launcherlayout/LauncherReceiver.java "OP_SCHEMA"

echo "== 分组提取 =="
need "默认折叠/展开状态"          src/com/su/launcherlayout/PageExtract.java "mExpanded"
need "按分组键归组"              src/com/su/launcherlayout/PageExtract.java "groupKey"
need "同名分组标签"              src/com/su/launcherlayout/PageExtract.java "buildGroupLabels"
need "root 直写"                 src/com/su/launcherlayout/PageExtract.java "writeWithRoot"
need "SAF 兜底"                  src/com/su/launcherlayout/PageExtract.java "writeWithSaf"
need "分组独立文件夹"             src/com/su/launcherlayout/PageExtract.java "groupDirName"
need "名称异步解析(不卡主线程)"    src/com/su/launcherlayout/PageExtract.java "resolveNameLater"
need "图标异步加载"              src/com/su/launcherlayout/PageExtract.java "bindIcon"

echo "== 门禁 / 去重 =="
need "门禁通过记忆"              src/com/su/launcherlayout/MainActivity.java "KEY_GATE_AT"
need "手动重新检查入口"           src/com/su/launcherlayout/MainActivity.java "recheckGate"
need "设置页唯一重启入口"          src/com/su/launcherlayout/PageSettings.java "重启桌面进程"

echo "== 作用域自动授权 / 一键适配（v1.4.0）=="
need "libxposed 服务监听"        src/com/su/launcherlayout/ScopeManager.java "XposedServiceHelper.registerListener"
need "框架侧申请作用域"          src/com/su/launcherlayout/ScopeManager.java "requestScope"
need "root 兜底写配置库"         src/com/su/launcherlayout/ScopeManager.java "modules_config.db"
need "写前备份"                  src/com/su/launcherlayout/ScopeManager.java "llb_bak_"
need "Application 注册服务"      src/com/su/launcherlayout/LlbApp.java "ScopeManager.ensure"
need "Manifest 声明 Application" AndroidManifest.xml "com.su.launcherlayout.LlbApp"
need "Manifest 声明 XposedProvider" AndroidManifest.xml "com.su.launcherlayout.XposedService"
need "检查页申请作用域(官方)"      src/com/su/launcherlayout/MainActivity.java "申请作用域（官方）"
need "检查页常驻重启桌面进程"      src/com/su/launcherlayout/MainActivity.java "重启桌面进程"
need "首页一键获取适配信息"        src/com/su/launcherlayout/PageHome.java "一键获取适配信息"
need "适配信息打包 zip"           src/com/su/launcherlayout/AdaptExport.java "llb_adapt_"
need "service jar 进 dex"        build_linux.sh "SERVICE_JAR"

echo "== v1.5.0：真机真实表结构 / 导出修复 =="
need "启用表不写死(modules_state)" src/com/su/launcherlayout/ScopeManager.java "modules_state"
need "模块名/启用列现场识别"      src/com/su/launcherlayout/ScopeManager.java "scope_request_blocked"
need "root 拷库后 chmod"          src/com/su/launcherlayout/Diag.java "chmod 666"
need "导出跳过图标缓存"           src/com/su/launcherlayout/AdaptExport.java "app_icons"
need "导出走一次 cp"              src/com/su/launcherlayout/AdaptExport.java "chmod -R 666"
need "分享用 ContentProvider"     src/com/su/launcherlayout/ShareProvider.java "openFile"
need "导出后可直接发送"           src/com/su/launcherlayout/MainActivity.java "ACTION_SEND"
need "Manifest 声明 ShareProvider" AndroidManifest.xml "com.su.launcherlayout.share"
need "诊断结论(是否启用)"         src/com/su/launcherlayout/Diag.java "就是这里"
need "守护进程日志进诊断"          src/com/su/launcherlayout/Diag.java "lspd/log"

echo "== v1.5.1：作用域≠已启用 / 导出改 SAF =="
need "回包实测"                  src/com/su/launcherlayout/ScopeManager.java "无回包"
need "注入状态走框架服务"         src/com/su/launcherlayout/ScopeManager.java "getRunningTargets"
need "保存到文件(SAF)"            src/com/su/launcherlayout/MainActivity.java "ACTION_OPEN_DOCUMENT_TREE"
need "SAF 回调"                  src/com/su/launcherlayout/BaseActivity.java "onSaveDirPicked"
need "打开文件选择器"             src/com/su/launcherlayout/MainActivity.java "pickSaveDir"
need "诊断含回包"                src/com/su/launcherlayout/Diag.java "桌面回包"
if grep -q 'mkdir -p /storage/emulated/0/Download && cp -f .\+ zip' src/com/su/launcherlayout/AdaptExport.java 2>/dev/null; then
  echo "  ✗ 适配包又自动写 Download 了（用户要求只放内部，由他选位置）"; fail=1
fi

echo "== v1.5.2：官方优先 + 备用 root 修好 + 不再误报未激活 =="
need "官方申请是主路径"            src/com/su/launcherlayout/ScopeManager.java "MODE_OFFICIAL"
need "备用 root 独立入口"          src/com/su/launcherlayout/ScopeManager.java "MODE_ROOT"
need "官方走 requestScope"         src/com/su/launcherlayout/ScopeManager.java "requestScope(ask"
need "开关状态只读不改库"          src/com/su/launcherlayout/ScopeManager.java "static String enabledState(String target)"
need "备用写库回读校验"            src/com/su/launcherlayout/ScopeManager.java "grantViaRoot"
need "心跳文件(证明已注入)"        src/com/su/launcherlayout/Bridge.java "llb_bridge_ready"
need "读心跳"                      src/com/su/launcherlayout/ScopeManager.java "heartbeatFile"
need "广播不回包时二次判定"        src/com/su/launcherlayout/MainActivity.java "diagnoseInactive"
need "判定为已激活(不回包)"        src/com/su/launcherlayout/MainActivity.java "已激活（广播不回包）"
need "回前台自动复核"              src/com/su/launcherlayout/MainActivity.java "protected void onResume()"
need "启用引导去管理器"            src/com/su/launcherlayout/MainActivity.java "还差一步：启用模块"
need "设置页备用 root 入口"        src/com/su/launcherlayout/PageSettings.java "备用：root 直接改 LSPosed 配置库"

echo "== v1.5.3：注入时机兜底 + 备用方案回到门禁页 =="
need "轮询兜底装桥"            src/com/su/launcherlayout/ModuleEntry.java "startInstallWatchdog"
need "直接取 Application"      src/com/su/launcherlayout/ModuleEntry.java "currentApplication"
need "hook callApplicationOnCreate" src/com/su/launcherlayout/ModuleEntry.java "callApplicationOnCreate"
need "hook attachBaseContext"  src/com/su/launcherlayout/ModuleEntry.java "attachBaseContext"
need "桥安装状态可查"          src/com/su/launcherlayout/Bridge.java "static boolean isInstalled"
need "门禁页备用 root 按钮"    src/com/su/launcherlayout/MainActivity.java "备用：root 改库（真开模块开关）"
need "写库前暂停守护进程"      src/com/su/launcherlayout/ScopeManager.java "kill -19"
need "写库后回读 enabled"      src/com/su/launcherlayout/ScopeManager.java "模块开关：已启用 ✓"
need "守护日志取证"            src/com/su/launcherlayout/ScopeManager.java "daemonLogTail"
need "改库后引导重启"          src/com/su/launcherlayout/MainActivity.java "promptReboot"
need "诊断含心跳"              src/com/su/launcherlayout/Diag.java "心跳文件: "

echo "== v1.5.4：按 LSPosed 真实表结构写库 + 官方申请不再短路 =="
need "官方申请每次都发"        src/com/su/launcherlayout/ScopeManager.java "fireScopeRequest"
need "申请不等回调(通知栏确认)" src/com/su/launcherlayout/ScopeManager.java "已向 LSPosed 发出作用域申请"
need "写 modules.enabled"      src/com/su/launcherlayout/ScopeManager.java "modules.enabled=1"
need "scope 用数字 mid"        src/com/su/launcherlayout/ScopeManager.java "keyIsMid"
need "取本模块 mid"            src/com/su/launcherlayout/ScopeManager.java "moduleId(db"
need "清 scope_request_blocked" src/com/su/launcherlayout/ScopeManager.java "scope_request_blocked=0"
need "私有目录可写(防只读库)"  src/com/su/launcherlayout/ScopeManager.java "chmod 777"
need "转 App 属主副本"         src/com/su/launcherlayout/ScopeManager.java "已转为 App 属主副本"
need "开关状态报具体数值"      src/com/su/launcherlayout/ScopeManager.java "enabled=1"

echo "== v1.5.5：备份目录不再依赖桥、不再限制位置 =="
need "目录先在本地落盘"          src/com/su/launcherlayout/BaseActivity.java "setLocalRoot"
need "读本地目录"                src/com/su/launcherlayout/BaseActivity.java "protected String localRoot()"
need "默认目录"                  src/com/su/launcherlayout/BaseActivity.java "defaultRoot()"
need "门禁以本地为准"            src/com/su/launcherlayout/MainActivity.java "String local = localRoot();"
need "门禁用默认目录按钮"        src/com/su/launcherlayout/MainActivity.java "用默认目录"
need "门禁里选完即通过"          src/com/su/launcherlayout/MainActivity.java "备份目录：\" + path"
need "桥活了自动补同步"          src/com/su/launcherlayout/BaseActivity.java "syncRootToBridge"
need "设置页也落盘"              src/com/su/launcherlayout/PageSettings.java "host.applyRoot(p);"

echo "== v1.6.0：提取页搜索 + zip 打包 + 未命名文件夹 =="
need "搜索框"                    src/com/su/launcherlayout/PageExtract.java "搜索：应用名 / 包名 / 文件夹名"
need "搜索命中计数"              src/com/su/launcherlayout/PageExtract.java "命中 \" + n + \" 项"
need "上一个/下一个跳转"          src/com/su/launcherlayout/PageExtract.java "jumpMatch"
need "搜索按包名/名称/文件夹名"   src/com/su/launcherlayout/PageExtract.java "hitItem"
need "命中高亮"                  src/com/su/launcherlayout/PageExtract.java "mCurrentRow"
need "搜索时自动展开"            src/com/su/launcherlayout/PageExtract.java "搜索时自动展开"
need "zip 开关"                  src/com/su/launcherlayout/PageExtract.java "打包成一个 zip"
need "zip 构建"                  src/com/su/launcherlayout/PageExtract.java "buildZip"
need "zip 重名保护"              src/com/su/launcherlayout/PageExtract.java "used.add(uniq)"
need "未命名文件夹(不再用id)"     src/com/su/launcherlayout/BackupEngine.java "未命名文件夹"

echo "== v1.6.1：备份可读可编辑（文件夹改名）+ 缺失应用检查 =="
need "备份编辑引擎"              src/com/su/launcherlayout/BackupEdit.java "final class BackupEdit"
need "自动识别条目表"            src/com/su/launcherlayout/BackupEdit.java "resolveSchema"
need "列出备份里的文件夹"        src/com/su/launcherlayout/BackupEdit.java "static List<Folder> folders"
need "文件夹改名(回读校验)"      src/com/su/launcherlayout/BackupEdit.java "写入后回读不一致"
need "改名留 .bak"               src/com/su/launcherlayout/BackupEdit.java ".bak"
need "备份页编辑入口"            src/com/su/launcherlayout/PageBackup.java "openEdit"
need "备份页恢复+编辑两按钮"     src/com/su/launcherlayout/PageBackup.java "编辑"
need "缺失应用对比"              src/com/su/launcherlayout/PageBackup.java "missingAppsFlow"
need "恢复前说清缺失语义"        src/com/su/launcherlayout/BaseActivity.java "不会被卸载"

echo "== 恶意回退检查（不该再出现的旧代码）=="
forbid "不再拿数据库 id 当文件夹名" "\"文件夹 \" + fid"
forbid "不再限制「不放 Download」"   "不要放 Download"
forbid "不再限制只能内部存储"        "只允许手机内部存储"
for f in PageHome PageExtract PageBackup PageSettings; do
  if grep -q "重启桌面进程\", \"让模块注入" "src/com/su/launcherlayout/$f.java" 2>/dev/null; then
    echo "  ✗ $f 出现了已删除的重复「重启桌面」入口"; fail=1
  fi
done
if grep -q "persistableUriPermission" src/com/su/launcherlayout/PageExtract.java && \
   ! grep -q "writeWithRoot" src/com/su/launcherlayout/PageExtract.java; then
  echo "  ✗ PageExtract 退回到「只走 SAF」的旧实现"; fail=1
fi

echo
if [ $fail -eq 0 ]; then
  echo "自检通过 ✅  可以 build + release"
else
  echo "自检失败 ❌  先修好再发布"
fi
exit $fail
