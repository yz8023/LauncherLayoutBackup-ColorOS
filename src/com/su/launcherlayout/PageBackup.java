package com.su.launcherlayout;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.drawable.ColorDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

/** 备份页：滚动列表（不分页，自带快速滚动条）+ 一键删除全部。 */
final class PageBackup extends Page {

    private TextView mHeader;
    private ListView mList;
    private LinearLayout mEmpty;
    private Adapter mAdapter;
    private String[] mDirs = new String[0];

    PageBackup(MainActivity h) {
        super(h);
    }

    @Override
    protected View build() {
        LinearLayout root = UiKit.column(host);
        root.setBackgroundColor(Theme.page);

        LinearLayout bar = UiKit.row(host);
        UiKit.pad(host, bar, 20, 22, 4);
        bar.addView(UiKit.pageTitle(host, "全部备份"), UiKit.weight(host, 1f, 0, 0));
        root.addView(bar);

        mHeader = UiKit.rowSummary(host, "读取中…");
        mHeader.setPadding(UiKit.dp(host, 20), 0, UiKit.dp(host, 20), UiKit.dp(host, 8));
        root.addView(mHeader);

        mList = new ListView(host);
        mList.setBackgroundColor(Theme.page);
        mList.setDivider(new ColorDrawable(Theme.page));
        mList.setDividerHeight(UiKit.dp(host, 10));
        mList.setPadding(UiKit.dp(host, 16), 0, UiKit.dp(host, 16), UiKit.dp(host, 8));
        mList.setClipToPadding(false);
        mList.setFastScrollEnabled(true);
        mList.setVerticalScrollBarEnabled(true);
        mAdapter = new Adapter();
        mList.setAdapter(mAdapter);
        root.addView(mList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mEmpty = UiKit.column(host);
        mEmpty.setPadding(UiKit.dp(host, 20), UiKit.dp(host, 24), UiKit.dp(host, 20), 0);
        root.addView(mEmpty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout foot = UiKit.row(host);
        UiKit.pad(host, foot, 20, 6, 8);
        foot.addView(UiKit.danger(host, "删除全部备份", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmDeleteAll();
            }
        }), UiKit.weight(host, 1f, 0, 0));
        root.addView(foot);
        return root;
    }

    @Override
    void onShow() {
        host.request(Const.ACTION_LIST, null);
        host.request(Const.ACTION_GET_CONFIG, null);
    }

    @Override
    void onResult(String op, boolean ok, String msg, String dir, String[] items, String[] grids) {
        if (mAdapter == null) {
            return; // 视图还没建（本页没显示过），onShow() 会重新拉
        }
        if (Const.OP_INFO.equals(op) && ok) {
            host.currentGrid = UiKit.parseGrid(dir);
            mAdapter.notifyDataSetChanged();
        }
        if (Const.OP_LIST.equals(op) && items != null) {
            mDirs = items;
            mAdapter.notifyDataSetChanged();
            updateHeader();
            return;
        }
        if (Const.OP_FILES.equals(op)) {
            if (ok && items != null && items.length > 0) {
                host.showFilePicker(host.pendingRestoreDir, items);
            } else {
                UiLog.log("❌ 读取可选文件失败：" + msg);
            }
            return;
        }
        if (Const.OP_DELETE_ALL.equals(op)) {
            UiLog.log((ok ? "✅ " : "❌ ") + "删除全部备份 → " + msg);
            host.request(Const.ACTION_LIST, null);
            host.request(Const.ACTION_GET_CONFIG, null);
            return;
        }
        if (Const.OP_RESTORE.equals(op)) {
            UiLog.log((ok ? "✅ " : "❌ ") + "恢复 → " + msg);
        }
    }

    private void updateHeader() {
        final int n = mDirs.length;
        if (n == 0) {
            mList.setVisibility(View.GONE);
            mEmpty.setVisibility(View.VISIBLE);
            mEmpty.removeAllViews();
            LinearLayout card = UiKit.card(host);
            UiKit.pad(host, card, 18, 18, 18);
            card.addView(UiKit.rowTitle(host, "当前目录下没有备份"));
            TextView t = UiKit.rowSummary(host, host.rootPath);
            t.setPadding(0, UiKit.dp(host, 6), 0, 0);
            card.addView(t);
            mEmpty.addView(card);
            mHeader.setText("共 0 份");
            return;
        }
        mList.setVisibility(View.VISIBLE);
        mEmpty.setVisibility(View.GONE);
        mHeader.setText("共 " + n + " 份 · 按时间倒序 · 右侧可快速滚动\n" + host.rootPath);
    }

    private void confirmDeleteAll() {
        if (mDirs.length == 0) {
            host.toast("没有可删除的备份");
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle("删除全部 " + mDirs.length + " 份备份？")
                .setMessage("将删除 " + host.rootPath + " 下全部备份。\n"
                        + "删除前会自动留一份安全备份，可随时找回。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        UiLog.log("▶ 删除全部备份（会先留安全备份）");
                        host.request(Const.ACTION_DELETE_ALL, null);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ================================================================== 适配器

    // ================================================================== 编辑备份

    private String dirPath(String dir) {
        String root = host.rootPath == null ? "" : host.rootPath;
        while (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        return root + "/" + dir;
    }

    private void openEdit(final String dir) {
        final String[] actions = {
                "文件夹改名",
                "查看文件夹（名称 + 应用数）",
                "检查「已安装但备份里没有」的应用"
        };
        new AlertDialog.Builder(host)
                .setTitle("编辑这份备份")
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            renameFolderFlow(dir);
                        } else if (which == 1) {
                            listFoldersFlow(dir);
                        } else {
                            missingAppsFlow(dir);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void listFoldersFlow(final String dir) {
        host.toast("正在读取备份…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    java.util.List<BackupEdit.Folder> fs = BackupEdit.folders(host, dirPath(dir));
                    if (fs.isEmpty()) {
                        msg = "这份备份里没有文件夹（应用都直接在桌面上）";
                    } else {
                        StringBuilder sb = new StringBuilder("共 " + fs.size() + " 个文件夹：\n\n");
                        for (BackupEdit.Folder f : fs) {
                            sb.append("· ").append(f.line()).append('\n');
                        }
                        msg = sb.toString().trim();
                    }
                } catch (Throwable t) {
                    msg = "读取失败：" + t.getMessage();
                }
                showLater("备份里的文件夹", msg);
            }
        }, "llb-bk-folders").start();
    }

    private void renameFolderFlow(final String dir) {
        host.toast("正在读取备份…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final java.util.List<BackupEdit.Folder> fs;
                try {
                    fs = BackupEdit.folders(host, dirPath(dir));
                } catch (Throwable t) {
                    showLater("读取失败", String.valueOf(t.getMessage()));
                    return;
                }
                host.H.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fs.isEmpty()) {
                            new AlertDialog.Builder(host)
                                    .setTitle("没有可改名的文件夹")
                                    .setMessage("这份备份里没有文件夹（应用都直达桌面）。")
                                    .setPositiveButton("知道了", null)
                                    .show();
                            return;
                        }
                        final String[] labels = new String[fs.size()];
                        for (int i = 0; i < fs.size(); i++) {
                            labels[i] = fs.get(i).line();
                        }
                        new AlertDialog.Builder(host)
                                .setTitle("选一个文件夹改名")
                                .setItems(labels, new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int which) {
                                        askNewName(dir, fs.get(which));
                                    }
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                });
            }
        }, "llb-bk-rename").start();
    }

    private void askNewName(final String dir, final BackupEdit.Folder f) {
        final EditText input = new EditText(host);
        input.setSingleLine(true);
        input.setTextSize(14f);
        input.setTextColor(Theme.onSurface);
        input.setText(f.title);
        input.setSelection(input.getText().length());
        LinearLayout box = UiKit.column(host);
        UiKit.pad(host, box, 20, 8, 0);
        box.addView(input, UiKit.full(host, 0, 0));
        new AlertDialog.Builder(host)
                .setTitle("把「" + f.title + "」改成")
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        final String newName = input.getText().toString().trim();
                        if (newName.isEmpty()) {
                            host.toast("名字不能为空");
                            return;
                        }
                        host.toast("正在写入备份…");
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                String msg;
                                try {
                                    msg = BackupEdit.renameFolder(host, dirPath(dir), f.id, newName);
                                } catch (Throwable t) {
                                    msg = "改名失败：" + t.getMessage();
                                }
                                showLater("改名结果", msg);
                            }
                        }, "llb-bk-rename2").start();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void missingAppsFlow(final String dir) {
        host.toast("正在对比已安装应用…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    java.util.Set<String> inBackup = BackupEdit.packages(host, dirPath(dir));
                    android.content.pm.PackageManager pm = host.getPackageManager();
                    java.util.List<android.content.pm.ApplicationInfo> installed =
                            pm.getInstalledApplications(0);
                    java.util.List<String> missing = new java.util.ArrayList<String>();
                    for (android.content.pm.ApplicationInfo ai : installed) {
                        if (pm.getLaunchIntentForPackage(ai.packageName) == null) {
                            continue;   // 没有启动图标的不算（系统组件、服务）
                        }
                        if (!inBackup.contains(ai.packageName)) {
                            try {
                                missing.add(pm.getApplicationLabel(ai) + "（" + ai.packageName + "）");
                            } catch (Throwable ignored) {
                                missing.add(ai.packageName);
                            }
                        }
                    }
                    java.util.Collections.sort(missing);
                    if (missing.isEmpty()) {
                        msg = "很好：已安装的应用在这份备份里都有。";
                    } else {
                        StringBuilder sb = new StringBuilder();
                        sb.append("备份里有 ").append(inBackup.size()).append(" 个包名；手机上有 ")
                                .append(missing.size()).append(" 个应用不在这份备份里：\n\n");
                        int shown = 0;
                        for (String s : missing) {
                            if (shown++ >= 20) {
                                sb.append("… 还有 ").append(missing.size() - 20).append(" 个\n");
                                break;
                            }
                            sb.append("· ").append(s).append('\n');
                        }
                        sb.append("\n恢复后：它们不会被卸载，只是桌面上没有了，"
                                + "仍能在应用列表/系统设置里找到，可以手动拖回桌面。");
                        msg = sb.toString();
                    }
                } catch (Throwable t) {
                    msg = "对比失败：" + t.getMessage();
                }
                showLater("备份里没有的应用", msg);
            }
        }, "llb-bk-missing").start();
    }

    private void showLater(final String title, final String msg) {
        host.H.post(new Runnable() {
            @Override
            public void run() {
                new AlertDialog.Builder(host)
                        .setTitle(title == null ? "提示" : title)
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show();
            }
        });
    }

    private final class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return mDirs.length;
        }

        @Override
        public Object getItem(int position) {
            return mDirs[position];
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        /**
         * 每条备份一张卡：
         * 第一行 = 时间 + 「最新」胶囊，
         * 第二行 = 相对时间 · 网格一致性，
         * 右侧 = 恢复。
         *
         * <p>备份数量是十几到几十条，直接每次建视图（不做 convertView 复用），
         * 省掉原来那套「按固定子节点位置回填」的脆弱写法。
         */
        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final String name = mDirs[position];
            final boolean newest = (position == 0);
            final String g = host.grids.containsKey(name) ? host.grids.get(name) : "通用";
            final boolean same = g.equals(host.currentGrid);

            LinearLayout card = UiKit.column(host);
            card.setBackground(UiKit.round(host,
                    newest ? (Theme.dark ? 0xFF20281E : 0xFFF0F8EC) : Theme.card, Theme.R_CARD));
            UiKit.pad(host, card, 16, 13, 13);

            LinearLayout top = UiKit.row(host);
            TextView when = UiKit.text(host, UiKit.prettyTime(name), Theme.onSurface, 14.5f);
            when.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                    newest ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
            top.addView(when, UiKit.wrap(host, 0, 8));

            if (newest) {
                TextView pill = UiKit.text(host, "最新", Theme.onPrimary, 10.5f);
                pill.setBackground(UiKit.round(host, Theme.primary, Theme.R_PILL));
                pill.setPadding(UiKit.dp(host, 8), UiKit.dp(host, 3),
                        UiKit.dp(host, 8), UiKit.dp(host, 3));
                top.addView(pill);
            }
            top.addView(new LinearLayout(host), UiKit.weight(host, 1f, 0, 8));
            top.addView(UiKit.mini(host, "恢复", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    host.startRestoreFlow(name);
                }
            }));
            card.addView(top);

            LinearLayout meta = UiKit.row(host);
            String rel = UiKit.relativeTime(name);
            TextView m1 = UiKit.text(host, (rel.isEmpty() ? "" : rel + " · ")
                    + "网格 " + g + (same ? " ✓" : " ≠ " + host.currentGrid),
                    same ? Theme.onSurfaceVariant : Theme.error, 11.5f);
            meta.addView(m1, UiKit.weight(host, 1f, 0, 0));
            meta.addView(UiKit.text(host, "#" + (position + 1), Theme.onSurfaceVariant, 10.5f));
            meta.setPadding(0, UiKit.dp(host, 3), 0, 0);
            card.addView(meta);

            return card;
        }
    }
}
