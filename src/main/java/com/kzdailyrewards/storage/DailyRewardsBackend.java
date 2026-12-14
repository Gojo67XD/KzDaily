package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.PluginState;

public interface DailyRewardsBackend {

    void init() throws Exception;

    PluginState load() throws Exception;

    void save(PluginState state) throws Exception;

    void close();
}
