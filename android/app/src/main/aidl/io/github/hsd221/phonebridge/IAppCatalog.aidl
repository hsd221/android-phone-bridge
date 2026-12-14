package io.github.hsd221.phonebridge;

/** 只返回调用应用所属用户的包名和显示名。 */
interface IAppCatalog {
    int uid();
    String installedApps();
}
