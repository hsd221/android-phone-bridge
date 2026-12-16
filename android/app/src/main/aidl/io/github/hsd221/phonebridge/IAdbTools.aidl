package io.github.hsd221.phonebridge;

/** Fixed, argument-validated input operations exposed through the shell UID. */
interface IAdbTools {
    int uid() = 0;
    int tap(int x, int y) = 1;
    int swipe(int fromX, int fromY, int toX, int toY, int durationMs) = 2;
    int inputText(String text) = 3;
    int back() = 4;
    int key(String key) = 5;
    void destroy() = 16777114;
}
