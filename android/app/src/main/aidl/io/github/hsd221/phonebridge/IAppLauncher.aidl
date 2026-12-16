package io.github.hsd221.phonebridge;
interface IAppLauncher {
    int uid() = 0;
    int launch(String packageName, String activityName) = 1;
    void destroy() = 16777114;
}
