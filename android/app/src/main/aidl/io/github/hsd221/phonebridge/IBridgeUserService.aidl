package io.github.hsd221.phonebridge;

import io.github.hsd221.phonebridge.IAdbTools;
import io.github.hsd221.phonebridge.IAppLauncher;
import io.github.hsd221.phonebridge.IClipboardReader;
import io.github.hsd221.phonebridge.IAppCatalog;

/** 只共享进程。解锁及其 UiAutomation 会话使用独立的 ILocalKeyguard。 */
interface IBridgeUserService {
    IAdbTools input() = 0;
    IAppLauncher launcher() = 1;
    IClipboardReader clipboard() = 2;
    IAppCatalog catalog() = 3;
    oneway void destroy() = 16777114;
}
