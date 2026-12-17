package com.anki.loomi;

import android.content.Context;
import com.anki.loomi.update.PatchBoot;
import com.tencent.tinker.loader.app.TinkerApplication;
import com.tencent.tinker.loader.shareutil.ShareConstants;
import com.tencent.tinker.loader.shareutil.ShareTinkerInternals;

/** 补丁加载前的最小入口。此类和 PatchBoot 必须随基准包一起发布，不能热更自身。 */
public final class Loomi extends TinkerApplication {
    public Loomi() {
        super(ShareConstants.TINKER_ENABLE_ALL, "com.anki.loomi.LoomiDelegate",
              "com.tencent.tinker.loader.TinkerLoader", true);
    }

    @Override protected void onBaseContextAttached(Context base, long elapsed, long millis) {
        if (ShareTinkerInternals.isInMainProcess(base)) {
            PatchBoot.begin(base, BuildConfig.TINKER_ID);
        }
        super.onBaseContextAttached(base, elapsed, millis);
    }
}
