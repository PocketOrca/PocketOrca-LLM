package com.dawoer.npullm;

import java.util.Locale;

/** Android updates the process locale when the app language changes. */
public final class UiLanguage {
    private UiLanguage() {}

    public static String text(String original, String spanish) {
        return "es".equals(Locale.getDefault().getLanguage()) ? spanish : original;
    }
}
