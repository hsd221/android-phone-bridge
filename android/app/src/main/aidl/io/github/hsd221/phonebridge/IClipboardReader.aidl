package io.github.hsd221.phonebridge;

/** Read text only, for the user running this APK. No arbitrary Binder or shell access. */
interface IClipboardReader {
    int uid() = 0;
    String readText(int userId) = 1;
    void destroy() = 16777114;
}
