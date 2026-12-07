package com.dawoer.npullm;

import android.content.Context;

/**
 * vc208：把本机服务 Key 暴露给 :mcp 进程里的汇总管道（窄口子，只这一件事）。
 *
 * 为什么需要：LOCAL 管道在 :mcp 进程调 127.0.0.1:8080，而本机服务可能带 --api-key
 * （vc104 起可配），不带 Authorization 就恒 401 —— 首轮验收实测「本地模型未就绪」降级，
 * 真因是 401 而非没起。:mcp 与主进程同 UID，AndroidKeystore + 应用私有 prefs 都够得着，
 * 所以这里直接复用 KeyStoreBox.ensureLocal（同一把 key，不新增存储、不新增格式）。
 *
 * 拿不到（Keystore 异常/从未生成）返回空串：调用方按「无 key」发请求，服务未开 key 时照样通。
 */
public final class LocalKeyAccess {

    private LocalKeyAccess() {}

    public static String localServiceKey(Context ctx) {
        if (ctx == null) return "";
        try {
            String k = KeyStoreBox.ensureLocal(ctx.getApplicationContext());
            return k == null ? "" : k;
        } catch (Throwable t) {
            return "";
        }
    }
}
