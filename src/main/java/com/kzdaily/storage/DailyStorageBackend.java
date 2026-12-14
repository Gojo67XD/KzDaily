package com.kzdaily.storage;

import com.kzdaily.PlayerDailyData;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

public interface DailyStorageBackend {

    void init() throws Exception;

    void loadAll(Map<UUID, PlayerDailyData> players) throws Exception;

    void save(Collection<PlayerDailyData> players) throws Exception;

    void close();
}
