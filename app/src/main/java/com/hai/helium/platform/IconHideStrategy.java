package com.hai.helium.platform;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;

/**
 * 可替换的"桌面隐藏（收纳）"策略接口（architecture §4.5，Q4=A 继续依赖 LSPosed）。
 */
public interface IconHideStrategy {

    enum Status {
        AVAILABLE,
        DISCONNECTED
    }

    /** 当前策略是否可用。 */
    Status status();

    /** 读取已收纳集合（真相源）。 */
    ConfigStore.Snapshot load();

    /** 写入已收纳集合（沿用 {@link ConfigStore} 状态机语义）。 */
    ConfigStore.SaveResult save(HiddenSet hidden);

    /** 是否依赖 LSPosed。 */
    boolean dependsOnLsposed();
}
