package com.suileyan.upload;

/**
 * 可注入时钟：生产用系统墙钟，测试注入假钟以驱动租约过期判定。
 * 纯 Java，无 android 依赖，可被 pc/harness 在桌面 JVM 直接测试。
 */
public interface Clock {

    long now();

    Clock SYSTEM = System::currentTimeMillis;
}
