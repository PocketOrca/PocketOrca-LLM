package com.dawoer.npullm

import android.app.Application

class LiteRtApplication : Application(), LiteRtHost {
    override fun startLiteRt(host: String, port: Int, path: String, context: Int,
                             apiKey: String?, cpu: Boolean, threads: Int): AutoCloseable {
        val server = LiteRtServer(host, port, path, cacheDir.absolutePath, context, apiKey, cpu, threads)
        server.open()
        return AutoCloseable { server.shutdown() }
    }
}
