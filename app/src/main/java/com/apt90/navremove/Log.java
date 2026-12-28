package com.apt90.navremove;

/** 逐行日志回调（在后台线程调用，实现方负责切回 UI 线程）。 */
interface Log {
    void line(String s);
}
