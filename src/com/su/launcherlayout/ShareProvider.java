package com.su.launcherlayout;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 极简 FileProvider（不引 androidx）：把本 App 私有目录里的文件用 {@code content://} 暴露出去。
 *
 * <p>为什么需要它：<br>
 * 适配包写到 Download 后，App 自己是没权限再读的（模块零权限），
 * 而 {@code Uri.fromFile()} 在 targetSdk ≥ 24 会直接抛 FileUriExposedException。
 * 所以用一个自己的 ContentProvider + {@code FLAG_GRANT_READ_URI_PERMISSION}，
 * 就能一键调起系统分享面板（发微信 / 发邮件 / 发给我），不用再去文件管理器里翻。
 */
public final class ShareProvider extends ContentProvider {

    static final String AUTHORITY = "com.su.launcherlayout.share";

    static Uri uriFor(File f) {
        return Uri.parse("content://" + AUTHORITY + "/" + f.getName());
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("..")) {
            return null;
        }
        Context c = getContext();
        if (c == null) {
            return null;
        }
        File f = new File(c.getFilesDir(), name);
        return f.exists() ? f : null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File f = resolve(uri);
        if (f == null) {
            return null;
        }
        MatrixCursor cur = new MatrixCursor(new String[]{
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cur.addRow(new Object[]{f.getName(), f.length()});
        return cur;
    }

    @Override
    public String getType(Uri uri) {
        return "application/zip";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        if (f == null) {
            throw new FileNotFoundException(String.valueOf(uri));
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }
}
