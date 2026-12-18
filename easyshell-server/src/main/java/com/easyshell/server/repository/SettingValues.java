package com.easyshell.server.repository;

import java.util.Map;
import java.util.Set;

public interface SettingValues {
    Map<String, String> valuesFor(Set<String> keys);
}
