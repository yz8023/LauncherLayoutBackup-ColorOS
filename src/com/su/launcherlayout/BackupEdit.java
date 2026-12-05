package com.su.launcherlayout;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 备份文件（桌面数据库快照）的「离线读取 / 编辑」。
 *
 * <p>跑在 App 进程里，靠 root 把备份里的库拷到缓存再打开：
 * <ul>
 *   <li>读：列出备份里的文件夹（名称 + 应用数）、备份里出现过的包名；</li>
 *   <li>写：改文件夹名（只改 {@code title} 一处），改完拷回备份目录，原文件留
 *       {@code .db.bak}；备份目录里之后仍只有原来那几个库文件，恢复流程不用改。</li>
 * </ul>
 *
 * <p>表结构不写死：自动挑「有 _id + 有 title/name + 有 container/parent」的那张表
 * （ColorOS / realme UI 各代桌面的表名不一样）。
 */
final class BackupEdit {

    private BackupEdit() {
    }

    static final class Folder {
        long id;
        String title;
        int count;

        String line() {
            return title + "（" + count + " 个应用）";
        }
    }

    /** 打开备份目录里的主库：优先一致性快照，其次原始库。 */
    private static File pickDb(File dir) {
        File snap = null;
        File raw = null;
        File[] ls = dir.listFiles();
        if (ls != null) {
            for (File f : ls) {
                String n = f.getName();
                if (!f.isFile()) {
                    continue;
                }
                if (n.endsWith(".snapshot")) {
                    if (snap == null) {
                        snap = f;
                    }
                } else if (n.endsWith(".db")) {
                    if (raw == null) {
                        raw = f;
                    }
                }
            }
        }
        return snap != null ? snap : raw;
    }

    /** root 拷到缓存，返回可打开的本地副本路径。 */
    private static File stage(Context c, File src) throws Exception {
        if (!Diag.suAvailable()) {
            throw new Exception("需要 root 才能读取备份里的数据库");
        }
        File out = new File(c.getCacheDir(), "edit_" + Math.abs(src.getAbsolutePath().hashCode())
                + ".db");
        if (out.exists() && !out.delete()) {
            throw new Exception("清理缓存失败：" + out);
        }
        String r = Diag.su("cp -f '" + src.getAbsolutePath() + "' '" + out.getAbsolutePath()
                + "' && chmod 666 '" + out.getAbsolutePath() + "' && echo OK");
        if (!r.contains("OK") || !out.exists()) {
            throw new Exception("拷贝备份库失败：" + r.trim());
        }
        return out;
    }

    // ------------------------------------------------------------------ 表/列识别

    private static List<String> tables(SQLiteDatabase db) {
        List<String> out = new ArrayList<String>();
        Cursor cu = null;
        try {
            cu = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
            while (cu.moveToNext()) {
                String n = cu.getString(0);
                if (n != null && !n.startsWith("sqlite_") && !n.startsWith("android_meta")) {
                    out.add(n);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return out;
    }

    private static List<String> columns(SQLiteDatabase db, String table) {
        List<String> out = new ArrayList<String>();
        Cursor cu = null;
        try {
            cu = db.rawQuery("PRAGMA table_info(\"" + table + "\")", null);
            while (cu.moveToNext()) {
                out.add(cu.getString(1));
            }
        } catch (Throwable ignored) {
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return out;
    }

    private static String pick(List<String> cols, String... cands) {
        for (String cand : cands) {
            for (String c : cols) {
                if (c.equalsIgnoreCase(cand)) {
                    return c;
                }
            }
        }
        return null;
    }

    /** 找到「条目表」以及其中的关键列。 */
    private static String[] resolveSchema(SQLiteDatabase db) {
        String best = null;
        String[] bestCols = null;
        int bestScore = -1;
        for (String t : tables(db)) {
            List<String> cols = columns(db, t);
            String id = pick(cols, "_id", "id");
            String title = pick(cols, "title", "name", "title_text", "folder_name");
            String cont = pick(cols, "container", "parent", "folder", "parent_id");
            if (id == null || cont == null) {
                continue;
            }
            int score = 1 + (title != null ? 2 : 0);
            for (String c : cols) {
                String lc = c.toLowerCase(Locale.US);
                if (lc.contains("intent")) {
                    score += 3;
                }
                if (lc.equals("screen") || lc.contains("cell")) {
                    score += 1;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = t;
                bestCols = new String[]{id, title, cont,
                        pick(cols, "intent", "intent_uri", "componentname", "component")};
            }
        }
        if (best == null) {
            return null;
        }
        return new String[]{best, bestCols[0], bestCols[1], bestCols[2], bestCols[3]};
    }

    // ------------------------------------------------------------------ 读

    /** 备份里的所有文件夹（名称 + 应用数），按名称排序。 */
    static List<Folder> folders(Context c, String dirPath) throws Exception {
        File dir = new File(dirPath);
        File db0 = pickDb(dir);
        if (db0 == null) {
            throw new Exception("备份里没有 .db 文件");
        }
        File copy = stage(c, db0);
        SQLiteDatabase db = null;
        List<Folder> out = new ArrayList<Folder>();
        try {
            db = SQLiteDatabase.openDatabase(copy.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            String[] sc = resolveSchema(db);
            if (sc == null) {
                throw new Exception("认不出这张库的条目表（表：" + tables(db) + "）");
            }
            String table = sc[0];
            String idCol = sc[1];
            String titleCol = sc[2];
            String contCol = sc[3];
            Set<Long> ids = new LinkedHashSet<Long>();
            Cursor cu = null;
            try {
                cu = db.rawQuery("SELECT DISTINCT " + contCol + " FROM \"" + table + "\" WHERE "
                        + contCol + " > 0", null);
                while (cu.moveToNext()) {
                    ids.add(cu.getLong(0));
                }
            } finally {
                if (cu != null) {
                    cu.close();
                }
            }
            for (Long id : ids) {
                Folder f = new Folder();
                f.id = id;
                f.title = titleCol == null ? ("文件夹 " + id) : rowTitle(db, table, idCol, titleCol, id);
                if (f.title == null || f.title.trim().isEmpty()) {
                    f.title = "未命名文件夹";
                }
                f.count = count(db, "SELECT COUNT(*) FROM \"" + table + "\" WHERE " + contCol + "=?",
                        new String[]{String.valueOf(id)});
                out.add(f);
            }
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
            //noinspection ResultOfMethodCallIgnored
            copy.delete();
        }
        // 名字排序，稳定好找
        java.util.Collections.sort(out, new java.util.Comparator<Folder>() {
            @Override
            public int compare(Folder a, Folder b) {
                return a.title.compareTo(b.title);
            }
        });
        return out;
    }

    private static String rowTitle(SQLiteDatabase db, String table, String idCol, String titleCol,
                                   long id) {
        Cursor cu = null;
        try {
            cu = db.rawQuery("SELECT " + titleCol + " FROM \"" + table + "\" WHERE " + idCol + "=?",
                    new String[]{String.valueOf(id)});
            if (cu.moveToFirst()) {
                return cu.getString(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return null;
    }

    private static int count(SQLiteDatabase db, String sql, String[] args) {
        Cursor cu = null;
        try {
            cu = db.rawQuery(sql, args);
            if (cu.moveToFirst()) {
                return cu.getInt(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return 0;
    }

    /** 备份里出现过的包名（用于「已安装但备份里没有」的对比）。 */
    static Set<String> packages(Context c, String dirPath) throws Exception {
        File dir = new File(dirPath);
        File db0 = pickDb(dir);
        if (db0 == null) {
            throw new Exception("备份里没有 .db 文件");
        }
        File copy = stage(c, db0);
        Set<String> out = new LinkedHashSet<String>();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(copy.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            String[] sc = resolveSchema(db);
            if (sc == null || sc[4] == null) {
                return out;
            }
            Cursor cu = null;
            try {
                cu = db.rawQuery("SELECT " + sc[4] + " FROM \"" + sc[0] + "\" WHERE " + sc[4]
                        + " IS NOT NULL", null);
                Pattern p = Pattern.compile("component=([A-Za-z0-9_.]+)/");
                while (cu.moveToNext()) {
                    String intent = cu.getString(0);
                    if (intent == null) {
                        continue;
                    }
                    Matcher m = p.matcher(intent);
                    if (m.find()) {
                        out.add(m.group(1));
                    } else {
                        Matcher m2 = Pattern.compile(
                                "(?:^|;)([a-zA-Z][A-Za-z0-9_]*\\.[A-Za-z0-9_.]+)").matcher(intent);
                        if (m2.find()) {
                            out.add(m2.group(1));
                        }
                    }
                }
            } finally {
                if (cu != null) {
                    cu.close();
                }
            }
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
            //noinspection ResultOfMethodCallIgnored
            copy.delete();
        }
        return out;
    }

    // ------------------------------------------------------------------ 写

    /**
     * 改备份里某个文件夹的名字。
     *
     * <p>只改 {@code title} 一个字段；改完把文件拷回备份目录（覆盖原文件），
     * 覆盖前把原文件留成 {@code xxx.db.bak}，随时能手动换回来。
     */
    static String renameFolder(Context c, String dirPath, long folderId, String newTitle)
            throws Exception {
        if (newTitle == null || newTitle.trim().isEmpty()) {
            throw new Exception("名字不能为空");
        }
        File dir = new File(dirPath);
        File db0 = pickDb(dir);
        if (db0 == null) {
            throw new Exception("备份里没有 .db 文件");
        }
        File copy = stage(c, db0);
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(copy.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            String[] sc = resolveSchema(db);
            if (sc == null || sc[2] == null) {
                throw new Exception("认不出这张库的文件夹名列（表：" + tables(db) + "）");
            }
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(sc[2], newTitle.trim());
            int n = db.update(sc[0], cv, sc[1] + "=?",
                    new String[]{String.valueOf(folderId)});
            if (n <= 0) {
                throw new Exception("没找到这个文件夹（id=" + folderId + "）");
            }
            String back1 = rowTitle(db, sc[0], sc[1], sc[2], folderId);
            db.close();
            db = null;
            if (back1 == null || !back1.equals(newTitle.trim())) {
                throw new Exception("写入后回读不一致：" + back1);
            }
            // 拷回去：先留 .bak
            String bak = db0.getAbsolutePath() + ".bak";
            String r = Diag.su("cp -f '" + db0.getAbsolutePath() + "' '" + bak + "'"
                    + " && cp -f '" + copy.getAbsolutePath() + "' '" + db0.getAbsolutePath() + "'"
                    + " && chmod 644 '" + db0.getAbsolutePath() + "'"
                    + " && echo OK");
            if (!r.contains("OK")) {
                throw new Exception("写回备份失败：" + r.trim());
            }
            return "已改名：" + newTitle.trim() + "\\n原文件已备份为 " + new File(bak).getName();
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
            //noinspection ResultOfMethodCallIgnored
            copy.delete();
        }
    }
}
