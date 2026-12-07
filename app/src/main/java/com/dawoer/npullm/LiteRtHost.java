package com.dawoer.npullm;

/** Implemented by the optional LiteRT application flavor. */
interface LiteRtHost {
    AutoCloseable startLiteRt(String host, int port, String path, int context,
                              String apiKey, boolean cpu, int threads) throws Exception;
}
