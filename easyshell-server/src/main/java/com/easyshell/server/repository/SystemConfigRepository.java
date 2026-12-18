package com.easyshell.server.repository;

import com.easyshell.server.model.entity.SystemConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface SystemConfigRepository extends JpaRepository<SystemConfig, Long>, SettingValues {

    Optional<SystemConfig> findByConfigKey(String configKey);

    boolean existsByConfigKey(String configKey);

    List<SystemConfig> findByConfigGroup(String configGroup);

    List<SystemConfig> findByConfigKeyStartingWithOrderByConfigKey(String prefix);

    @org.springframework.data.jpa.repository.Query("""
            select c from SystemConfig c where c.configKey in ('ai.prompt.base','ai.orchestrator.system-prompt-override')
               or c.configKey like 'ai.prompt.task.%' order by c.configKey
            """)
    List<SystemConfig> savedPromptSettings();
}
