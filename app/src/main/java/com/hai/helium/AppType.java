package com.hai.helium;

/** 每个可启动应用只属于一种类型。 */
public enum AppType {
    USER,
    SYSTEM,
    MODULE;

    static AppType classify(boolean system, boolean updatedSystem,
                            boolean legacyModule, boolean modernModule) {
        if (legacyModule || modernModule) {
            return MODULE;
        }
        return system || updatedSystem ? SYSTEM : USER;
    }
}
