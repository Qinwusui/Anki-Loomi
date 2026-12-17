package com.anki.loomi.update;

import android.content.Context;
import android.content.SharedPreferences;
import com.tencent.tinker.loader.shareutil.SharePatchFileUtil;
import com.tencent.tinker.loader.shareutil.SharePatchInfo;
import com.tencent.tinker.loader.shareutil.ShareTinkerInternals;
import java.io.File;

/** 在任何可替换的业务类加载前隔离未能稳定启动的补丁。仅主进程写入。 */
public final class PatchBoot {
    private PatchBoot() {}

    public static SharedPreferences store(Context context) {
        return context.getSharedPreferences("patch-boot", Context.MODE_PRIVATE);
    }

    /** Tinker 内部以 MD5 命名合成结果，此处只做关联，不用作安全验证。 */
    public static boolean quarantine(String id, String last, int attempts) {
        return !id.isEmpty() && id.equals(last) && attempts >= 2;
    }

    /** 返回 Tinker 持锁写入的最终标识。系统可能限制合成服务启动结果回调。 */
    public static String committedId(Context context) {
        File dir = SharePatchFileUtil.getPatchDirectory(context);
        if (dir == null) return "";
        File info = SharePatchFileUtil.getPatchInfoFile(dir.getAbsolutePath());
        if (!info.exists()) return "";
        SharePatchInfo patch = SharePatchInfo.readAndCheckPropertyWithLock(
                info, SharePatchFileUtil.getPatchInfoLockFile(dir.getAbsolutePath()));
        return patch == null || patch.newVersion == null ? "" : patch.newVersion;
    }

    public static void begin(Context context, String base) {
        SharedPreferences prefs = store(context);
        if (!base.equals(prefs.getString("base", ""))) {
            if (prefs.contains("base")) ShareTinkerInternals.cleanPatch(context);
            prefs.edit().clear().putString("base", base).commit();
            return;
        }
        try {
            String id = committedId(context);
            if (id.isEmpty()) return;
            String last = prefs.getString("attempt", "");
            int count = prefs.getInt("count", 0);
            long number = prefs.getLong(id, 0);
            if (prefs.getBoolean("withdrawn:" + number, false) || prefs.getBoolean("baseRemoved", false)) {
                ShareTinkerInternals.cleanPatch(context);
                prefs.edit().remove("staged").remove("attempt").remove("merging").commit();
                return;
            }
            if (number == 0 || quarantine(id, last, count) || number <= prefs.getLong("revoked", 0)) {
                ShareTinkerInternals.cleanPatch(context);
                prefs.edit().putLong("failed", number).remove("staged").remove("attempt").commit();
                return;
            }
            prefs.edit().putString("attempt", id).putInt("count", id.equals(last) ? count+1 : 1).commit();
        } catch (RuntimeException unreadable) {
            // 加载器自带损坏配置的恢复流程。损坏时禁止重置失败次数。
            prefs.edit().putBoolean("unreadable", true).commit();
        }
    }
}
